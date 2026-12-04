package com.gutitubow.connect.tracker;

import com.gutitubow.connect.model.MatchPlayerResult;
import com.gutitubow.connect.rank.RankService;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.Plugin;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * AZerl0/Gutitubow プラグイン本体と直接連携するブリッジ。
 * GamePlayerDamageEvent / GamePlayerKillEvent / GamePlayerDeathEvent / GamePlayerWinEvent
 * および Game API (getPlayers / getDeadPlayers / getTotalKill / getTotalHit) を直接参照し、
 * 正確な順位・キル数・ヒット数・TOPキル判定を取得する。
 */
public class GutitubowNativeBridge implements Listener {

    private final Plugin plugin;
    private final RankService rankService;
    private final MatchTracker matchTracker;
    private final Logger logger;

    private boolean active = false;
    private Plugin gutitubowPlugin;
    private Object gameInstance;
    private Object entityFlagManager;
    private Method mFlagRemoveViewer;
    private Method mFlagRemoveEntity;
    private Method mFlagResendFlag;
    private Field fClientSideFlags;
    private BukkitTask pollTask;
    private BukkitTask pendingWinFinalizeTask;

    // Reflection methods
    private Method mGameIsStarted;
    private Method mGameGetPlayers;
    private Method mGameGetDeadPlayers;
    private Method mGameGetGamePlayer;
    private Method mGpGetPlayerUUID;
    private Method mGpGetPlayer;
    private Method mGpGetTotalKill;
    private Method mGpGetTotalHit;
    private Method mDamageEventGetSource;
    private Method mDamageSourceGetDirectPlayer;
    private Method mKillEventGetPlayer;
    private Method mKillEventGetTarget;
    private Method mKillEventGetGamePlayer;
    private Method mDeathEventGetGamePlayer;
    private Method mWinEventGetPlayer;

    // 1試合分のライブ計測状態（ゲーム開始時に 0-0 リセット）
    private boolean lastGameStarted = false;
    private final Map<UUID, String> participantsByUuid = new LinkedHashMap<>();
    private final Map<UUID, Integer> killsByUuid = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> hitsByUuid = new ConcurrentHashMap<>();
    private final Set<UUID> killedFirstUuids = ConcurrentHashMap.newKeySet();
    private final List<UUID> liveDeathOrder = new ArrayList<>();
    private final Set<UUID> pendingWinnerUuids = new LinkedHashSet<>();

    public GutitubowNativeBridge(Plugin plugin, RankService rankService, MatchTracker matchTracker) {
        this.plugin = plugin;
        this.rankService = rankService;
        this.matchTracker = matchTracker;
        this.logger = plugin.getLogger();
    }

    public boolean isActive() {
        return active;
    }

