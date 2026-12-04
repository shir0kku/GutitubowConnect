package com.gutitubow.connect.discord;

import com.gutitubow.connect.config.PluginConfig;
import com.gutitubow.connect.model.MatchPlayerResult;
import com.gutitubow.connect.model.PointUpdateResult;
import com.gutitubow.connect.model.RankUser;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.requests.GatewayIntent;

import java.awt.Color;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.logging.Logger;

/**
 * JDA経由で指定チャンネルへの試合結果送信・スラッシュコマンド登録を行うサービス
 * （ランク／ロールの反映は Discord Bot（ranker）側で行うため、プラグイン側はポイント残高ベースで表示）
 */
public class DiscordService {

    private final Logger logger;
    private volatile JDA jda;
    private volatile PluginConfig config;

    public DiscordService(Logger logger) {
        this.logger = logger;
    }

    public void connect(PluginConfig config, DiscordSlashCommandListener slashCommandListener) {
        shutdown();
        this.config = config;

        if (!config.isDiscordEnabled()) {
            logger.info("Discord連携は config.yml で無効化されています。");
            return;
        }
        if (config.getDiscordBotToken().isBlank()) {
            logger.warning("discord.bot-token が未設定のため、Discord連携を開始できません。");
            return;
        }

        try {
            JDABuilder builder = JDABuilder.createLight(config.getDiscordBotToken(), GatewayIntent.GUILD_MESSAGES);
            if (slashCommandListener != null) {
                builder.addEventListeners(slashCommandListener);
            }
            JDA built = builder.build();
            built.awaitReady();
            this.jda = built;
            logger.info("Discord Bot にログインしました: " + built.getSelfUser().getAsTag());

            registerSlashCommands(built, config);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warning("Discord Bot 接続待機が中断されました: " + e.getMessage());
        } catch (Exception e) {
            logger.severe("Discord Bot の起動に失敗しました: " + e.getMessage());
        }
    }

    private void registerSlashCommands(JDA built, PluginConfig cfg) {
        var commands = DiscordSlashCommandListener.buildCommands();
        String guildId = cfg.getDiscordGuildId();
        if (guildId != null && !guildId.isBlank()) {
            Guild guild = built.getGuildById(guildId);
            if (guild != null) {
                guild.updateCommands().addCommands(commands).queue(
                        list -> logger.info("Discord スラッシュコマンドをギルドに登録しました (" + list.size() + " 件)"),
                        err -> logger.warning("Discord スラッシュコマンド登録に失敗: " + err.getMessage())
                );
                return;
            }
            logger.warning("指定された guild-id (" + guildId + ") が見つからないため、グローバルコマンドとして登録します。");
        }
        built.updateCommands().addCommands(commands).queue(
                list -> logger.info("Discord グローバルスラッシュコマンドを登録しました (" + list.size() + " 件)"),
                err -> logger.warning("Discord グローバルコマンド登録に失敗: " + err.getMessage())
        );
    }

    public JDA getJda() {
        return jda;
    }

    public boolean isConnected() {
        return jda != null && jda.getStatus() == JDA.Status.CONNECTED;
    }

