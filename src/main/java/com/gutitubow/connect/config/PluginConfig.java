package com.gutitubow.connect.config;

import org.bukkit.configuration.file.FileConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

public class PluginConfig {

    // Rank feature toggle
    private volatile boolean rankEnabled;

    // Database
    private final boolean databaseEnabled;
    private final String databaseUrl;
    private final String dbHost;
    private final int dbPort;
    private final String dbName;
    private final String dbUsername;
    private final String dbPassword;
    private final String dbSslMode;
    private final int dbPoolSize;

    // Discord
    private final boolean discordEnabled;
    private final String discordBotToken;
    private final String discordGuildId;
    private final String discordResultChannelId;
    private final String discordAdminRoleId;
    private final boolean discordSyncRoles;
    private final boolean discordSendMatchSummary;

    // Discord Scoreboard
    private final boolean discordScoreboardDefaultEnabled;
    private final String discordScoreboardChannelId;
    private final String discordScoreboardTitle;
    private final int discordScoreboardMaxEntries;
    private final int discordScoreboardRefreshIntervalSeconds;

    // Reader
    private volatile boolean readerDebug;
    private final boolean listenConsoleLog;
    private final boolean listenPlayerChat;
    private final Pattern gameStartPattern;
    private final Pattern gameEndPattern;
    private final long finalizeDelayTicks;
    private final List<Pattern> resultLinePatterns;
    private final List<Pattern> killLinePatterns;
    private final List<Pattern> hitLinePatterns;

    // Scoreboard source (Gutitubow plugin's MC scoreboard reader)
    private final boolean scoreboardSourceEnabled;
    private final String hitsObjective;
    private final String killsObjective;
    private final String rankObjective;
    private final boolean preferChatOverScoreboard;

    // Combat fallback
    private final boolean combatFallbackEnabled;
    private final boolean trackArrowHits;
    private final boolean trackKillsAndDeaths;

    public PluginConfig(FileConfiguration cfg, Logger logger) {
        this.rankEnabled = cfg.getBoolean("rank.enabled", true);

        this.databaseEnabled = cfg.getBoolean("database.enabled", true);
        this.databaseUrl = cfg.getString("database.url", "").trim();
        this.dbHost = cfg.getString("database.host", "localhost").trim();
        this.dbPort = cfg.getInt("database.port", 5432);
        this.dbName = cfg.getString("database.database", "ranker").trim();
        this.dbUsername = cfg.getString("database.username", "postgres").trim();
        this.dbPassword = cfg.getString("database.password", "").trim();
        this.dbSslMode = cfg.getString("database.ssl-mode", "require").trim();
        this.dbPoolSize = Math.max(1, cfg.getInt("database.pool-size", 5));

        this.discordEnabled = cfg.getBoolean("discord.enabled", true);
        this.discordBotToken = cfg.getString("discord.bot-token", "").trim();
        this.discordGuildId = cfg.getString("discord.guild-id", "").trim();
        this.discordResultChannelId = cfg.getString("discord.result-channel-id", "").trim();
        this.discordAdminRoleId = cfg.getString("discord.admin-role-id", "").trim();
        this.discordSyncRoles = cfg.getBoolean("discord.sync-roles", true);
        this.discordSendMatchSummary = cfg.getBoolean("discord.send-match-summary", true);

        this.discordScoreboardDefaultEnabled = cfg.getBoolean("discord.scoreboard.enabled", true);
        this.discordScoreboardChannelId = cfg.getString("discord.scoreboard.channel-id", "").trim();
        this.discordScoreboardTitle = cfg.getString("discord.scoreboard.title", "🏆 Gutitubow 総合スコアボード");
        this.discordScoreboardMaxEntries = Math.max(1, Math.min(50, cfg.getInt("discord.scoreboard.max-entries", 20)));
        this.discordScoreboardRefreshIntervalSeconds = Math.max(10, cfg.getInt("discord.scoreboard.refresh-interval-seconds", 60));

        this.readerDebug = cfg.getBoolean("reader.debug", false);
        this.listenConsoleLog = cfg.getBoolean("reader.listen-console-log", true);
        this.listenPlayerChat = cfg.getBoolean("reader.listen-player-chat", false);
        this.gameStartPattern = compileSingle(cfg.getString("reader.game-start-pattern", ""), "reader.game-start-pattern", logger);
        this.gameEndPattern = compileSingle(cfg.getString("reader.game-end-pattern", ""), "reader.game-end-pattern", logger);
        this.finalizeDelayTicks = Math.max(1L, cfg.getLong("reader.finalize-delay-ticks", 40L));
        this.resultLinePatterns = compileList(cfg.getStringList("reader.result-line-patterns"), "reader.result-line-patterns", logger);
        this.killLinePatterns = compileList(cfg.getStringList("reader.kill-line-patterns"), "reader.kill-line-patterns", logger);
        this.hitLinePatterns = compileList(cfg.getStringList("reader.hit-line-patterns"), "reader.hit-line-patterns", logger);

        this.scoreboardSourceEnabled = cfg.getBoolean("reader.scoreboard-source.enabled", true);
        this.hitsObjective = cfg.getString("reader.scoreboard-source.hits-objective", "hits").trim();
        this.killsObjective = cfg.getString("reader.scoreboard-source.kills-objective", "kills").trim();
        this.rankObjective = cfg.getString("reader.scoreboard-source.rank-objective", "rank").trim();
        this.preferChatOverScoreboard = cfg.getBoolean("reader.scoreboard-source.prefer-chat-over-scoreboard", true);

        this.combatFallbackEnabled = cfg.getBoolean("reader.combat-fallback.enabled", true);
        this.trackArrowHits = cfg.getBoolean("reader.combat-fallback.track-arrow-hits", true);
        this.trackKillsAndDeaths = cfg.getBoolean("reader.combat-fallback.track-kills-and-deaths", true);
    }

