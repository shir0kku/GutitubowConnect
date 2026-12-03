package com.gutitubow.connect.discord;

import com.gutitubow.connect.config.PluginConfig;
import com.gutitubow.connect.model.RankTier;
import com.gutitubow.connect.model.RankUser;
import com.gutitubow.connect.rank.RankService;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.awt.Color;
import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 指定した Discord チャンネルにスコアボード（総合ランキング）を送信・自動更新し、
 * ON/OFF 切り替えと状態永続化を管理するマネージャ
 */
public class DiscordScoreboardManager {

    private final Plugin plugin;
    private final Supplier<PluginConfig> configSupplier;
    private final RankService rankService;
    private final Supplier<JDA> jdaSupplier;

    private final File stateFile;
    private volatile boolean enabled;
    private volatile String channelId;
    private volatile String messageId;

    public DiscordScoreboardManager(
            Plugin plugin,
            Supplier<PluginConfig> configSupplier,
            RankService rankService,
            Supplier<JDA> jdaSupplier
    ) {
        this.plugin = plugin;
        this.configSupplier = configSupplier;
        this.rankService = rankService;
        this.jdaSupplier = jdaSupplier;
        this.stateFile = new File(plugin.getDataFolder(), "discord-scoreboard.yml");
        loadState();
    }

    public synchronized void loadState() {
        PluginConfig cfg = configSupplier.get();
        this.enabled = cfg.isDiscordScoreboardDefaultEnabled();
        this.channelId = cfg.getDiscordScoreboardChannelId();
        this.messageId = "";

        if (stateFile.exists()) {
            YamlConfiguration yaml = YamlConfiguration.loadConfiguration(stateFile);
            if (yaml.contains("enabled")) {
                this.enabled = yaml.getBoolean("enabled");
            }
            String savedChannel = yaml.getString("channel-id", "").trim();
            if (!savedChannel.isBlank()) {
                this.channelId = savedChannel;
            }
            this.messageId = yaml.getString("message-id", "").trim();
        }
    }

