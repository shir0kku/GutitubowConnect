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
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Discord スラッシュコマンド (/scoreboard, /rankmode, /gbrank, /gbtop) のハンドラー
 */
public class DiscordSlashCommandListener extends ListenerAdapter {

    private final Supplier<PluginConfig> configSupplier;
    private final DatabaseManager db;
    private final RankService rankService;
    private final DiscordScoreboardManager scoreboardManager;
    private final Function<Boolean, Boolean> rankEnabledSetter;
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
            Function<Boolean, Boolean> rankEnabledSetter,
            Logger logger
    ) {
        this.configSupplier = configSupplier;
        this.db = db;
        this.rankService = rankService;
        this.scoreboardManager = scoreboardManager;
        this.rankEnabledSetter = rankEnabledSetter;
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

        CommandData rankModeCmd = Commands.slash("rankmode", "ランク増減ボーナス/ペナルティのON/OFFを切り替えます（キル・ヒットは常に加算）")
                .addSubcommands(
                        new SubcommandData("on", "ランク機能をONにします（ランク増減＋キル・ヒット加算）"),
                        new SubcommandData("off", "ランク機能をOFFにします（キル・ヒット分のみ加算）"),
                        new SubcommandData("toggle", "ランク機能のON/OFFを切り替えます"),
                        new SubcommandData("status", "現在のランク機能ON/OFF状態を確認します")
                );

        CommandData rankCmd = Commands.slash("gbrank", "MCIDからプレイヤーの現在のポイント残高を確認します")
                .addOption(OptionType.STRING, "mcid", "確認したいプレイヤーのMCID", true);

        CommandData topCmd = Commands.slash("gbtop", "現在の総合ランキング（スコアボード）を表示します");

        return List.of(scoreboardCmd, rankModeCmd, rankCmd, topCmd);
    }

    public void shutdown() {
        executor.shutdownNow();
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        String name = event.getName();
        switch (name) {
            case "scoreboard" -> handleScoreboard(event);
            case "rankmode" -> handleRankMode(event);
            case "gbrank" -> handleRank(event);
            case "gbtop" -> handleTop(event);
            default -> {}
        }
    }

    private void handleRankMode(SlashCommandInteractionEvent event) {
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
        boolean current = configSupplier.get().isRankEnabled();
        switch (sub) {
            case "on" -> {
                rankEnabledSetter.apply(true);
                event.reply("✅ ランク機能を **ON** にしました（ランク増減＋キル・ヒットが DB に加算されます）。").setEphemeral(true).queue();
            }
            case "off" -> {
                rankEnabledSetter.apply(false);
                event.reply("⏸ ランク機能を **OFF** にしました（キル・ヒット分のみ DB に加算されます）。").setEphemeral(true).queue();
            }
            case "toggle" -> {
                boolean next = rankEnabledSetter.apply(!current);
                event.reply(next
                        ? "✅ ランク機能を **ON** にしました（ランク増減＋キル・ヒット加算）。"
                        : "⏸ ランク機能を **OFF** にしました（キル・ヒット分のみ加算）。").setEphemeral(true).queue();
            }
            case "status" -> event.reply(current
                    ? "📊 現在のランク機能: **ON**（ランク増減＋キル・ヒット加算）"
                    : "📊 現在のランク機能: **OFF**（キル・ヒット分のみ加算）").setEphemeral(true).queue();
            default -> event.reply("❗ 不明なサブコマンドです。").setEphemeral(true).queue();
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
                if (mcidOpt == null || mcidOpt.getAsString().isBlank()) {
                    event.getHook().sendMessage("❗ MCIDを指定してください。").queue();
                    return;
                }
                if (!db.isConnected()) {
                    event.getHook().sendMessage("❗ 現在データベース未接続のため残高を取得できません。").queue();
                    return;
                }

                String queryMcid = mcidOpt.getAsString().trim();
                Optional<RankUser> optUser = db.findUserByMcid(queryMcid);
                if (optUser.isEmpty()) {
                    event.getHook().sendMessage("❗ 未登録ユーザーです（`" + queryMcid + "` は Discord 側で MCID 未登録です）。").queue();
                    return;
                }

                RankUser u = optUser.get();
                rankService.updateCachedUser(u);
                int pos = rankService.getLeaderboardPosition(u.gameUsername());

                String mcidDisplay = (u.gameUsername() != null && !u.gameUsername().isBlank()) ? u.gameUsername() : queryMcid;
                EmbedBuilder eb = new EmbedBuilder()
                        .setColor(new Color(0x5865F2))
                        .setTitle("📊 プレイヤーポイント残高")
                        .setDescription(String.format(
                                "### `%s`\nポイント残高: **`%d P`**\nサーバー内順位（キャッシュ）: `%s`",
                                mcidDisplay, u.points(), pos > 0 ? pos + "位" : "圏外"
                        ))
                        .setFooter("ランク／ロールの反映は Discord Bot（ranker）側の同期時に行われます")
                        .setTimestamp(Instant.now());

                if (!u.isBedrock()) {
                    eb.setThumbnail("https://mc-heads.net/avatar/" + mcidDisplay + "/100");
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
