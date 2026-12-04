package com.gutitubow.connect;

import com.gutitubow.connect.command.ClearAllCommand;
import com.gutitubow.connect.command.GutitubowCommand;
import com.gutitubow.connect.config.PluginConfig;
import com.gutitubow.connect.db.DatabaseManager;
import com.gutitubow.connect.discord.DiscordScoreboardManager;
import com.gutitubow.connect.discord.DiscordService;
import com.gutitubow.connect.discord.DiscordSlashCommandListener;
import com.gutitubow.connect.rank.RankService;
import com.gutitubow.connect.tracker.CombatFallbackListener;
import com.gutitubow.connect.tracker.GutitubowNativeBridge;
import com.gutitubow.connect.tracker.Log4jChatInterceptor;
import com.gutitubow.connect.tracker.MatchTracker;
import com.gutitubow.connect.tracker.ScoreboardDataReader;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionDefault;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

public class GutitubowConnectPlugin extends JavaPlugin {

    private volatile PluginConfig pluginConfig;
    private DatabaseManager databaseManager;
    private RankService rankService;
    private DiscordService discordService;
    private DiscordScoreboardManager discordScoreboardManager;
    private DiscordSlashCommandListener slashCommandListener;
    private ScoreboardDataReader scoreboardDataReader;
    private MatchTracker matchTracker;
    private GutitubowNativeBridge nativeBridge;
    private Log4jChatInterceptor logInterceptor;
    private BukkitTask refreshTask;
    private BukkitTask snapshotTask;
    private BukkitTask registrationWatchTask;
    private final Set<UUID> unregisteredOnlinePlayers = ConcurrentHashMap.newKeySet();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.pluginConfig = new PluginConfig(getConfig(), getLogger());

        this.databaseManager = new DatabaseManager(getLogger());
        this.rankService = new RankService(this, databaseManager, getLogger());
        this.discordService = new DiscordService(getLogger());
        this.discordScoreboardManager = new DiscordScoreboardManager(
                this,
                this::getPluginConfig,
                rankService,
                discordService::getJda
        );
        this.slashCommandListener = new DiscordSlashCommandListener(
                this::getPluginConfig,
                databaseManager,
                rankService,
                discordScoreboardManager,
                this::setRankEnabled,
                getLogger()
        );
        this.scoreboardDataReader = new ScoreboardDataReader();
        this.matchTracker = new MatchTracker(
                this,
                this::getPluginConfig,
                rankService,
                discordService,
                discordScoreboardManager,
                scoreboardDataReader
        );

        // AZerl0/Gutitubow 本体との直接連携を試行（導入されていればAPI/イベントから直接取得）
        this.nativeBridge = new GutitubowNativeBridge(this, rankService, matchTracker);
        boolean bridged = this.nativeBridge.tryAttach();

        // イベントリスナー登録（本体連携がない場合のみ汎用フォールバックを有効化）
        if (!bridged) {
            CombatFallbackListener combatListener = new CombatFallbackListener(this::getPluginConfig, matchTracker);
            this.matchTracker.setCombatResetCallback(combatListener::resetCombatState);
            getServer().getPluginManager().registerEvents(combatListener, this);
        }
        getServer().getPluginManager().registerEvents(new Listener() {
            @EventHandler
            public void onJoin(PlayerJoinEvent event) {
                handlePlayerJoinAsync(event.getPlayer());
            }

            @EventHandler
            public void onQuit(PlayerQuitEvent event) {
                unregisteredOnlinePlayers.remove(event.getPlayer().getUniqueId());
            }
        }, this);

        // Log4j インターセプター接続
        this.logInterceptor = new Log4jChatInterceptor(matchTracker::handleMessageLine);
        if (pluginConfig.isListenConsoleLog()) {
            logInterceptor.attach();
        }

        // 権限登録（Paper プラグイン仕様）
        Permission adminPerm = new Permission("gutitubowconnect.admin", "GutitubowConnectの管理コマンド実行を許可", PermissionDefault.OP);
        if (getServer().getPluginManager().getPermission(adminPerm.getName()) == null) {
            getServer().getPluginManager().addPermission(adminPerm);
        }

