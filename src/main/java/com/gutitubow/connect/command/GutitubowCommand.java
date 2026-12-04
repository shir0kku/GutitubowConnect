package com.gutitubow.connect.command;

import com.gutitubow.connect.GutitubowConnectPlugin;
import com.gutitubow.connect.discord.DiscordScoreboardManager;
import com.gutitubow.connect.model.MatchPlayerResult;
import com.gutitubow.connect.tracker.ScoreboardDataReader;
import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.Collection;
import java.util.List;

/**
 * Paper ネイティブコマンド: /gbconnect <sb|status|reload|debug|dump-sb|record|finish>
 */
public class GutitubowCommand implements BasicCommand {

    private static final String ADMIN_PERMISSION = "gutitubowconnect.admin";

    private final GutitubowConnectPlugin plugin;
    private final ScoreboardDataReader scoreboardReader;

    public GutitubowCommand(GutitubowConnectPlugin plugin, ScoreboardDataReader scoreboardReader) {
        this.plugin = plugin;
        this.scoreboardReader = scoreboardReader;
    }

    @Override
    public String permission() {
        return ADMIN_PERMISSION;
    }

    @Override
    public void execute(CommandSourceStack source, String[] args) {
        CommandSender sender = source.getSender();
        if (!checkAdmin(sender)) {
            return;
        }
        String label = "gbconnect";
        if (args.length == 0) {
            sendHelp(sender, label);
            return;
        }

        String sub = args[0].toLowerCase();
        switch (sub) {
            case "rank" -> handleRankToggle(sender, label, args);
            case "sb", "scoreboard" -> handleDiscordScoreboard(sender, label, args);
            case "status" -> {
                boolean rankOn = plugin.getPluginConfig().isRankEnabled();
                boolean dbOk = plugin.getDatabaseManager().isConnected();
                boolean discordOk = plugin.getDiscordService().isConnected();
                boolean inGame = plugin.getMatchTracker().isMatchInProgress();
                boolean debug = plugin.getPluginConfig().isReaderDebug();
                DiscordScoreboardManager dsb = plugin.getDiscordScoreboardManager();
                String sbCh = (dsb.getChannelId() != null && !dsb.getChannelId().isBlank()) ? dsb.getChannelId() : "未設定";

                sender.sendMessage("§6=== GutitubowConnect ステータス ===");
                sender.sendMessage("§7Gutitubow本体連携: " + (plugin.isNativeGutitubowBridged() ? "§a有効（API/イベント直接取得）" : "§e汎用モード（ログ/スコアボード読取）"));
                sender.sendMessage("§7ランク機能: " + (rankOn ? "§aON（DBへポイント加算）" : "§cOFF（ポイント加算なし・試合結果のみ送信）"));
                sender.sendMessage("§7PostgreSQL DB: " + (dbOk ? "§a接続済み" : "§c未接続（試合結果はDiscordのみ送信）"));
                sender.sendMessage("§7Discord Bot: " + (discordOk ? "§a接続済み" : "§c未接続"));
                sender.sendMessage("§7Discordスコアボード: " + (dsb.isEnabled() ? "§aON" : "§cOFF") + " §7(CH: §f" + sbCh + "§7)");
                sender.sendMessage("§7試合計測状態: " + (inGame ? "§e試合中" : "§7待機中"));
                sender.sendMessage("§7デバッグモード: " + (debug ? "§aON" : "§7OFF"));
                sender.sendMessage("§7キャッシュ済みプレイヤー数: §f" + plugin.getRankService().getCachedPlayerCount());
            }
            case "reload" -> {
                sender.sendMessage("§e[GutitubowConnect] 設定を再読み込みしています...");
                plugin.reloadPluginAsync(sender::sendMessage);
            }
            case "debug" -> {
                boolean next;
                if (args.length >= 2 && args[1].equalsIgnoreCase("on")) {
                    next = true;
                } else if (args.length >= 2 && args[1].equalsIgnoreCase("off")) {
                    next = false;
                } else {
                    next = !plugin.getPluginConfig().isReaderDebug();
                }
                plugin.getPluginConfig().setReaderDebug(next);
                sender.sendMessage("§e[GutitubowConnect] デバッグログを " + (next ? "§aON" : "§cOFF") + " §eにしました（コンソールを確認してください）。");
            }
            case "dump-sb" -> {
                sender.sendMessage("§6=== メインスコアボード Objective 一覧 ===");
                for (String line : scoreboardReader.dumpAllObjectives()) {
                    sender.sendMessage("§7" + line);
                }
            }
            case "finish" -> {
                sender.sendMessage("§e[GutitubowConnect] 現在の試合結果を手動で確定・送信します...");
                plugin.getMatchTracker().finalizeMatchOnMainThread();
            }
            case "fixskin" -> {
                plugin.fixAllPlayersVisibility(true);
                sender.sendMessage("§a[GutitubowConnect] 全プレイヤーの透明化フラグをリセットし、スキン表示を再同期しました。");
            }
            case "check" -> handleCheckRegistration(sender, args);
            case "record" -> {
                if (args.length < 5) {
                    sender.sendMessage("§e使い方: /" + label + " record <mcid> <順位> <ヒット> <キル> [killedFirst:true/false] [isLast:true/false]");
                    return;
                }
                try {
                    String mcid = args[1];
                    int rank = Integer.parseInt(args[2]);
                    int hits = Integer.parseInt(args[3]);
                    int kills = Integer.parseInt(args[4]);
                    boolean killedFirst = args.length >= 6 && Boolean.parseBoolean(args[5]);
                    boolean isLast = args.length >= 7 && Boolean.parseBoolean(args[6]);

                    MatchPlayerResult mr = new MatchPlayerResult(mcid, rank, hits, kills, killedFirst, isLast);
                    sender.sendMessage("§e[GutitubowConnect] 送信処理中...");
                    plugin.getMatchTracker().recordManualResult(mr, sender::sendMessage);
                } catch (NumberFormatException e) {
                    sender.sendMessage("§c順位・ヒット数・キル数は数値で入力してください。");
                }
            }
            default -> sendHelp(sender, label);
        }
    }

