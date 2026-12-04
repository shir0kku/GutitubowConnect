package com.gutitubow.connect.tracker;

import com.gutitubow.connect.config.PluginConfig;
import com.gutitubow.connect.discord.DiscordScoreboardManager;
import com.gutitubow.connect.discord.DiscordService;
import com.gutitubow.connect.model.MatchPlayerResult;
import com.gutitubow.connect.rank.RankService;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gutitubowのチャットログ・スコアボード・補助イベントを統合し、
 * 試合終了時にランク計算・DB保存・Discord送信を実行するトラッカー
 */
public class MatchTracker {

    // Gutitubow 実際の出力形式 (例: "1st. wao0032 [風船] - 2Kill, 21Hit") を最優先で完全一致パース
    public static final Pattern BUILTIN_GUTITUBOW_RESULT_PATTERN = Pattern.compile(
            "(?i)(?<rank>\\d+)(?:st|nd|rd|th|位)?\\.?\\s+(?<player>[A-Za-z0-9_\\.]+)(?:\\s*\\[[^\\]]+\\])?\\s*[-:：]?\\s*(?<kills>\\d+)\\s*Kills?\\s*,?\\s*(?<hits>\\d+)\\s*Hits?"
    );

    // 古い config.yml をそのまま使っていても Game Set! と直後の順位行を確実に拾うための組み込みパターン
    private static final Pattern BUILTIN_GAME_SET_PATTERN = Pattern.compile("(?i)Game\\s*Set!?");
    private static final List<Pattern> BUILTIN_POST_GAME_RANK_PATTERNS = List.of(
            BUILTIN_GUTITUBOW_RESULT_PATTERN,
            Pattern.compile("(?i)(?<rank>\\d+)(?:位|st|nd|rd|th)?[.:：\\s]+(?<player>[A-Za-z0-9_\\.]+).*?(?:KILL|キル|Kills?)[:：\\s]*(?<kills>\\d+).*?(?:HIT|ヒット|Hits?)[:：\\s]*(?<hits>\\d+)"),
            Pattern.compile("(?i)(?<rank>\\d+)(?:位|st|nd|rd|th)?[.:：\\s]+(?<player>[A-Za-z0-9_\\.]+).*?(?:HIT|ヒット|Hits?)[:：\\s]*(?<hits>\\d+).*?(?:KILL|キル|Kills?)[:：\\s]*(?<kills>\\d+)"),
            Pattern.compile("(?i)^\\s*(?:\\[[^\\]]+\\]\\s*)?(?:#)?(?<rank>\\d+)(?:位|st|nd|rd|th|\\.)\\.?[:：\\s]+(?<player>[A-Za-z0-9_\\.]+)")
    );

    private static final class ParsedChatResult {
        final String mcid;
        final int rank;
        final Integer kills;
        final Integer hits;

        ParsedChatResult(String mcid, int rank, Integer kills, Integer hits) {
            this.mcid = mcid;
            this.rank = rank;
            this.kills = kills;
            this.hits = hits;
        }
    }

    private final Plugin plugin;
    private final Supplier<PluginConfig> configSupplier;
    private final RankService rankService;
    private final DiscordService discordService;
    private final DiscordScoreboardManager discordScoreboardManager;
    private final ScoreboardDataReader scoreboardReader;
    private volatile Runnable combatResetCallback;

    private final AtomicBoolean matchInProgress = new AtomicBoolean(false);
    private final AtomicBoolean awaitingPostGameResults = new AtomicBoolean(false);
    private volatile boolean nativeBridgeActive = false;
    private volatile BukkitTask pendingFinalizeTask;

    // 試合中に収集するデータ
    private final Map<String, ParsedChatResult> chatResults = new ConcurrentHashMap<>();
    private final Map<String, Integer> trackedHits = new ConcurrentHashMap<>();
    private final Map<String, Integer> trackedKills = new ConcurrentHashMap<>();
    private final Map<String, Integer> peakScoreboardHits = new ConcurrentHashMap<>();
    private final Map<String, Integer> peakScoreboardKills = new ConcurrentHashMap<>();
    private final Map<String, Integer> peakScoreboardRanks = new ConcurrentHashMap<>();
    private final Set<String> killedFirstPlayers = ConcurrentHashMap.newKeySet();
    private final List<String> eliminationOrder = new CopyOnWriteArrayList<>();
    private final Set<String> participants = ConcurrentHashMap.newKeySet();