        // Paper Lifecycle API でコマンド登録
        GutitubowCommand gbcCmd = new GutitubowCommand(this, scoreboardDataReader);
        ClearAllCommand clearAllCmd = new ClearAllCommand();
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            event.registrar().register("gbconnect", "GutitubowConnectの管理コマンド", List.of("gbc"), gbcCmd);
            event.registrar().register("c", "全プレイヤーの持ち物をクリアします", clearAllCmd);
        });

        // DB・Discord接続はメインスレッドを止めないよう非同期で初期化
        connectServicesAsync(null);
        startScoreboardRefreshTask();
        startMatchSnapshotTask();
        startRegistrationWatchTask();

        getLogger().info("GutitubowConnect を有効化しました。");
    }

    @Override
    public void onDisable() {
        if (registrationWatchTask != null) {
            registrationWatchTask.cancel();
            registrationWatchTask = null;
        }
        if (nativeBridge != null) {
            nativeBridge.shutdown();
        }
        if (snapshotTask != null) {
            snapshotTask.cancel();
            snapshotTask = null;
        }
        if (refreshTask != null) {
            refreshTask.cancel();
            refreshTask = null;
        }
        if (logInterceptor != null) {
            logInterceptor.detach();
        }
        if (slashCommandListener != null) {
            slashCommandListener.shutdown();
        }
        if (discordService != null) {
            discordService.shutdown();
        }
        if (databaseManager != null) {
            databaseManager.close();
        }
        getLogger().info("GutitubowConnect を無効化しました。");
    }

    public void reloadPluginAsync(Consumer<String> feedback) {
        reloadConfig();
        this.pluginConfig = new PluginConfig(getConfig(), getLogger());
        this.discordScoreboardManager.loadState();

        if (logInterceptor != null) {
            if (pluginConfig.isListenConsoleLog()) {
                logInterceptor.attach();
            } else {
                logInterceptor.detach();
            }
        }

        startScoreboardRefreshTask();
        connectServicesAsync(feedback);
    }

    private void connectServicesAsync(Consumer<String> feedback) {
        PluginConfig cfg = this.pluginConfig;
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            StringBuilder status = new StringBuilder();
            if (!cfg.isDatabaseEnabled()) {
                databaseManager.close();
                getLogger().info("データベース連携は OFF のため、試合結果は Discord のみへ送信します。");
                status.append("§eDB連携OFF（Discordのみ送信モード）");
            } else {
                try {
                    databaseManager.connect(cfg);
                    if (!databaseManager.isConnected()) {
                        throw new IllegalStateException("データベース接続を確立できませんでした。");
                    }
                    List<String> onlineNames = Bukkit.getOnlinePlayers().stream().map(Player::getName).toList();
                    rankService.refreshCache(onlineNames);
                    status.append("§aDB接続OK");
                } catch (Exception e) {
                    getLogger().severe("データベース連携がONですが接続に失敗したため、サーバーを停止します: " + e.getMessage());
                    Bukkit.getScheduler().runTask(this, () -> {
                        if (feedback != null) {
                            feedback.accept("§c[GutitubowConnect] DB接続に失敗したためサーバーを停止します: " + e.getMessage());
                        }
                        Bukkit.shutdown();
                    });
                    return;
                }
            }

            discordService.connect(cfg, slashCommandListener);
            if (cfg.isDiscordEnabled()) {
                status.append(" §7/ ").append(discordService.isConnected() ? "§aDiscord接続OK" : "§cDiscord未接続");
                if (discordService.isConnected() && discordScoreboardManager.isEnabled()) {
                    discordScoreboardManager.refreshNow(false);
                }
            }

            if (feedback != null) {
                Bukkit.getScheduler().runTask(this, () ->
                        feedback.accept("§e[GutitubowConnect] 再読み込み完了: " + status));
            }
        });
    }

    private void startScoreboardRefreshTask() {
        if (refreshTask != null) {
            refreshTask.cancel();
        }
        long periodTicks = pluginConfig.getDiscordScoreboardRefreshIntervalSeconds() * 20L;
        refreshTask = Bukkit.getScheduler().runTaskTimerAsynchronously(this, () -> {
            if (!databaseManager.isConnected()) {
                return;
            }
            var flushed = rankService.flushPendingPoints();
            notifyFlushedPlayersOnMainThread(flushed);
            List<String> onlineNames = Bukkit.getOnlinePlayers().stream().map(Player::getName).toList();
            rankService.refreshCache(onlineNames);
            if (discordService.isConnected() && discordScoreboardManager.isEnabled()) {
                discordScoreboardManager.refreshNow(false);
            }
        }, periodTicks, periodTicks);
    }

    public synchronized boolean setRankEnabled(boolean enabled) {
        this.pluginConfig.setRankEnabled(enabled);
        Bukkit.getScheduler().runTask(this, () -> {
            getConfig().set("rank.enabled", enabled);
            saveConfig();
        });
        return enabled;
    }

    public boolean toggleRankEnabled() {
        return setRankEnabled(!this.pluginConfig.isRankEnabled());
    }

    private void handlePlayerJoinAsync(Player player) {
        if (!databaseManager.isConnected()) {
            return;
        }
        String mcid = player.getName();
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            // 保留ポイントがあれば登録チェック＆自動反映
            var flushed = rankService.flushPendingPoints();
            notifyFlushedPlayersOnMainThread(flushed);
            boolean justFlushed = flushed.stream().anyMatch(f -> f.mcid().equalsIgnoreCase(mcid));
            if (justFlushed) {
                if (discordService.isConnected() && discordScoreboardManager.isEnabled()) {
                    discordScoreboardManager.refreshNow(false);
                }
                return;
            }
            try {
                var opt = databaseManager.findUserByMcid(mcid);
                if (opt.isPresent()) {
                    unregisteredOnlinePlayers.remove(player.getUniqueId());
                    rankService.updateCachedUser(opt.get());
                } else {
                    unregisteredOnlinePlayers.add(player.getUniqueId());
                    int pending = rankService.getPendingPoints(mcid);
                    Bukkit.getScheduler().runTask(this, () -> {
                        if (!player.isOnline()) return;
                        player.sendMessage("§e[Gutitubow] §fまだランクDBに未登録です。Discordで §b/set mcid:" + mcid + " §f（統合版は §bis_bedrock:True§f）を実行してください。");
                        if (pending > 0) {
                            player.sendMessage("§7（現在 §e" + pending + " P §7を一時保留中です。登録すると自動反映されます）");
                        }
                    });
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void startRegistrationWatchTask() {
        if (registrationWatchTask != null) {
            registrationWatchTask.cancel();
        }
        // 15秒ごとに未登録オンラインプレイヤーと保留ポイントの登録完了をチェックして即時反映
        registrationWatchTask = Bukkit.getScheduler().runTaskTimerAsynchronously(this, () -> {
            if (!databaseManager.isConnected()) {
                return;
            }
            var flushed = rankService.flushPendingPoints();
            notifyFlushedPlayersOnMainThread(flushed);
            if (!flushed.isEmpty() && discordService.isConnected() && discordScoreboardManager.isEnabled()) {
                discordScoreboardManager.refreshNow(false);
            }

            for (UUID uuid : List.copyOf(unregisteredOnlinePlayers)) {
                Player online = Bukkit.getPlayer(uuid);
                if (online == null || !online.isOnline()) {
                    unregisteredOnlinePlayers.remove(uuid);
                    continue;
                }
                String name = online.getName();
                boolean alreadyNotified = flushed.stream().anyMatch(f -> f.mcid().equalsIgnoreCase(name));
                if (alreadyNotified) {
                    unregisteredOnlinePlayers.remove(uuid);
                    continue;
                }
                try {
                    var opt = databaseManager.findUserByMcid(name);
                    if (opt.isPresent()) {
                        unregisteredOnlinePlayers.remove(uuid);
                        var user = opt.get();
                        rankService.updateCachedUser(user);
                        Bukkit.getScheduler().runTask(this, () -> {
                            if (online.isOnline()) {
                                online.sendMessage("§a[Gutitubow] Discord での登録を確認しました！（現在ポイント: §e" + user.points() + " P§a）");
                            }
                        });
                    }
                } catch (Exception ignored) {
                }
            }
        }, 300L, 300L);
    }

    private void notifyFlushedPlayersOnMainThread(List<RankService.FlushedPendingResult> flushed) {
        if (flushed.isEmpty()) {
            return;
        }
        Bukkit.getScheduler().runTask(this, () -> {
            for (var f : flushed) {
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (p.getName().equalsIgnoreCase(f.mcid())) {
                        unregisteredOnlinePlayers.remove(p.getUniqueId());
                        p.sendMessage("§a[Gutitubow] 登録を確認しました！保留していた §e+" + f.addedPoints()
                                + " P §aを自動反映しました（現在: §e" + f.newTotalPoints() + " P§a）。");
                        break;
                    }
                }
            }
        });
    }

    private void startMatchSnapshotTask() {
        if (snapshotTask != null) {
            snapshotTask.cancel();
        }
        // 1秒ごとにGutitubowのスコアボード（HIT/KILL/RANK）をスナップショット（終了時リセット対策）
        snapshotTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (!Bukkit.getOnlinePlayers().isEmpty() && matchTracker != null) {
                matchTracker.captureScoreboardSnapshotOnMainThread();
            }
        }, 20L, 20L);
    }

    public PluginConfig getPluginConfig() {
        return pluginConfig;
    }

    public DatabaseManager getDatabaseManager() {
        return databaseManager;
    }

    public RankService getRankService() {
        return rankService;
    }

    public DiscordService getDiscordService() {
        return discordService;
    }

    public DiscordScoreboardManager getDiscordScoreboardManager() {
        return discordScoreboardManager;
    }

    public MatchTracker getMatchTracker() {
        return matchTracker;
    }

    public boolean isNativeGutitubowBridged() {
        return nativeBridge != null && nativeBridge.isActive();
    }

    public void fixAllPlayersVisibility(boolean fullRespawnPacket) {
        if (nativeBridge != null) {
            nativeBridge.fixAllPlayersVisibility(fullRespawnPacket);
        }
    }
}