    @SuppressWarnings("unchecked")
    public boolean tryAttach() {
        Plugin gutitubowPlugin = Bukkit.getPluginManager().getPlugin("GutitubowFix");
        if (gutitubowPlugin == null) {
            gutitubowPlugin = Bukkit.getPluginManager().getPlugin("Gutitubow");
        }
        if (gutitubowPlugin == null) {
            logger.info("Gutitubow / GutitubowFix プラグインが見つからないため、ログ／汎用イベント読取モードで動作します。");
            return false;
        }
        this.gutitubowPlugin = gutitubowPlugin;

        try {
            ClassLoader cl = gutitubowPlugin.getClass().getClassLoader();
            Method mGetGame = gutitubowPlugin.getClass().getMethod("getGame");
            this.gameInstance = mGetGame.invoke(gutitubowPlugin);
            if (this.gameInstance == null) {
                logger.warning("Gutitubow.getGame() が null を返したため直接連携をスキップします。");
                return false;
            }

            // 2試合目以降の透明化バグ修正用: Gutitubow.flagManager (EntityFlagManager) への参照を取得
            try {
                Field fFlagMgr = gutitubowPlugin.getClass().getDeclaredField("flagManager");
                fFlagMgr.setAccessible(true);
                this.entityFlagManager = fFlagMgr.get(gutitubowPlugin);
                if (this.entityFlagManager != null) {
                    Class<?> fmClass = this.entityFlagManager.getClass();
                    this.mFlagRemoveViewer = fmClass.getMethod("removeViewer", Player.class);
                    this.mFlagRemoveEntity = fmClass.getMethod("removeEntity", Entity.class);
                    this.mFlagResendFlag = fmClass.getMethod("resendFlag", Player.class, Entity.class);
                    this.fClientSideFlags = fmClass.getDeclaredField("clientSideFlags");
                    this.fClientSideFlags.setAccessible(true);
                    logger.info("EntityFlagManager へのフックに成功しました（2試合目以降の透明化バグ自動修正が有効）。");
                }
            } catch (Throwable t) {
                logger.warning("EntityFlagManager の参照取得に失敗（通常リフレッシュのみ実行します）: " + t.getMessage());
            }

            Class<?> gameClass = Class.forName("com.azerl0.gutitubow.api.game.Game", true, cl);
            Class<?> gamePlayerClass = Class.forName("com.azerl0.gutitubow.gameplayer.GamePlayer", true, cl);
            Class<?> damageSourceClass = Class.forName("com.azerl0.gutitubow.damage.DamageSource", true, cl);

            Class<? extends Event> damageEventClass = (Class<? extends Event>)
                    Class.forName("com.azerl0.gutitubow.event.gameplayer.GamePlayerDamageEvent", true, cl);
            Class<? extends Event> killEventClass = (Class<? extends Event>)
                    Class.forName("com.azerl0.gutitubow.event.gameplayer.GamePlayerKillEvent", true, cl);
            Class<? extends Event> deathEventClass = (Class<? extends Event>)
                    Class.forName("com.azerl0.gutitubow.event.gameplayer.GamePlayerDeathEvent", true, cl);
            Class<? extends Event> winEventClass = (Class<? extends Event>)
                    Class.forName("com.azerl0.gutitubow.event.gameplayer.GamePlayerWinEvent", true, cl);

            this.mGameIsStarted = gameClass.getMethod("isStarted");
            this.mGameGetPlayers = gameClass.getMethod("getPlayers");
            this.mGameGetDeadPlayers = gameClass.getMethod("getDeadPlayers");
            this.mGameGetGamePlayer = gameClass.getMethod("getGamePlayer", Player.class);
            this.mGpGetPlayerUUID = gamePlayerClass.getMethod("getPlayerUUID");
            this.mGpGetPlayer = gamePlayerClass.getMethod("getPlayer");
            this.mGpGetTotalKill = gamePlayerClass.getMethod("getTotalKill");
            this.mGpGetTotalHit = gamePlayerClass.getMethod("getTotalHit");

            this.mDamageEventGetSource = damageEventClass.getMethod("getDamageSource");
            this.mDamageSourceGetDirectPlayer = damageSourceClass.getMethod("getDirectPlayer");
            this.mKillEventGetPlayer = killEventClass.getMethod("getPlayer");
            this.mKillEventGetTarget = killEventClass.getMethod("getTarget");
            this.mKillEventGetGamePlayer = killEventClass.getMethod("getGamePlayer");
            this.mDeathEventGetGamePlayer = deathEventClass.getMethod("getGamePlayer");
            this.mWinEventGetPlayer = winEventClass.getMethod("getPlayer");

            // 動的イベント登録
            var pm = Bukkit.getPluginManager();
            pm.registerEvent(damageEventClass, this, EventPriority.MONITOR, exec(this::onDamageEvent), plugin, false);
            pm.registerEvent(killEventClass, this, EventPriority.MONITOR, exec(this::onKillEvent), plugin, false);
            pm.registerEvent(deathEventClass, this, EventPriority.MONITOR, exec(this::onDeathEvent), plugin, true);
            pm.registerEvent(winEventClass, this, EventPriority.MONITOR, exec(this::onWinEvent), plugin, false);

            // 0.5秒ごとに試合開始・参加者・蘇生による deathOrder 変化を同期
            this.pollTask = Bukkit.getScheduler().runTaskTimer(plugin, this::pollGameState, 10L, 10L);

            this.active = true;
            this.matchTracker.setNativeBridgeActive(true);
            logger.info("AZerl0/Gutitubow 本体との直接連携を有効化しました（順位・キル・ヒットをイベント/APIから直接取得します）。");
            return true;
        } catch (Throwable t) {
            logger.warning("Gutitubow 本体との直接連携初期化に失敗したため汎用モードへフォールバックします: " + t.getMessage());
            return false;
        }
    }

