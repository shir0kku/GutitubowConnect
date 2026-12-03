package com.gutitubow.connect.discord;

import com.gutitubow.connect.config.PluginConfig;
import com.gutitubow.connect.db.DatabaseManager;
import com.gutitubow.connect.model.RankTier;
import com.gutitubow.connect.model.RankUser;
import com.gutitubow.connect.rank.RankService;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.awt.Color;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Discord スラッシュコマンド (/scoreboard, /gbrank, /gbtop) のハンドラー
 */
public class DiscordSlashCommandListener extends ListenerAdapter {

    private final Supplier<PluginConfig> configSupplier;
    private final DatabaseManager db;
    private final RankService rankService;
    private final DiscordScoreboardManager scoreboardManager;
    private final Logger logger;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "GutitubowConnect-DiscordCmd");
        t.setDaemon(true);
        return t;
    });

    public DiscordSlashCommandListener(
            Supplier<PluginConfig> configSupplier,
            DatabaseManager db,
            RankService rankService,
            DiscordScoreboardManager scoreboardManager,
            Logger logger
    ) {
        this.configSupplier = configSupplier;
        this.db = db;
        this.rankService = rankService;
        this.scoreboardManager = scoreboardManager;
        this.logger = logger;
    }

    public static List<CommandData> buildCommands() {
        OptionData channelOpt = new OptionData(OptionType.CHANNEL, "channel", "スコアボードを送信するテキストチャンネル", true)
                .setChannelTypes(ChannelType.TEXT);

        CommandData scoreboardCmd = Commands.slash("scoreboard", "Discordチャンネル用スコアボードのON/OFF・設定を管理")
                .addSubcommands(
                        new SubcommandData("on", "スコアボードの送信・自動更新をONにします"),
                        new SubcommandData("off", "スコアボードの自動更新をOFFにします"),
                        new SubcommandData("toggle", "スコアボードのON/OFFを切り替えます"),
                        new SubcommandData("refresh", "今すぐ最新ランキングでスコアボードを更新します"),
                        new SubcommandData("channel", "スコアボードの送信先チャンネルを設定します").addOptions(channelOpt),
                        new SubcommandData("status", "スコアボードの現在の設定と状態を表示します")
                );

        CommandData rankCmd = Commands.slash("gbrank", "プレイヤーの現在のランク・ポイント・進捗を確認します")
                .addOption(OptionType.USER, "user", "確認したいDiscordユーザー（省略時は自分）", false)
                .addOption(OptionType.STRING, "mcid", "MCIDで検索する場合はこちらを入力", false);

        CommandData topCmd = Commands.slash("gbtop", "現在の総合ランキング（スコアボード）を表示します");

        return List.of(scoreboardCmd, rankCmd, topCmd);
    }

    public void shutdown() {
        executor.shutdownNow();
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        String name = event.getName();
        switch (name) {
            case "scoreboard" -> handleScoreboard(event);
            case "gbrank" -> handleRank(event);
            case "gbtop" -> handleTop(event);
            default -> {}
        }
    }

    private void handleScoreboard(SlashCommandInteractionEvent event) {
        if (!hasAdminPermission(event.getMember())) {
            event.reply("❗ このコマンドを実行する権限がありません（管理者ロールまたは「サーバー管理」権限が必要です）。")
                    .setEphemeral(true)
                    .queue();
            return;
        }

        String sub = event.getSubcommandName();
        if (sub == null) {
            event.reply("❗ サブコマンドを指定してください。").setEphemeral(true).queue();
            return;
        }

        event.deferReply(true).queue();
        executor.submit(() -> {
            try {
                switch (sub) {
                    case "on" -> {
                        if (scoreboardManager.getChannelId() == null || scoreboardManager.getChannelId().isBlank()) {
                            event.getHook().sendMessage("❗ 先に `/scoreboard channel` で送信先チャンネルを設定してください。").queue();
                            return;
                        }
                        scoreboardManager.setEnabled(true);
                        event.getHook().sendMessage("✅ スコアボードの自動更新を **ON** にし、<#" + scoreboardManager.getChannelId() + "> を更新しました。").queue();
                    }
                    case "off" -> {
                        scoreboardManager.setEnabled(false);
                        event.getHook().sendMessage("⏸ スコアボードの自動更新を **OFF** にしました。").queue();
                    }
                    case "toggle" -> {
                        if (!scoreboardManager.isEnabled()
                                && (scoreboardManager.getChannelId() == null || scoreboardManager.getChannelId().isBlank())) {
                            event.getHook().sendMessage("❗ 先に `/scoreboard channel` で送信先チャンネルを設定してください。").queue();
                            return;
                        }
                        boolean nowEnabled = scoreboardManager.toggle();
                        event.getHook().sendMessage(nowEnabled
                                ? "✅ スコアボードの自動更新を **ON** にしました（<#" + scoreboardManager.getChannelId() + ">）。"
                                : "⏸ スコアボードの自動更新を **OFF** にしました。").queue();
                    }
                    case "refresh" -> {
                        if (!scoreboardManager.isEnabled()) {
                            event.getHook().sendMessage("⚠ スコアボードは現在 **OFF** です。`/scoreboard on` で有効にしてください。").queue();
                            return;
                        }
                        if (scoreboardManager.getChannelId() == null || scoreboardManager.getChannelId().isBlank()) {
                            event.getHook().sendMessage("❗ 送信先チャンネルが未設定です。`/scoreboard channel` で設定してください。").queue();
                            return;
                        }
                        boolean ok = scoreboardManager.refreshNow(true);
                        event.getHook().sendMessage(ok
                                ? "🔄 <#" + scoreboardManager.getChannelId() + "> のスコアボードを最新データで更新しました。"
                                : "❗ スコアボードの更新に失敗しました。チャンネル権限やDB接続を確認してください。").queue();
                    }
                    case "channel" -> {
                        OptionMapping chOpt = event.getOption("channel");
                        if (chOpt == null) {
                            event.getHook().sendMessage("❗ チャンネルを指定してください。").queue();
                            return;
                        }
                        GuildChannel ch = chOpt.getAsChannel();
                        scoreboardManager.setChannelId(ch.getId());
                        String stateText = scoreboardManager.isEnabled() ? "（ON・送信済み）" : "（現在 OFF・`/scoreboard on` で送信開始）";
                        event.getHook().sendMessage("📌 スコアボード送信先を <#" + ch.getId() + "> に設定しました " + stateText).queue();
                    }
                    case "status" -> {
                        boolean on = scoreboardManager.isEnabled();
                        String chId = scoreboardManager.getChannelId();
                        String msgId = scoreboardManager.getMessageId();
                        String chStr = (chId != null && !chId.isBlank()) ? "<#" + chId + ">" : "未設定";
                        String msgLink = (chId != null && !chId.isBlank() && msgId != null && !msgId.isBlank() && event.getGuild() != null)
                                ? String.format("https://discord.com/channels/%s/%s/%s", event.getGuild().getId(), chId, msgId)
                                : "未送信";
                        EmbedBuilder eb = new EmbedBuilder()
                                .setTitle("📊 Discord スコアボード設定状況")
                                .setColor(on ? new Color(0x57F287) : new Color(0x95A5A6))
                                .addField("状態", on ? "✅ ON（自動更新中）" : "⏸ OFF（停止中）", true)
                                .addField("送信先チャンネル", chStr, true)
                                .addField("更新間隔", configSupplier.get().getDiscordScoreboardRefreshIntervalSeconds() + " 秒", true)
                                .addField("メッセージ", msgLink, false)
                                .setTimestamp(Instant.now());
                        event.getHook().sendMessageEmbeds(eb.build()).queue();
                    }
                    default -> event.getHook().sendMessage("❗ 不明なサブコマンドです。").queue();
                }
            } catch (Exception e) {
                logger.warning("Discord /scoreboard コマンド処理エラー: " + e.getMessage());
                event.getHook().sendMessage("❗ コマンド実行中にエラーが発生しました: " + e.getMessage()).queue();
            }
        });
    }

    private void handleTop(SlashCommandInteractionEvent event) {
        event.deferReply(true).queue();
        executor.submit(() -> {
            try {
                rankService.refreshCache(Collections.emptyList());
                MessageEmbed embed = scoreboardManager.buildScoreboardEmbed(false);
                event.getHook().sendMessageEmbeds(embed)
                        .setAllowedMentions(Collections.emptyList())
                        .queue();
            } catch (Exception e) {
                logger.warning("Discord /gbtop コマンド処理エラー: " + e.getMessage());
                event.getHook().sendMessage("❗ ランキングの取得に失敗しました: " + e.getMessage()).queue();
            }
        });
    }

    private void handleRank(SlashCommandInteractionEvent event) {
        event.deferReply(true).queue();
        executor.submit(() -> {
            try {
                OptionMapping mcidOpt = event.getOption("mcid");
                OptionMapping userOpt = event.getOption("user");

                Optional<RankUser> optUser;
                if (mcidOpt != null) {
                    optUser = db.findUserByMcid(mcidOpt.getAsString());
                } else {
                    User target = userOpt != null ? userOpt.getAsUser() : event.getUser();
                    optUser = db.findUserByDiscordId(target.getIdLong());
                }

                if (optUser.isEmpty()) {
                    event.getHook().sendMessage("❗ データベースにプレイヤー情報が見つかりませんでした。").queue();
                    return;
                }

                rankService.refreshCache(Collections.emptyList());
                RankUser u = optUser.get();
                int ranksCount = rankService.getCachedRanksCount();
                int pos = rankService.getLeaderboardPosition(u.discordId());
                Optional<RankTier> currentRank = rankService.getCachedRank(u.rankId());

                String rankName = (u.rankId() == -1)
                        ? "未プレイ"
                        : currentRank.map(RankTier::rankName).orElse("不明");

                String progress;
                if (u.rankId() == -1) {
                    progress = "```まだ試合をしていません！```";
                } else if (ranksCount > 0 && u.rankId() >= ranksCount - 1) {
                    progress = String.format("```%s\n%dP , ⚡四皇の一人です⚡```", rankName, u.points());
                } else if (ranksCount > 1 && u.rankId() == ranksCount - 2) {
                    progress = String.format("```%s\n%dP , ✨最高ランク✨```", rankName, u.points());
                } else {
                    Optional<RankTier> nextRank = rankService.getCachedRank(u.rankId() + 1);
                    if (nextRank.isPresent()) {
                        int remain = Math.max(0, nextRank.get().requiredPoints() - u.points());
                        progress = String.format("```%s -> %s\n%dP , 次ランクまで: %dP```",
                                rankName, nextRank.get().rankName(), u.points(), remain);
                    } else {
                        progress = String.format("```%s (%dP)```", rankName, u.points());
                    }
                }

                String mcidDisplay = (u.gameUsername() != null && !u.gameUsername().isBlank()) ? u.gameUsername() : "未設定";
                EmbedBuilder eb = new EmbedBuilder()
                        .setColor(new Color(0x5865F2))
                        .setDescription(String.format(
                                "### <@%d>\npoints: `%d`  |  rank: `%s`  |  順位: `%s`\nminecraft: `%s`",
                                u.discordId(), u.points(), rankName, pos > 0 ? pos + "位" : "圏外", mcidDisplay
                        ))
                        .addField("📊 ランク進捗", progress, false)
                        .setTimestamp(Instant.now());

                if (!u.isBedrock() && u.gameUsername() != null && !u.gameUsername().isBlank()) {
                    eb.setThumbnail("https://mc-heads.net/avatar/" + u.gameUsername() + "/100");
                }

                event.getHook().sendMessageEmbeds(eb.build())
                        .setAllowedMentions(Collections.emptyList())
                        .queue();
            } catch (SQLException e) {
                logger.warning("Discord /gbrank DBエラー: " + e.getMessage());
                event.getHook().sendMessage("❗ データベースエラーが発生しました: " + e.getMessage()).queue();
            }
        });
    }

    private boolean hasAdminPermission(Member member) {
        if (member == null) {
            return false;
        }
        if (member.hasPermission(Permission.ADMINISTRATOR) || member.hasPermission(Permission.MANAGE_SERVER)) {
            return true;
        }
        String adminRoleId = configSupplier.get().getDiscordAdminRoleId();
        if (adminRoleId != null && !adminRoleId.isBlank()) {
            return member.getRoles().stream().anyMatch(r -> r.getId().equals(adminRoleId));
        }
        return false;
    }
}