    private void handleRankToggle(CommandSender sender, String label, String[] args) {
        String action = args.length >= 2 ? args[1].toLowerCase() : "toggle";
        switch (action) {
            case "status" -> {
                boolean on = plugin.getPluginConfig().isRankEnabled();
                sender.sendMessage("§6[GutitubowConnect] ランク機能: "
                        + (on ? "§aON §7(DBへポイント加算します)" : "§cOFF §7(ポイント加算せず試合結果のみDiscordへ送信します)"));
            }
            case "on" -> {
                plugin.setRankEnabled(true);
                sender.sendMessage("§a[GutitubowConnect] ランク機能を §lON §aにしました（DBへポイント加算します）。");
            }
            case "off" -> {
                plugin.setRankEnabled(false);
                sender.sendMessage("§7[GutitubowConnect] ランク機能を §c§lOFF §7にしました（ポイント加算せず試合結果のみDiscordへ送信します）。");
            }
            case "toggle" -> {
                boolean next = plugin.toggleRankEnabled();
                sender.sendMessage(next
                        ? "§a[GutitubowConnect] ランク機能を §lON §aにしました（DBへポイント加算します）。"
                        : "§7[GutitubowConnect] ランク機能を §c§lOFF §7にしました（ポイント加算せず試合結果のみDiscordへ送信します）。");
            }
            default -> sender.sendMessage("§e使い方: /" + label + " rank <on|off|toggle|status>");
        }
    }

