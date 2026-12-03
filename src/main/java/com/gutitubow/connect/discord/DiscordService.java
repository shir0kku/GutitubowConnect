package com.gutitubow.connect.discord;

import com.gutitubow.connect.config.PluginConfig;
import com.gutitubow.connect.model.MatchPlayerResult;
import com.gutitubow.connect.model.PointUpdateResult;
import com.gutitubow.connect.model.RankTier;
import com.gutitubow.connect.model.RankUser;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.UserSnowflake;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.exceptions.HierarchyException;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.api.requests.GatewayIntent;

import java.awt.Color;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.logging.Logger;

/**
 * JDA経由で指定チャンネルへの試合結果送信・ランクロール同期・スラッシュコマンド登録を行うサービス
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
            // 特権インテント不要でチャンネル送信・ロール付与・スラッシュコマンドが可能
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
     * DB未接続時に試合結果のみをDiscord指定チャンネルへ送信する
     */
    public void sendRawMatchResultsWithoutDb(List<MatchPlayerResult> results) {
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
        eb.setFooter("GutitubowConnect • DB未接続のため試合結果のみ送信");

        channel.sendMessageEmbeds(eb.build())
                .setAllowedMentions(Collections.emptyList())
                .queue(
                        ok -> {},
                        err -> logger.warning("試合結果送信に失敗: " + err.getMessage())
                );
    }

    /**
     * 試合結果一覧をDiscord指定チャンネルに送信し、ランク変動者のロールを更新する（非同期スレッドから呼び出し）
     */
    public void sendMatchResults(List<PointUpdateResult> updates, List<MatchPlayerResult> unregistered) {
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

        Guild guild = null;
        if (cfg.getDiscordGuildId() != null && !cfg.getDiscordGuildId().isBlank()) {
            guild = currentJda.getGuildById(cfg.getDiscordGuildId());
        }
        if (guild == null) {
            guild = channel.getGuild();
        }

        // 試合全体のサマリーEmbed（設定ONかつ2名以上の場合）
        if (cfg.isDiscordSendMatchSummary() && (updates.size() + unregistered.size()) > 1) {
            MessageEmbed summary = buildSummaryEmbed(updates, unregistered);
            channel.sendMessageEmbeds(summary)
                    .setAllowedMentions(Collections.emptyList())
                    .queue(
                            ok -> {},
                            err -> logger.warning("試合サマリー送信に失敗: " + err.getMessage())
                    );
        }

        // 各プレイヤーの結果送信＆ロール更新（lovespaces/ranker の /result と同等の表示）
        for (PointUpdateResult update : updates) {
            String roleNote = null;
            if (cfg.isDiscordSyncRoles() && update.rankChanged() && guild != null) {
                roleNote = syncDiscordRoles(guild, update);
            }

            MessageEmbed embed = buildPlayerResultEmbed(update, roleNote);
            channel.sendMessageEmbeds(embed)
                    .setAllowedMentions(Collections.emptyList())
                    .queue(
                            ok -> {},
                            err -> logger.warning("プレイヤー結果送信に失敗 (" + update.matchResult().mcid() + "): " + err.getMessage())
                    );
        }
    }

    private String syncDiscordRoles(Guild guild, PointUpdateResult update) {
        long discordId = update.newUser().discordId();
        UserSnowflake memberRef = UserSnowflake.fromId(discordId);

        RankTier oldRank = update.oldRank();
        RankTier newRank = update.newRank();

        Role oldRole = (oldRank != null && update.oldUser().rankId() != -1)
                ? guild.getRoleById(oldRank.roleId())
                : null;
        Role newRole = (newRank != null) ? guild.getRoleById(newRank.roleId()) : null;

        if (newRole == null) {
            logger.warning("ランク用ロールが見つかりません (rankId=" + update.newUser().rankId() + ")");
            return "⚠ ランク用ロールが見つかりませんでした";
        }

        try {
            if (oldRole != null && !oldRole.equals(newRole)) {
                guild.removeRoleFromMember(memberRef, oldRole).complete();
            }
            guild.addRoleToMember(memberRef, newRole).complete();
            return null;
        } catch (HierarchyException e) {
            logger.warning("ロール付与失敗（Botロールの階層不足）: " + e.getMessage());
            return "⚠ Botのロールが対象ランクロールより下にあるため付与できませんでした";
        } catch (InsufficientPermissionException e) {
            logger.warning("ロール付与失敗（権限不足: MANAGE_ROLES が必要）: " + e.getMessage());
            return "⚠ Botにロール管理権限がありません";
        } catch (Exception e) {
            logger.warning("ロール付与中にエラーが発生しました: " + e.getMessage());
            return "⚠ ロール更新中に通信エラーが発生しました";
        }
    }

    private MessageEmbed buildSummaryEmbed(List<PointUpdateResult> updates, List<MatchPlayerResult> unregistered) {
        EmbedBuilder eb = new EmbedBuilder();
        eb.setTitle("🏹 Gutitubow 試合結果まとめ");
        eb.setColor(new Color(0xF5A623));
        eb.setTimestamp(Instant.now());

        StringBuilder sb = new StringBuilder();
        for (PointUpdateResult u : updates) {
            MatchPlayerResult m = u.matchResult();
            int diff = u.newUser().points() - u.oldUser().points();
            String diffStr = diff > 0 ? "+" + diff : String.valueOf(diff);
            sb.append(String.format("**%d位** <@%d> (`%s`) — キル:%d / ヒット:%d | `%d → %dP (%s)`\n",
                    m.placement(), u.newUser().discordId(), m.mcid(), m.kills(), m.hits(),
                    u.oldUser().points(), u.newUser().points(), diffStr));
        }
        if (!unregistered.isEmpty()) {
            sb.append("\n*DB未連携プレイヤー:* ");
            for (int i = 0; i < unregistered.size(); i++) {
                MatchPlayerResult m = unregistered.get(i);
                if (i > 0) sb.append(", ");
                sb.append(String.format("%d位 `%s`", m.placement(), m.mcid()));
            }
        }
        eb.setDescription(sb.toString());
        eb.setFooter("GutitubowConnect • ranker DB連携");
        return eb.build();
    }

    private MessageEmbed buildPlayerResultEmbed(PointUpdateResult u, String roleErrorNote) {
        RankUser oldUser = u.oldUser();
        RankUser newUser = u.newUser();
        MatchPlayerResult mr = u.matchResult();

        Color color;
        if (u.rankChanged() && !u.isDemote()) {
            color = new Color(0x57F287); // 昇格: 緑
        } else if (u.isDemote()) {
            color = new Color(0xED4245); // 降格: 赤
        } else {
            color = new Color(0x5865F2); // 通常: Blurple
        }

        EmbedBuilder eb = new EmbedBuilder();
        eb.setColor(color);
        eb.setTimestamp(Instant.now());

        String rankName = u.newRank() != null ? u.newRank().rankName() : "未設定";
        String mcid = newUser.gameUsername() != null ? newUser.gameUsername() : mr.mcid();

        eb.setDescription(String.format(
                "### <@%d>\npoints: `%d`  |  rank: `%s`  |  minecraft: `%s`",
                newUser.discordId(), newUser.points(), rankName, mcid
        ));

        if (!newUser.isBedrock() && mcid != null && !mcid.isBlank()) {
            eb.setThumbnail("https://mc-heads.net/avatar/" + mcid + "/100");
        }

        eb.addField(
                "⚔️ 試合結果",
                String.format("```順位: %d位, ヒット数: %d, キル数: %d```", mr.placement(), mr.hits(), mr.kills()),
                false
        );

        eb.addField("🪙 ポイントの増減", formatPointsDiff(u), false);
        eb.addField("📍 ランク変動", formatRoleChange(u, roleErrorNote), false);

        eb.setFooter("GutitubowConnect • 自動記録");
        return eb.build();
    }

    private String formatPointsDiff(PointUpdateResult u) {
        int oldPoints = u.oldUser().points();
        int newPoints = u.newUser().points();
        MatchPlayerResult mr = u.matchResult();

        int actualDiff = newPoints - oldPoints;
        StringBuilder sign = new StringBuilder();
        if (actualDiff == 0 && u.calculatedDelta() == 0) {
            sign.append("± 0");
        } else {
            int baseHitsKills = mr.kills() * 5 + mr.hits();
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
            sign.append("+ HITS, KILLS: ").append(baseHitsKills);
        }

        return String.format("```diff\n%d -> %d\n%s\n```", oldPoints, newPoints, sign);
    }

    private String formatRoleChange(PointUpdateResult u, String roleErrorNote) {
        StringBuilder sb = new StringBuilder();
        if (u.rankChanged()) {
            if (u.isNewRank() && u.newRank() != null) {
                sb.append("📍 **ランク付与**\n- <@&").append(u.newRank().roleId()).append("> 付与");
            } else if (u.oldRank() != null && u.newRank() != null) {
                String emoji = u.isDemote() ? "📉" : "📈";
                String label = u.isDemote() ? "降格" : "昇格";
                sb.append(emoji).append(" **ランク").append(label).append("**\n")
                        .append("- <@&").append(u.oldRank().roleId()).append("> 解除\n")
                        .append("- <@&").append(u.newRank().roleId()).append("> 付与");
            }
        } else {
            sb.append("__**ランク変化なし**__");
        }

        if (roleErrorNote != null) {
            sb.append("\n").append(roleErrorNote);
        }
        return sb.toString();
    }
}