    public void shutdown() {
        if (pollTask != null) {
            pollTask.cancel();
            pollTask = null;
        }
        if (pendingWinFinalizeTask != null) {
            pendingWinFinalizeTask.cancel();
            pendingWinFinalizeTask = null;
        }
        active = false;
    }

    private EventExecutor exec(java.util.function.Consumer<Event> handler) {
        return (listener, event) -> {
            try {
                handler.accept(event);
            } catch (Throwable t) {
                logger.warning("Gutitubowイベント処理エラー: " + t.getMessage());
            }
        };
    }

    private void pollGameState() {
        if (gameInstance == null) {
            return;
        }
        try {
            boolean started = (Boolean) mGameIsStarted.invoke(gameInstance);
            if (started && !lastGameStarted) {
                // 新規試合開始を検知 → 全員 0-0 リセット＆残留透明化フラグをクリア
                resetLiveState();
                fixAllPlayersVisibility(false);
                syncFromGameObject();
                logger.info("Gutitubow 本体の試合開始を検知しました（参加者 " + participantsByUuid.size() + " 名・0-0リセット）。");
            } else if (started) {
                syncFromGameObject();
            }
            lastGameStarted = started;
        } catch (Throwable ignored) {
        }
    }

    private void resetLiveState() {
        participantsByUuid.clear();
        killsByUuid.clear();
        hitsByUuid.clear();
        killedFirstUuids.clear();
        liveDeathOrder.clear();
        pendingWinnerUuids.clear();
        if (pendingWinFinalizeTask != null && !pendingWinFinalizeTask.isCancelled()) {
            pendingWinFinalizeTask.cancel();
            pendingWinFinalizeTask = null;
        }
    }

