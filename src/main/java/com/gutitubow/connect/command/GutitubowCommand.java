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
            case "sb", "scoreboard" -> handleDiscordScoreboard(sender, label, args);
            case "status" -> {
                boolean dbOk = plugin.getDatabaseManager().isConnected();
                boolean discordOk = plugin.getDiscordService().isConnected();
                boolean inGame = plugin.getMatchTracker().isMatchInProgress();
                boolean debug = plugin.getPluginConfig().isReaderDebug();
                DiscordScoreboardManager dsb = plugin.getDiscordScoreboardManager();
                String sbCh = (dsb.getChannelId() != null && !dsb.getChannelId().isBlank()) ? dsb.getChannelId() : "未設定";

                sender.sendMessage("§6=== GutitubowConnect ステータス ===");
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
        sender.sendMessage("§e/" + label + " sb <on|off|toggle|refresh|status> §7- DiscordスコアボードのON/OFF・更新");
        sender.sendMessage("§e/" + label + " status §7- DB・Discord接続状態を確認");
        sender.sendMessage("§e/" + label + " reload §7- config.ymlを再読み込み");
        sender.sendMessage("§e/" + label + " debug [on|off] §7- Gutitubowログ読取のデバッグ出力切替");
        sender.sendMessage("§e/" + label + " dump-sb §7- メインスコアボードObjective一覧を表示");
        sender.sendMessage("§e/" + label + " record <mcid> <順位> <ヒット> <キル> [killedFirst] [isLast] §7- 手動結果登録");
        sender.sendMessage("§e/" + label + " finish §7- 現在の計測結果を手動確定・送信");
    }

    @Override
    public Collection<String> suggest(CommandSourceStack source, String[] args) {
        if (!source.getSender().hasPermission(ADMIN_PERMISSION)) {
            return List.of();
        }
        if (args.length == 0) {
            return List.of("sb", "status", "reload", "debug", "dump-sb", "record", "finish");
        }
        if (args.length == 1) {
            String prefix = args[0].toLowerCase();
            return List.of("sb", "status", "reload", "debug", "dump-sb", "record", "finish").stream()
                    .filter(s -> s.startsWith(prefix))
                    .toList();
        }
        if (args.length == 2) {
            String sub = args[0].toLowerCase();
            String prefix = args[1].toLowerCase();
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
            if (sub.equals("record")) {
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