    private static Pattern compileSingle(String regex, String key, Logger logger) {
        if (regex == null || regex.isBlank()) {
            return null;
        }
        try {
            return Pattern.compile(regex);
        } catch (PatternSyntaxException e) {
            logger.warning("正規表現の構文エラー (" + key + "): " + e.getMessage());
            return null;
        }
    }

    private static List<Pattern> compileList(List<String> regexList, String key, Logger logger) {
        List<Pattern> compiled = new ArrayList<>();
        for (String regex : regexList) {
            Pattern p = compileSingle(regex, key, logger);
            if (p != null) {
                compiled.add(p);
            }
        }
        return compiled;
    }

    public boolean isRankEnabled() { return rankEnabled; }
    public void setRankEnabled(boolean rankEnabled) { this.rankEnabled = rankEnabled; }

    public boolean isDatabaseEnabled() { return databaseEnabled; }
    public String getDatabaseUrl() { return databaseUrl; }
    public String getDbHost() { return dbHost; }
    public int getDbPort() { return dbPort; }
    public String getDbName() { return dbName; }
    public String getDbUsername() { return dbUsername; }
    public String getDbPassword() { return dbPassword; }
    public String getDbSslMode() { return dbSslMode; }
    public int getDbPoolSize() { return dbPoolSize; }

    public boolean isDiscordEnabled() { return discordEnabled; }
    public String getDiscordBotToken() { return discordBotToken; }
    public String getDiscordGuildId() { return discordGuildId; }
    public String getDiscordResultChannelId() { return discordResultChannelId; }
    public String getDiscordAdminRoleId() { return discordAdminRoleId; }
    public boolean isDiscordSyncRoles() { return discordSyncRoles; }
    public boolean isDiscordSendMatchSummary() { return discordSendMatchSummary; }

    public boolean isDiscordScoreboardDefaultEnabled() { return discordScoreboardDefaultEnabled; }
    public String getDiscordScoreboardChannelId() { return discordScoreboardChannelId; }
    public String getDiscordScoreboardTitle() { return discordScoreboardTitle; }
    public int getDiscordScoreboardMaxEntries() { return discordScoreboardMaxEntries; }
    public int getDiscordScoreboardRefreshIntervalSeconds() { return discordScoreboardRefreshIntervalSeconds; }

    public boolean isReaderDebug() { return readerDebug; }
    public void setReaderDebug(boolean readerDebug) { this.readerDebug = readerDebug; }
    public boolean isListenConsoleLog() { return listenConsoleLog; }
    public boolean isListenPlayerChat() { return listenPlayerChat; }
    public Pattern getGameStartPattern() { return gameStartPattern; }
    public Pattern getGameEndPattern() { return gameEndPattern; }
    public long getFinalizeDelayTicks() { return finalizeDelayTicks; }
    public List<Pattern> getResultLinePatterns() { return resultLinePatterns; }
    public List<Pattern> getKillLinePatterns() { return killLinePatterns; }
    public List<Pattern> getHitLinePatterns() { return hitLinePatterns; }

    public boolean isScoreboardSourceEnabled() { return scoreboardSourceEnabled; }
    public String getHitsObjective() { return hitsObjective; }
    public String getKillsObjective() { return killsObjective; }
    public String getRankObjective() { return rankObjective; }
    public boolean isPreferChatOverScoreboard() { return preferChatOverScoreboard; }

    public boolean isCombatFallbackEnabled() { return combatFallbackEnabled; }
    public boolean isTrackArrowHits() { return trackArrowHits; }
    public boolean isTrackKillsAndDeaths() { return trackKillsAndDeaths; }
}