    public MatchTracker(
            Plugin plugin,
            Supplier<PluginConfig> configSupplier,
            RankService rankService,
            DiscordService discordService,
            DiscordScoreboardManager discordScoreboardManager,
            ScoreboardDataReader scoreboardReader
    ) {
        this.plugin = plugin;
        this.configSupplier = configSupplier;
        this.rankService = rankService;
        this.discordService = discordService;
        this.discordScoreboardManager = discordScoreboardManager;
        this.scoreboardReader = scoreboardReader;
    }

    public void setCombatResetCallback(Runnable combatResetCallback) {
        this.combatResetCallback = combatResetCallback;
    }

    public void setNativeBridgeActive(boolean nativeBridgeActive) {
        this.nativeBridgeActive = nativeBridgeActive;
    }

    public boolean isNativeBridgeActive() {
        return nativeBridgeActive;
    }

    /**
     * AZerl0/Gutitubow 本体ブリッジから直接取得した確定結果を送信・保存する
     */
    public void submitDirectResults(List<MatchPlayerResult> results) {
        if (results == null || results.isEmpty()) {
            return;
        }
        submitResultsAsync(results, null);
    }

    public boolean isMatchInProgress() {
        return matchInProgress.get();
    }

    public void resetMatchBuffer() {
        chatResults.clear();
        trackedHits.clear();
        trackedKills.clear();
        peakScoreboardHits.clear();
        peakScoreboardKills.clear();
        peakScoreboardRanks.clear();
        killedFirstPlayers.clear();
        eliminationOrder.clear();
        participants.clear();
    }

    /**
     * 試合終了時にGutitubowがスコアボードをリセットする前に、
     * 毎秒メインスレッドからHIT/KILL/RANKの最大値をスナップショット保存する
     */
    public void captureScoreboardSnapshotOnMainThread() {
        PluginConfig cfg = configSupplier.get();
        if (!cfg.isScoreboardSourceEnabled()) {
            return;
        }
        ScoreboardDataReader.Snapshot snap = scoreboardReader.readSnapshot(cfg);
        snap.hitsByPlayer().forEach((name, val) -> {
            if (val > 0) {
                peakScoreboardHits.merge(name.toLowerCase(Locale.ROOT), val, Math::max);
                participants.add(name);
            }
        });
        snap.killsByPlayer().forEach((name, val) -> {
            if (val > 0) {
                peakScoreboardKills.merge(name.toLowerCase(Locale.ROOT), val, Math::max);
                participants.add(name);
            }
        });
        snap.rankByPlayer().forEach((name, val) -> {
            if (val > 0) {
                peakScoreboardRanks.put(name.toLowerCase(Locale.ROOT), val);
                participants.add(name);
            }
        });
    }