    public void shutdown() {
        JDA current = this.jda;
        this.jda = null;
        if (current != null) {
            try {
                current.shutdownNow();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * DB未接続時やランク機能OFF時に試合結果のみをDiscord指定チャンネルへ送信する
     */
    public void sendRawMatchResultsWithoutDb(List<MatchPlayerResult> results) {
        sendRawMatchResultsWithoutDb(results, "GutitubowConnect • DB未接続のため試合結果のみ送信");
    }

    public void sendRawMatchResultsWithoutDb(List<MatchPlayerResult> results, String footerText) {
        PluginConfig cfg = this.config;
        JDA currentJda = this.jda;
        if (cfg == null || !cfg.isDiscordEnabled() || currentJda == null || results.isEmpty()) {
            return;
        }

        String channelId = cfg.getDiscordResultChannelId();
        if (channelId == null || channelId.isBlank()) {
            logger.warning("discord.result-channel-id が未設定のため試合結果を送信できません。");
            return;
        }

        TextChannel channel = currentJda.getTextChannelById(channelId);
        if (channel == null) {
            logger.warning("指定されたDiscordチャンネルが見つかりません: " + channelId);
            return;
        }

        EmbedBuilder eb = new EmbedBuilder();
        eb.setTitle("🏹 Gutitubow 試合結果");
        eb.setColor(new Color(0xF5A623));
        eb.setTimestamp(Instant.now());

        StringBuilder sb = new StringBuilder();
        for (MatchPlayerResult m : results) {
            sb.append(String.format("**%d位** `%s` — キル: `%d` / ヒット: `%d`",
                    m.placement(), m.mcid(), m.kills(), m.hits()));
            if (m.killedFirst()) {
                sb.append(" 🎯TOPキル");
            }
            if (m.isLast()) {
                sb.append(" (最下位)");
            }
            sb.append("\n");
        }
        eb.setDescription(sb.toString());
        eb.setFooter(footerText);

        channel.sendMessageEmbeds(eb.build())
                .setAllowedMentions(Collections.emptyList())
                .queue(
                        ok -> {},
                        err -> logger.warning("試合結果送信に失敗: " + err.getMessage())
                );
    }

    /**
     * DB保存済みの試合結果とポイント増減をDiscord指定チャンネルへ送信する
     */
    public void sendMatchResults(List<PointUpdateResult> updates, List<MatchPlayerResult> unregistered, boolean rankModeEnabled) {
        PluginConfig cfg = this.config;
        JDA currentJda = this.jda;
        if (cfg == null || !cfg.isDiscordEnabled() || currentJda == null) {
            return;
        }

        String channelId = cfg.getDiscordResultChannelId();
        if (channelId == null || channelId.isBlank()) {
            logger.warning("discord.result-channel-id が未設定のため試合結果を送信できません。");
            return;
        }

        TextChannel channel = currentJda.getTextChannelById(channelId);
        if (channel == null) {
            logger.warning("指定されたDiscordチャンネルが見つかりません: " + channelId);
            return;
        }

        if (cfg.isDiscordSendMatchSummary() && (updates.size() + unregistered.size()) > 0) {
            MessageEmbed summary = buildSummaryEmbed(updates, unregistered, rankModeEnabled);
            channel.sendMessageEmbeds(summary)
                    .setAllowedMentions(Collections.emptyList())
                    .queue(
                            ok -> {},
                            err -> logger.warning("試合サマリー送信に失敗: " + err.getMessage())
                    );
        }

        for (PointUpdateResult update : updates) {
            MessageEmbed embed = buildPlayerResultEmbed(update, rankModeEnabled);
            channel.sendMessageEmbeds(embed)
                    .setAllowedMentions(Collections.emptyList())
                    .queue(
                            ok -> {},
                            err -> logger.warning("プレイヤー結果送信に失敗 (" + update.matchResult().mcid() + "): " + err.getMessage())
                    );
        }
    }

    private MessageEmbed buildSummaryEmbed(List<PointUpdateResult> updates, List<MatchPlayerResult> unregistered, boolean rankModeEnabled) {
        EmbedBuilder eb = new EmbedBuilder();
        eb.setTitle("🏹 Gutitubow 試合結果まとめ");
        eb.setColor(new Color(0xF5A623));
        eb.setTimestamp(Instant.now());

        StringBuilder sb = new StringBuilder();
        for (PointUpdateResult u : updates) {
            MatchPlayerResult m = u.matchResult();
            int diff = u.newUser().points() - u.oldUser().points();
            String diffStr = diff > 0 ? "+" + diff : String.valueOf(diff);
            sb.append(String.format("**%d位** `%s` — キル:%d / ヒット:%d | `%d → %dP (%s)`\n",
                    m.placement(), m.mcid(), m.kills(), m.hits(),
                    u.oldUser().points(), u.newUser().points(), diffStr));
        }
        if (!unregistered.isEmpty()) {
            sb.append("\n*DB未登録（ポイント一時保留中 — Discordで `/set mcid:<MCID>` を実行すると自動反映されます）:*\n");
            for (MatchPlayerResult m : unregistered) {
                sb.append(String.format("- %d位 `%s` (キル:%d / ヒット:%d)\n", m.placement(), m.mcid(), m.kills(), m.hits()));
            }
        }
        eb.setDescription(sb.toString());
        eb.setFooter(rankModeEnabled
                ? "GutitubowConnect • ランク機能ON（ランク／ロールは ranker Bot 側の同期時に反映）"
                : "GutitubowConnect • ランク機能OFF（キル・ヒット分のみポイント加算）");
        return eb.build();
    }

    private MessageEmbed buildPlayerResultEmbed(PointUpdateResult u, boolean rankModeEnabled) {
        RankUser newUser = u.newUser();
        MatchPlayerResult mr = u.matchResult();
        int diff = newUser.points() - u.oldUser().points();

        Color color = diff > 0 ? new Color(0x57F287) : (diff < 0 ? new Color(0xED4245) : new Color(0x5865F2));

        EmbedBuilder eb = new EmbedBuilder();
        eb.setColor(color);
        eb.setTimestamp(Instant.now());

        String mcid = newUser.gameUsername() != null ? newUser.gameUsername() : mr.mcid();
        eb.setDescription(String.format(
                "### `%s`\n現在ポイント: `%d P`",
                mcid, newUser.points()
        ));

        if (!newUser.isBedrock() && mcid != null && !mcid.isBlank()) {
            eb.setThumbnail("https://mc-heads.net/avatar/" + mcid + "/100");
        }

        eb.addField(
                "⚔️ 試合結果",
                String.format("```順位: %d位, ヒット数: %d, キル数: %d```", mr.placement(), mr.hits(), mr.kills()),
                false
        );

        eb.addField("🪙 ポイントの増減", formatPointsDiff(u, rankModeEnabled), false);
        eb.setFooter(rankModeEnabled
                ? "GutitubowConnect • ポイント即時反映済み（ランク同期は Bot 側で実行）"
                : "GutitubowConnect • ランク機能OFF（キル・ヒット分のみ加算）");
        return eb.build();
    }

    private String formatPointsDiff(PointUpdateResult u, boolean rankModeEnabled) {
        int oldPoints = u.oldUser().points();
        int newPoints = u.newUser().points();
        MatchPlayerResult mr = u.matchResult();

        int actualDiff = newPoints - oldPoints;
        StringBuilder sign = new StringBuilder();
        if (actualDiff == 0 && u.calculatedDelta() == 0) {
            sign.append("± 0");
        } else {
            int killPoints = mr.kills() * 5;
            int hitPoints = mr.hits();
            if (rankModeEnabled) {
                if (mr.killedFirst()) {
                    sign.append("+ 15 (KILLED TOP PLAYER IN LEADERBOARD)\n");
                }
                if (mr.isLast()) {
                    sign.append("- 5 (BOTTOM PENALTY)\n");
                }
                if (u.wasKing()) {
                    sign.append("- 15 (TOP 4 PLAYER RANKING LOSS PENALTY)\n");
                }
                if (u.wasFirst()) {
                    sign.append("- 3 (RANKING LOSS PENALTY)\n");
                }
            }
            sign.append("+ KILLS (").append(mr.kills()).append("): ").append(killPoints).append("\n");
            sign.append("+ HITS (").append(mr.hits()).append("): ").append(hitPoints);
        }

        return String.format("```diff\n%d -> %d\n%s\n```", oldPoints, newPoints, sign);
    }
}