    private void handleCheckRegistration(CommandSender sender, String[] args) {
        String targetMcid;
        if (args.length >= 2) {
            targetMcid = args[1];
        } else if (sender instanceof Player p) {
            targetMcid = p.getName();
        } else {
            sender.sendMessage("§e使い方: /gbconnect check <mcid>");
            return;
        }

        if (!plugin.getDatabaseManager().isConnected()) {
            sender.sendMessage("§cPostgreSQL DB に接続されていません（/gbconnect status を確認してください）。");
            return;
        }

        sender.sendMessage("§e[GutitubowConnect] DB登録状態を確認中: " + targetMcid + " ...");
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                var flushed = plugin.getRankService().flushPendingPoints();
                var opt = plugin.getDatabaseManager().findUserByMcid(targetMcid);
                int pending = plugin.getRankService().getPendingPoints(targetMcid);

                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (opt.isPresent()) {
                        var u = opt.get();
                        plugin.getRankService().updateCachedUser(u);
                        sender.sendMessage("§a[GutitubowConnect] 登録済み: §f" + u.gameUsername()
                                + " §7| ポイント: §e" + u.points() + " P §7| BE: §f" + u.isBedrock());
                        if (!flushed.isEmpty()) {
                            sender.sendMessage("§a保留ポイントの反映を実行しました（" + flushed.size() + " 件）。");
                        }
                    } else {
                        sender.sendMessage("§c[GutitubowConnect] DB未登録: §f" + targetMcid
                                + " §7(保留ポイント: §e" + pending + " P§7)");
                        sender.sendMessage("§7※ Discordで /set mcid:" + targetMcid + " を実行したか、MCIDの綴りを確認してください。");
                    }
                });
            } catch (Exception e) {
                Bukkit.getScheduler().runTask(plugin, () ->
                        sender.sendMessage("§c[GutitubowConnect] DB照会エラー: " + e.getMessage()));
            }
        });
    }

    private void handleDiscordScoreboard(CommandSender sender, String label, String[] args) {
        DiscordScoreboardManager dsb = plugin.getDiscordScoreboardManager();
        String action = args.length >= 2 ? args[1].toLowerCase() : "toggle";

        switch (action) {
            case "status" -> {
                String ch = (dsb.getChannelId() != null && !dsb.getChannelId().isBlank()) ? dsb.getChannelId() : "未設定";
                sender.sendMessage("§6[GutitubowConnect] Discordスコアボード: "
                        + (dsb.isEnabled() ? "§aON" : "§cOFF") + " §7(チャンネルID: §f" + ch + "§7)");
            }
            case "on", "off", "toggle", "refresh" -> {
                sender.sendMessage("§e[GutitubowConnect] Discordスコアボードを処理中...");
                Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
                    String resultMsg;
                    if (action.equals("refresh")) {
                        if (!dsb.isEnabled()) {
                            resultMsg = "§cDiscordスコアボードは現在 OFF です。/" + label + " sb on で有効にしてください。";
                        } else {
                            boolean ok = dsb.refreshNow(true);
                            resultMsg = ok
                                    ? "§aDiscordスコアボードを最新データで更新しました。"
                                    : "§c更新に失敗しました（チャンネルIDやDiscord Bot接続を確認してください）。";
                        }
                    } else {
                        boolean state = switch (action) {
                            case "on" -> dsb.setEnabled(true);
                            case "off" -> dsb.setEnabled(false);
                            default -> dsb.toggle();
                        };
                        resultMsg = state
                                ? "§aDiscordスコアボードを §lON §aにしました。"
                                : "§7Discordスコアボードを §c§lOFF §7にしました。";
                    }
                    Bukkit.getScheduler().runTask(plugin, () -> sender.sendMessage(resultMsg));
                });
            }
            default -> sender.sendMessage("§e使い方: /" + label + " sb <on|off|toggle|refresh|status>");
        }
    }

    private boolean checkAdmin(CommandSender sender) {
        if (!sender.hasPermission(ADMIN_PERMISSION)) {
            sender.sendMessage("§c権限がありません (" + ADMIN_PERMISSION + ")。");
            return false;
        }
        return true;
    }

    private void sendHelp(CommandSender sender, String label) {
        sender.sendMessage("§6=== GutitubowConnect コマンド ===");
        sender.sendMessage("§e/" + label + " rank <on|off|toggle|status> §7- ランク機能（DBポイント加算）のON/OFF切替");
        sender.sendMessage("§e/" + label + " sb <on|off|toggle|refresh|status> §7- DiscordスコアボードのON/OFF・更新");
        sender.sendMessage("§e/" + label + " status §7- DB・Discord接続状態を確認");
        sender.sendMessage("§e/" + label + " reload §7- config.ymlを再読み込み");
        sender.sendMessage("§e/" + label + " debug [on|off] §7- Gutitubowログ読取のデバッグ出力切替");
        sender.sendMessage("§e/" + label + " dump-sb §7- メインスコアボードObjective一覧を表示");
        sender.sendMessage("§e/" + label + " fixskin §7- 全員の透明化バグ（スキン非表示）を即時修復");
        sender.sendMessage("§e/" + label + " check [mcid] §7- DB登録状態・残高を即時確認＆保留ポイント反映");
        sender.sendMessage("§e/" + label + " record <mcid> <順位> <ヒット> <キル> [killedFirst] [isLast] §7- 手動結果登録");
        sender.sendMessage("§e/" + label + " finish §7- 現在の計測結果を手動確定・送信");
    }

    @Override
    public Collection<String> suggest(CommandSourceStack source, String[] args) {
        if (!source.getSender().hasPermission(ADMIN_PERMISSION)) {
            return List.of();
        }
        if (args.length == 0) {
            return List.of("rank", "sb", "status", "reload", "debug", "dump-sb", "fixskin", "check", "record", "finish");
        }
        if (args.length == 1) {
            String prefix = args[0].toLowerCase();
            return List.of("rank", "sb", "status", "reload", "debug", "dump-sb", "fixskin", "check", "record", "finish").stream()
                    .filter(s -> s.startsWith(prefix))
                    .toList();
        }
        if (args.length == 2) {
            String sub = args[0].toLowerCase();
            String prefix = args[1].toLowerCase();
            if (sub.equals("rank")) {
                return List.of("on", "off", "toggle", "status").stream()
                        .filter(s -> s.startsWith(prefix))
                        .toList();
            }
            if (sub.equals("sb") || sub.equals("scoreboard")) {
                return List.of("on", "off", "toggle", "refresh", "status").stream()
                        .filter(s -> s.startsWith(prefix))
                        .toList();
            }
            if (sub.equals("debug")) {
                return List.of("on", "off").stream()
                        .filter(s -> s.startsWith(prefix))
                        .toList();
            }
            if (sub.equals("record") || sub.equals("check")) {
                return Bukkit.getOnlinePlayers().stream()
                        .map(Player::getName)
                        .filter(n -> n.toLowerCase().startsWith(prefix))
                        .toList();
            }
        }
        if (args.length == 6 || args.length == 7) {
            if (args[0].equalsIgnoreCase("record")) {
                String prefix = args[args.length - 1].toLowerCase();
                return List.of("false", "true").stream()
                        .filter(s -> s.startsWith(prefix))
                        .toList();
            }
        }
        return List.of();
    }
}