    /**
     * Log4jやチャットから受け取った1行を解析する（任意スレッドから呼ばれうる）
     */
    public void handleMessageLine(String line) {
        // AZerl0/Gutitubow 直接連携が有効な場合はログ解析での二重送信を防ぐ
        if (nativeBridgeActive) {
            return;
        }
        PluginConfig cfg = configSupplier.get();
        if (line == null || line.isBlank()) {
            return;
        }
        if (cfg.isReaderDebug()) {
            plugin.getLogger().info("[DEBUG-LINE] " + line);
        }

        // 1. 試合開始検知
        Pattern startPat = cfg.getGameStartPattern();
        if (startPat != null && startPat.matcher(line).find()) {
            onMatchStart();
        }

        // 2. 試合結果行パース（Gutitubow実形式 "1st. Player [能力] - XKill, YHit" を最優先で計測）
        boolean matchedGutitubowResult = matchResultLine(line, List.of(BUILTIN_GUTITUBOW_RESULT_PATTERN), cfg.isReaderDebug());
        boolean matchedResult = matchedGutitubowResult;
        if (!matchedResult) {
            matchedResult = matchResultLine(line, cfg.getResultLinePatterns(), cfg.isReaderDebug());
        }
        if (!matchedResult && awaitingPostGameResults.get()) {
            matchedResult = matchResultLine(line, BUILTIN_POST_GAME_RANK_PATTERNS, cfg.isReaderDebug());
        }

        // Gutitubowの公式結果行を受信したら（Game Set! を見逃した場合でも）自動確定タイマーを起動・延長する
        if (matchedGutitubowResult) {
            awaitingPostGameResults.set(true);
            scheduleFinalize(cfg.getFinalizeDelayTicks());
        } else if (matchedResult && awaitingPostGameResults.get()) {
            scheduleFinalize(cfg.getFinalizeDelayTicks());
        }

        // 3. キルログパース（killed_first 判定＋キル数集計）
        for (Pattern p : cfg.getKillLinePatterns()) {
            Matcher m = p.matcher(line);
            if (m.find()) {
                String killer = safeGroup(m, "killer");
                String victim = safeGroup(m, "victim");
                if (killer != null && victim != null && !killer.equalsIgnoreCase(victim)) {
                    recordKillInternal(killer, victim);
                    if (cfg.isReaderDebug()) {
                        plugin.getLogger().info("[DEBUG-PARSED-KILL] killer=" + killer + " victim=" + victim);
                    }
                    break;
                }
            }
        }

        // 4. ヒットログパース
        for (Pattern p : cfg.getHitLinePatterns()) {
            Matcher m = p.matcher(line);
            if (m.find()) {
                String shooter = safeGroup(m, "shooter");
                if (shooter != null) {
                    trackedHits.merge(shooter.toLowerCase(Locale.ROOT), 1, Integer::sum);
                    participants.add(shooter);
                    break;
                }
            }
        }

        // 5. 試合終了検知（Game Set! および config.yml の game-end-pattern）
        Pattern endPat = cfg.getGameEndPattern();
        boolean isGameEnd = BUILTIN_GAME_SET_PATTERN.matcher(line).find()
                || (endPat != null && endPat.matcher(line).find());
        if (isGameEnd) {
            awaitingPostGameResults.set(true);
            plugin.getLogger().info("試合終了（Game Set! 等）を検知しました。順位ログを計測中...");
            scheduleFinalize(cfg.getFinalizeDelayTicks());
        }
    }