    private void syncFromGameObject() {
        try {
            Object playersObj = mGameGetPlayers.invoke(gameInstance);
            if (playersObj instanceof Collection<?> gpList) {
                for (Object gp : gpList) {
                    UUID uuid = (UUID) mGpGetPlayerUUID.invoke(gp);
                    String name = resolvePlayerName(gp, uuid);
                    if (uuid != null && name != null) {
                        participantsByUuid.put(uuid, name);
                        int k = (Integer) mGpGetTotalKill.invoke(gp);
                        int h = (Integer) mGpGetTotalHit.invoke(gp);
                        killsByUuid.put(uuid, k);
                        hitsByUuid.put(uuid, h);
                    }
                }
            }
            Object deadObj = mGameGetDeadPlayers.invoke(gameInstance);
            if (deadObj instanceof List<?> deadList) {
                liveDeathOrder.clear();
                for (Object gp : deadList) {
                    UUID uuid = (UUID) mGpGetPlayerUUID.invoke(gp);
                    if (uuid != null) {
                        liveDeathOrder.add(uuid);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void onDamageEvent(Event event) {
        try {
            Object source = mDamageEventGetSource.invoke(event);
            if (source == null) return;
            Player attacker = (Player) mDamageSourceGetDirectPlayer.invoke(source);
            if (attacker != null) {
                UUID uuid = attacker.getUniqueId();
                participantsByUuid.putIfAbsent(uuid, attacker.getName());
                // GamePlayer.onDealDamage() がこのイベント直後に totalHit + 1 するため、正確な値（現在値+1）を反映
                Object attackerGp = mGameGetGamePlayer.invoke(gameInstance, attacker);
                if (attackerGp != null) {
                    int currentHit = (Integer) mGpGetTotalHit.invoke(attackerGp);
                    hitsByUuid.put(uuid, currentHit + 1);
                } else {
                    hitsByUuid.merge(uuid, 1, Integer::sum);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void onKillEvent(Event event) {
        try {
            Player killer = (Player) mKillEventGetPlayer.invoke(event);
            Player victim = (Player) mKillEventGetTarget.invoke(event);
            if (killer != null) {
                UUID killerUuid = killer.getUniqueId();
                participantsByUuid.putIfAbsent(killerUuid, killer.getName());
                // GamePlayer.onKill() がこのイベント直後に totalKill + 1 するため、正確な値（現在値+1）を反映
                Object killerGp = mKillEventGetGamePlayer.invoke(event);
                if (killerGp != null) {
                    int currentKill = (Integer) mGpGetTotalKill.invoke(killerGp);
                    killsByUuid.put(killerUuid, currentKill + 1);
                } else {
                    killsByUuid.merge(killerUuid, 1, Integer::sum);
                }

                if (victim != null) {
                    participantsByUuid.putIfAbsent(victim.getUniqueId(), victim.getName());
                    Optional<String> topMcid = rankService.getCurrentTopPlayerMcid();
                    if (topMcid.isPresent() && topMcid.get().equalsIgnoreCase(victim.getName())) {
                        killedFirstUuids.add(killerUuid);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void onDeathEvent(Event event) {
        try {
            // GameImpl.kill() は deathEvent の直後に deathOrder.add() -> checkGameOver() -> reset() を呼ぶため、
            // このタイミングで現在の参加者・deathOrder をスナップショットし、死亡者を末尾に追加しておく
            syncFromGameObject();
            Object gp = mDeathEventGetGamePlayer.invoke(event);
            if (gp != null) {
                UUID uuid = (UUID) mGpGetPlayerUUID.invoke(gp);
                String name = resolvePlayerName(gp, uuid);
                if (uuid != null) {
                    if (name != null) {
                        participantsByUuid.put(uuid, name);
                    }
                    if (!liveDeathOrder.contains(uuid)) {
                        liveDeathOrder.add(uuid);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void onWinEvent(Event event) {
        try {
            Player winner = (Player) mWinEventGetPlayer.invoke(event);
            if (winner != null) {
                UUID uuid = winner.getUniqueId();
                participantsByUuid.put(uuid, winner.getName());
                pendingWinnerUuids.add(uuid);
            }
            // DUO/TRIO の複数勝者や、直後に発火する最終 GamePlayerKillEvent を確実に取り込むため 2tick 待機
            if (pendingWinFinalizeTask != null && !pendingWinFinalizeTask.isCancelled()) {
                pendingWinFinalizeTask.cancel();
            }
            pendingWinFinalizeTask = Bukkit.getScheduler().runTaskLater(plugin, this::finalizeNativeMatch, 2L);
        } catch (Throwable ignored) {
        }
    }

    private void finalizeNativeMatch() {
        pendingWinFinalizeTask = null;
        lastGameStarted = false;

        List<MatchPlayerResult> results = buildExactRankingResults();
        resetLiveState();

        // 2試合目以降の透明化バグ防止: 試合終了直後に EntityFlagManager の残留透明フラグを消去し全員のスキン表示を再同期
        Bukkit.getScheduler().runTaskLater(plugin, () -> fixAllPlayersVisibility(true), 5L);

        if (results.isEmpty()) {
            logger.info("Gutitubow の試合終了を検知しましたが、集計対象のプレイヤーが見つかりませんでした。");
            return;
        }

        logger.info("Gutitubow 本体の試合結果を " + results.size() + " 名分取得しました（1位: "
                + results.get(0).mcid() + "）。DB保存・Discord送信を実行します...");
        matchTracker.submitDirectResults(results);
    }

    private List<MatchPlayerResult> buildExactRankingResults() {
        record RankedItem(UUID uuid, String mcid, int placement) {}
        List<RankedItem> ordered = new ArrayList<>();
        Set<UUID> placed = new LinkedHashSet<>();

        // 1位: 勝者（SOLO は 1 名、DUO/TRIO は勝利チーム全員が 1 位）
        for (UUID winUuid : pendingWinnerUuids) {
            String name = participantsByUuid.getOrDefault(winUuid, resolveOfflineName(winUuid));
            if (name != null && placed.add(winUuid)) {
                ordered.add(new RankedItem(winUuid, name, 1));
            }
        }

        // 2位以降: deathOrder の逆順（最後に死んだ人が 2 位、最初に死んだ人が最下位）
        int nextRank = ordered.isEmpty() ? 1 : 2;
        List<UUID> reversedDeaths = new ArrayList<>(liveDeathOrder);
        Collections.reverse(reversedDeaths);
        for (UUID deadUuid : reversedDeaths) {
            if (placed.contains(deadUuid)) {
                continue;
            }
            String name = participantsByUuid.getOrDefault(deadUuid, resolveOfflineName(deadUuid));
            if (name != null && placed.add(deadUuid)) {
                ordered.add(new RankedItem(deadUuid, name, nextRank++));
            }
        }

        // 万一 deathOrder に入っていない参加者が残っていれば末尾に追加
        for (Map.Entry<UUID, String> e : participantsByUuid.entrySet()) {
            if (placed.add(e.getKey())) {
                ordered.add(new RankedItem(e.getKey(), e.getValue(), nextRank++));
            }
        }

        if (ordered.isEmpty()) {
            return List.of();
        }

        int maxPlacement = ordered.stream().mapToInt(RankedItem::placement).max().orElse(1);
        boolean markLast = ordered.size() >= 2;

        List<MatchPlayerResult> results = new ArrayList<>(ordered.size());
        for (RankedItem item : ordered) {
            int kills = killsByUuid.getOrDefault(item.uuid(), 0);
            int hits = hitsByUuid.getOrDefault(item.uuid(), 0);
            boolean killedFirst = killedFirstUuids.contains(item.uuid());
            boolean isLast = markLast && item.placement() == maxPlacement;
            results.add(new MatchPlayerResult(item.mcid(), item.placement(), hits, kills, killedFirst, isLast));
        }
        return results;
    }

    /**
     * AZerl0/Gutitubow の EntityFlagManager に残留した透明化ビット(0x20)および
     * INVISIBILITY ポーション・非表示状態を全オンラインプレイヤー分クリアしてスキン表示を修復する。
     *
     * @param fullRespawnPacket true の場合、hidePlayer -> 2tick後 showPlayer でクライアント側のエンティティ/スキンを完全再描画する
     */
    public void fixAllPlayersVisibility(boolean fullRespawnPacket) {
        // 1. EntityFlagManager.clientSideFlags に残留した 0x20 (INVISIBLE) を一括クリア
        if (entityFlagManager != null) {
            try {
                if (fClientSideFlags != null) {
                    Object mapObj = fClientSideFlags.get(entityFlagManager);
                    if (mapObj instanceof Map<?, ?> map) {
                        map.clear();
                    }
                }
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (mFlagRemoveViewer != null) mFlagRemoveViewer.invoke(entityFlagManager, p);
                    if (mFlagRemoveEntity != null) mFlagRemoveEntity.invoke(entityFlagManager, p);
                }
            } catch (Throwable t) {
                logger.warning("EntityFlagManager のフラグクリア中にエラー: " + t.getMessage());
            }
        }

        // 2. サーバー側の透明化状態・ポーション効果を解除し、クリーンなメタデータ(0x00)を再送
        List<Player> online = new ArrayList<>(Bukkit.getOnlinePlayers());
        for (Player target : online) {
            target.removePotionEffect(PotionEffectType.INVISIBILITY);
            target.setInvisible(false);
        }

        for (Player viewer : online) {
            for (Player target : online) {
                if (viewer.getUniqueId().equals(target.getUniqueId())) continue;
                if (gutitubowPlugin != null) {
                    viewer.showPlayer(gutitubowPlugin, target);
                }
                viewer.showPlayer(plugin, target);
                if (entityFlagManager != null && mFlagResendFlag != null) {
                    try {
                        mFlagResendFlag.invoke(entityFlagManager, viewer, target);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        // 3. クライアント側でエンティティ描画が壊れている場合に備え、hide -> show でスキン/モデルを完全再送
        if (fullRespawnPacket && online.size() >= 2) {
            for (Player viewer : online) {
                for (Player target : online) {
                    if (viewer.getUniqueId().equals(target.getUniqueId())) continue;
                    viewer.hidePlayer(plugin, target);
                }
            }
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                for (Player viewer : Bukkit.getOnlinePlayers()) {
                    for (Player target : Bukkit.getOnlinePlayers()) {
                        if (viewer.getUniqueId().equals(target.getUniqueId())) continue;
                        viewer.showPlayer(plugin, target);
                        if (gutitubowPlugin != null) {
                            viewer.showPlayer(gutitubowPlugin, target);
                        }
                        if (entityFlagManager != null && mFlagResendFlag != null) {
                            try {
                                mFlagResendFlag.invoke(entityFlagManager, viewer, target);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
            }, 2L);
        }
    }

    private String resolvePlayerName(Object gp, UUID uuid) {
        try {
            Player p = (Player) mGpGetPlayer.invoke(gp);
            if (p != null) {
                return p.getName();
            }
        } catch (Throwable ignored) {
        }
        return resolveOfflineName(uuid);
    }

    private String resolveOfflineName(UUID uuid) {
        if (uuid == null) return null;
        Player online = Bukkit.getPlayer(uuid);
        if (online != null) return online.getName();
        OfflinePlayer off = Bukkit.getOfflinePlayer(uuid);
        return off.getName();
    }
}