    public synchronized void saveState() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("enabled", enabled);
        yaml.set("channel-id", channelId != null ? channelId : "");
        yaml.set("message-id", messageId != null ? messageId : "");
        try {
            if (!plugin.getDataFolder().exists()) {
                plugin.getDataFolder().mkdirs();
            }
            yaml.save(stateFile);
        } catch (IOException e) {
            plugin.getLogger().warning("discord-scoreboard.yml の保存に失敗しました: " + e.getMessage());
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public String getChannelId() {
        return channelId;
    }

    public String getMessageId() {
        return messageId;
    }

    /**
     * スコアボード送信・自動更新の ON/OFF を切り替える（非同期スレッド推奨）
     */
    public synchronized boolean setEnabled(boolean nextEnabled) {
        this.enabled = nextEnabled;
        saveState();

        if (nextEnabled) {
            refreshNow(true);
        } else {
            updatePausedFooterIfMessageExists();
        }
        return this.enabled;
    }

    public synchronized boolean toggle() {
        return setEnabled(!this.enabled);
    }

    /**
     * スコアボードの送信先チャンネルを変更する
     */
    public synchronized void setChannelId(String newChannelId) {
        if (newChannelId == null || newChannelId.isBlank()) {
            return;
        }
        if (!newChannelId.equals(this.channelId)) {
            this.channelId = newChannelId.trim();
            this.messageId = ""; // 新しいチャンネルに新規投稿する
            saveState();
        }
        if (this.enabled) {
            refreshNow(true);
        }
    }

    /**
     * スコアボードを最新状態へ更新する（非同期スレッドから呼び出し）
     *
     * @param forceRefreshDb true の場合、DB から最新ランキングを再取得してから更新する
     * @return 更新に成功したら true
     */
    public synchronized boolean refreshNow(boolean forceRefreshDb) {
        if (!enabled) {
            return false;
        }
        JDA jda = jdaSupplier.get();
        if (jda == null || jda.getStatus() != JDA.Status.CONNECTED) {
            return false;
        }
        if (channelId == null || channelId.isBlank()) {
            return false;
        }

        TextChannel channel = jda.getTextChannelById(channelId);
        if (channel == null) {
            plugin.getLogger().warning("Discordスコアボードの送信先チャンネルが見つかりません: " + channelId);
            return false;
        }

        if (forceRefreshDb) {
            rankService.refreshCache(Collections.emptyList());
        }

        MessageEmbed embed = buildScoreboardEmbed(false);

        // 既存メッセージがあれば編集、削除済み/未投稿なら新規送信
        if (messageId != null && !messageId.isBlank()) {
            try {
                channel.editMessageEmbedsById(messageId, embed)
                        .setAllowedMentions(Collections.emptyList())
                        .complete();
                return true;
            } catch (Exception e) {
                plugin.getLogger().info("既存のスコアボードメッセージを編集できなかったため新規送信します: " + e.getMessage());
                this.messageId = "";
            }
        }

        try {
            var sent = channel.sendMessageEmbeds(embed)
                    .setAllowedMentions(Collections.emptyList())
                    .complete();
            this.messageId = sent.getId();
            saveState();
            return true;
        } catch (Exception e) {
            plugin.getLogger().warning("Discordスコアボードの送信に失敗しました: " + e.getMessage());
            return false;
        }
    }

    private void updatePausedFooterIfMessageExists() {
        JDA jda = jdaSupplier.get();
        if (jda == null || jda.getStatus() != JDA.Status.CONNECTED) {
            return;
        }
        if (channelId == null || channelId.isBlank() || messageId == null || messageId.isBlank()) {
            return;
        }
        TextChannel channel = jda.getTextChannelById(channelId);
        if (channel == null) {
            return;
        }
        try {
            MessageEmbed pausedEmbed = buildScoreboardEmbed(true);
            channel.editMessageEmbedsById(messageId, pausedEmbed)
                    .setAllowedMentions(Collections.emptyList())
                    .complete();
        } catch (Exception ignored) {
        }
    }

    /**
     * Discord スコアボード用 Embed を生成する（/top コマンド等からも再利用可能）
     */
    public MessageEmbed buildScoreboardEmbed(boolean paused) {
        PluginConfig cfg = configSupplier.get();
        List<RankUser> leaderboard = rankService.getCachedLeaderboard();
        int ranksCount = rankService.getCachedRanksCount();
        int maxEntries = cfg.getDiscordScoreboardMaxEntries();

        EmbedBuilder eb = new EmbedBuilder();
        eb.setTitle(cfg.getDiscordScoreboardTitle());
        eb.setColor(paused ? new Color(0x95A5A6) : new Color(0xF1C40F));
        eb.setTimestamp(Instant.now());

        if (leaderboard.isEmpty()) {
            eb.setDescription("まだランキングに登録されているプレイヤーがいません。\n試合をプレイするとここに表示されます。");
        } else {
            StringBuilder sb = new StringBuilder();
            int limit = Math.min(leaderboard.size(), maxEntries);
            for (int i = 0; i < limit; i++) {
                RankUser u = leaderboard.get(i);
                int pos = i + 1;
                String medal = switch (pos) {
                    case 1 -> "🥇";
                    case 2 -> "🥈";
                    case 3 -> "🥉";
                    default -> String.format("`#%2d`", pos);
                };

                Optional<RankTier> rank = rankService.getCachedRank(u.rankId());
                String rankLabel;
                if (ranksCount > 0 && u.rankId() >= ranksCount - 1) {
                    rankLabel = "⚡" + (rank.map(RankTier::rankName).orElse("四皇"));
                } else {
                    rankLabel = rank.map(RankTier::rankName).orElse("未設定");
                }

                String mcid = (u.gameUsername() != null && !u.gameUsername().isBlank())
                        ? " (`" + u.gameUsername() + "`)"
                        : "";

                sb.append(String.format("%s <@%d>%s — **%d P** `[%s]`\n",
                        medal, u.discordId(), mcid, u.points(), rankLabel));
            }

            if (leaderboard.size() > limit) {
                sb.append(String.format("\n*…ほか %d 名*", leaderboard.size() - limit));
            }
            sb.append(String.format("\n\n最終更新: <t:%d:R> | 登録人数: %d 名",
                    Instant.now().getEpochSecond(), leaderboard.size()));
            eb.setDescription(sb.toString());
        }

        if (paused) {
            eb.setFooter("⏸ スコアボード自動更新は現在 OFF です（/scoreboard on で再開）");
        } else {
            eb.setFooter("GutitubowConnect • 自動更新 ON（未プレイのプレイヤーは表示されません）");
        }
        return eb.build();
    }
}