    private boolean matchResultLine(String line, List<Pattern> patterns, boolean debug) {
        for (Pattern p : patterns) {
            Matcher m = p.matcher(line);
            if (m.find()) {
                String player = safeGroup(m, "player");
                String rankStr = safeGroup(m, "rank");
                if (player != null && rankStr != null) {
                    try {
                        int rank = Integer.parseInt(rankStr);
                        Integer kills = parseOptionalInt(safeGroup(m, "kills"));
                        Integer hits = parseOptionalInt(safeGroup(m, "hits"));
                        chatResults.put(player.toLowerCase(Locale.ROOT), new ParsedChatResult(player, rank, kills, hits));
                        participants.add(player);
                        if (debug) {
                            plugin.getLogger().info("[DEBUG-PARSED-RESULT] player=" + player
                                    + " rank=" + rank + " kills=" + kills + " hits=" + hits);
                        }
                        return true;
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        return false;
    }

    private void onMatchStart() {
        resetMatchBuffer();
        Runnable resetCb = this.combatResetCallback;
        if (resetCb != null) {
            resetCb.run();
        }
        awaitingPostGameResults.set(false);
        matchInProgress.set(true);
        plugin.getLogger().info("Gutitubowの試合開始を検知しました。全オンラインプレイヤーのキル・ヒットを 0-0 にリセットして計測を開始します。");

        Bukkit.getScheduler().runTask(plugin, () -> {
            scoreboardReader.resetOnlinePlayerScores(configSupplier.get());
            for (Player p : Bukkit.getOnlinePlayers()) {
                String name = p.getName();
                String key = name.toLowerCase(Locale.ROOT);
                participants.add(name);
                trackedHits.put(key, 0);
                trackedKills.put(key, 0);
                peakScoreboardHits.put(key, 0);
                peakScoreboardKills.put(key, 0);
            }
        });
    }

    public void recordFallbackHit(String shooterMcid) {
        if (shooterMcid == null || shooterMcid.isBlank()) {
            return;
        }
        trackedHits.merge(shooterMcid.toLowerCase(Locale.ROOT), 1, Integer::sum);
        participants.add(shooterMcid);
    }

    /**
     * キルを取った最後の一撃をヒット数に含めないため、直前のヒット加算を1取り消す
     */
    public void decrementFallbackHit(String shooterMcid) {
        if (shooterMcid == null || shooterMcid.isBlank()) {
            return;
        }
        trackedHits.computeIfPresent(shooterMcid.toLowerCase(Locale.ROOT), (k, v) -> Math.max(0, v - 1));
    }

    public void recordFallbackDeath(String victimMcid, String killerMcid) {
        if (victimMcid != null && !victimMcid.isBlank()) {
            participants.add(victimMcid);
            if (!eliminationOrder.contains(victimMcid)) {
                eliminationOrder.add(victimMcid);
            }
        }
        if (killerMcid != null && !killerMcid.isBlank() && !killerMcid.equalsIgnoreCase(victimMcid)) {
            recordKillInternal(killerMcid, victimMcid);
        }
    }

    private void recordKillInternal(String killer, String victim) {
        String killerKey = killer.toLowerCase(Locale.ROOT);
        trackedKills.merge(killerKey, 1, Integer::sum);
        participants.add(killer);
        if (victim != null) {
            participants.add(victim);
            Optional<String> topMcid = rankService.getCurrentTopPlayerMcid();
            if (topMcid.isPresent() && topMcid.get().equalsIgnoreCase(victim)) {
                killedFirstPlayers.add(killerKey);
            }
        }
    }

    public void scheduleFinalize(long delayTicks) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (pendingFinalizeTask != null && !pendingFinalizeTask.isCancelled()) {
                pendingFinalizeTask.cancel();
            }
            pendingFinalizeTask = Bukkit.getScheduler().runTaskLater(plugin, this::finalizeMatchOnMainThread, delayTicks);
        });
    }

    /**
     * メインスレッドでスコアボード値を読み取り、結果一覧を確定して非同期でDB保存・Discord送信を行う
     */
    public void finalizeMatchOnMainThread() {
        pendingFinalizeTask = null;
        matchInProgress.set(false);
        awaitingPostGameResults.set(false);

        PluginConfig cfg = configSupplier.get();
        ScoreboardDataReader.Snapshot sbSnapshot = scoreboardReader.readSnapshot(cfg);

        List<MatchPlayerResult> results = buildFinalResults(cfg, sbSnapshot);

        // バッファクリア
        resetMatchBuffer();

        if (results.isEmpty()) {
            plugin.getLogger().info("試合終了を検知しましたが、集計対象のプレイヤー結果が見つかりませんでした。");
            return;
        }

        plugin.getLogger().info("試合結果を " + results.size() + " 名分集計しました。DB保存・Discord送信を実行します...");
        submitResultsAsync(results, null);
    }

    private List<MatchPlayerResult> buildFinalResults(PluginConfig cfg, ScoreboardDataReader.Snapshot sb) {
        // Gutitubowの公式順位リスト（1st. ... - XKill, YHit）が取得できていればそれを正として採用する
        Map<String, String> canonicalNames = new LinkedHashMap<>();
        boolean hasOfficialChatResults = !chatResults.isEmpty();
        if (hasOfficialChatResults) {
            for (ParsedChatResult cr : chatResults.values()) {
                canonicalNames.putIfAbsent(cr.mcid.toLowerCase(Locale.ROOT), cr.mcid);
            }
        } else {
            for (String name : sb.rankByPlayer().keySet()) {
                canonicalNames.putIfAbsent(name.toLowerCase(Locale.ROOT), name);
            }
            for (String name : sb.killsByPlayer().keySet()) {
                canonicalNames.putIfAbsent(name.toLowerCase(Locale.ROOT), name);
            }
            for (String name : sb.hitsByPlayer().keySet()) {
                canonicalNames.putIfAbsent(name.toLowerCase(Locale.ROOT), name);
            }
            for (String name : participants) {
                canonicalNames.putIfAbsent(name.toLowerCase(Locale.ROOT), name);
            }
        }

        if (canonicalNames.isEmpty()) {
            return List.of();
        }

        // スコアボードのキーを小文字マップ化（試合中のピーク値も統合してリセット対策）
        Map<String, Integer> sbHits = new HashMap<>(peakScoreboardHits);
        toLowerKeyMap(sb.hitsByPlayer()).forEach((k, v) -> sbHits.merge(k, v, Math::max));

        Map<String, Integer> sbKills = new HashMap<>(peakScoreboardKills);
        toLowerKeyMap(sb.killsByPlayer()).forEach((k, v) -> sbKills.merge(k, v, Math::max));

        Map<String, Integer> sbRanks = new HashMap<>(peakScoreboardRanks);
        sbRanks.putAll(toLowerKeyMap(sb.rankByPlayer()));

        // 暫定順位・キル・ヒットを組み立て
        record RawEntry(String key, String mcid, int placement, int hits, int kills, boolean killedFirst) {}
        List<RawEntry> rawList = new ArrayList<>();

        int totalCount = canonicalNames.size();
        for (Map.Entry<String, String> entry : canonicalNames.entrySet()) {
            String key = entry.getKey();
            String mcid = entry.getValue();
            ParsedChatResult chat = chatResults.get(key);

            int placement = resolvePlacement(key, mcid, chat, sbRanks, totalCount, cfg.isPreferChatOverScoreboard());
            int hits = resolveStat(chat != null ? chat.hits : null, sbHits.get(key), trackedHits.get(key), cfg.isPreferChatOverScoreboard());
            int kills = resolveStat(chat != null ? chat.kills : null, sbKills.get(key), trackedKills.get(key), cfg.isPreferChatOverScoreboard());
            boolean killedFirst = killedFirstPlayers.contains(key);

            rawList.add(new RawEntry(key, mcid, placement, hits, kills, killedFirst));
        }

        rawList.sort(Comparator.comparingInt(RawEntry::placement));

        int maxPlacement = rawList.stream().mapToInt(RawEntry::placement).max().orElse(1);
        boolean markLast = rawList.size() >= 2;

        List<MatchPlayerResult> finalResults = new ArrayList<>(rawList.size());
        for (RawEntry r : rawList) {
            boolean isLast = markLast && r.placement() == maxPlacement;
            finalResults.add(new MatchPlayerResult(
                    r.mcid(),
                    r.placement(),
                    r.hits(),
                    r.kills(),
                    r.killedFirst(),
                    isLast
            ));
        }
        return finalResults;
    }

    private int resolvePlacement(
            String key,
            String mcid,
            ParsedChatResult chat,
            Map<String, Integer> sbRanks,
            int totalCount,
            boolean preferChat
    ) {
        Integer chatRank = chat != null ? chat.rank : null;
        Integer sbRank = sbRanks.get(key);
        if (preferChat) {
            if (chatRank != null && chatRank > 0) return chatRank;
            if (sbRank != null && sbRank > 0) return sbRank;
        } else {
            if (sbRank != null && sbRank > 0) return sbRank;
            if (chatRank != null && chatRank > 0) return chatRank;
        }
        // 補助: 死亡順（最初に死んだ人が最下位、生き残りが1位）
        int deathIdx = -1;
        for (int i = 0; i < eliminationOrder.size(); i++) {
            if (eliminationOrder.get(i).equalsIgnoreCase(mcid)) {
                deathIdx = i;
                break;
            }
        }
        if (deathIdx >= 0) {
            return Math.max(1, totalCount - deathIdx);
        }
        return 1;
    }

    private int resolveStat(Integer chatVal, Integer sbVal, Integer fallbackVal, boolean preferChat) {
        // Gutitubow公式結果行（"0Kill, 0Hit" など）に明示的な数値がある場合は0も含めてそのまま採用
        if (preferChat && chatVal != null) {
            return Math.max(0, chatVal);
        }
        int c = chatVal != null ? Math.max(0, chatVal) : -1;
        int s = sbVal != null ? Math.max(0, sbVal) : -1;
        int f = fallbackVal != null ? Math.max(0, fallbackVal) : 0;

        if (!preferChat && s > 0) {
            return s;
        }
        int best = Math.max(f, Math.max(c, s));
        return Math.max(0, best);
    }

    /**
     * 手動コマンド（/gutitubow record）からの単発登録
     */
    public void recordManualResult(MatchPlayerResult result, Consumer<String> feedbackCallback) {
        submitResultsAsync(List.of(result), feedbackCallback);
    }

    private void submitResultsAsync(List<MatchPlayerResult> results, Consumer<String> feedbackCallback) {
        boolean rankModeEnabled = configSupplier.get().isRankEnabled();
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                if (!rankModeEnabled) {
                    plugin.getLogger().info("ランク機能がOFFのためポイント加算をスキップし、試合結果のみDiscordへ送信します。");
                    discordService.sendRawMatchResultsWithoutDb(results, "GutitubowConnect • ランク機能OFFのためポイント加算なし・試合結果のみ送信");
                    if (feedbackCallback != null) {
                        Bukkit.getScheduler().runTask(plugin, () ->
                                feedbackCallback.accept("§eランク機能がOFFのためポイント加算をスキップし、試合結果のみDiscordへ送信しました。"));
                    }
                    return;
                }

                if (!rankService.isDatabaseConnected()) {
                    plugin.getLogger().info("DB未接続のため保存をスキップし、試合結果のみDiscordへ送信します。");
                    discordService.sendRawMatchResultsWithoutDb(results);
                    if (feedbackCallback != null) {
                        Bukkit.getScheduler().runTask(plugin, () ->
                                feedbackCallback.accept("§eDB未接続のため保存をスキップし、試合結果のみDiscordへ送信しました。"));
                    }
                    return;
                }

                RankService.BatchProcessOutcome outcome = rankService.processMatchResults(results, rankModeEnabled);
                discordService.sendMatchResults(outcome.updates(), outcome.unregisteredPlayers(), rankModeEnabled);

                // DiscordスコアボードがONなら即時更新
                if (discordScoreboardManager != null && discordScoreboardManager.isEnabled()) {
                    discordScoreboardManager.refreshNow(false);
                }

                // 未登録プレイヤーにゲーム内チャットで /set 登録を案内
                if (!outcome.unregisteredPlayers().isEmpty()) {
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        for (MatchPlayerResult mr : outcome.unregisteredPlayers()) {
                            Player online = Bukkit.getPlayerExact(mr.mcid());
                            if (online != null && online.isOnline()) {
                                int pendingTotal = outcome.pendingTotalsByMcid().getOrDefault(mr.mcid(), 0);
                                online.sendMessage("§e[Gutitubow] §fDB未登録のためポイントを一時保留しました（保留合計: §e" + pendingTotal + " P§f）。");
                                online.sendMessage("§7Discordで §b/set mcid:" + online.getName() + " §7（統合版は §bis_bedrock:True§7）を実行すると自動反映されます。");
                            }
                        }
                    });
                }

                if (feedbackCallback != null) {
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (outcome.updates().isEmpty()) {
                            feedbackCallback.accept("§e対象プレイヤーがDB未登録のためポイントを一時保留し、Discordへ送信しました（Discordで /set mcid:<MCID> を実行すると自動反映されます）。");
                        } else {
                            var u = outcome.updates().get(0);
                            feedbackCallback.accept(String.format(
                                    "§a結果を保存・Discord送信しました: §f%s §7(%dP → %dP)",
                                    u.matchResult().mcid(), u.oldUser().points(), u.newUser().points()
                            ));
                        }
                    });
                }
            } catch (Exception e) {
                plugin.getLogger().severe("試合結果のDB保存・Discord送信中にエラーが発生しました: " + e.getMessage());
                if (feedbackCallback != null) {
                    Bukkit.getScheduler().runTask(plugin, () ->
                            feedbackCallback.accept("§cエラーが発生しました: " + e.getMessage()));
                }
            }
        });
    }

    private static Map<String, Integer> toLowerKeyMap(Map<String, Integer> src) {
        Map<String, Integer> out = new HashMap<>();
        for (Map.Entry<String, Integer> e : src.entrySet()) {
            out.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        }
        return out;
    }

    private static String safeGroup(Matcher m, String name) {
        try {
            return m.group(name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Integer parseOptionalInt(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
