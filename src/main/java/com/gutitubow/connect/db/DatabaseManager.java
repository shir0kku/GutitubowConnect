package com.gutitubow.connect.db;

import com.gutitubow.connect.config.PluginConfig;
import com.gutitubow.connect.model.RankTier;
import com.gutitubow.connect.model.RankUser;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * lovespaces/ranker と同一の PostgreSQL スキーマ（ranks / users）を扱うDBマネージャ
 */
public class DatabaseManager {

    private final Logger logger;
    private HikariDataSource dataSource;

    public DatabaseManager(Logger logger) {
        this.logger = logger;
    }

    public void connect(PluginConfig config) throws SQLException {
        close();

        HikariConfig hc = new HikariConfig();
        hc.setDriverClassName("org.postgresql.Driver");
        hc.setMaximumPoolSize(config.getDbPoolSize());
        hc.setMinimumIdle(1);
        hc.setConnectionTimeout(10_000L);
        hc.setPoolName("GutitubowConnect-DB");

        String rawUrl = config.getDatabaseUrl();
        if (rawUrl != null && !rawUrl.isBlank()) {
            configureFromUrl(hc, rawUrl, config.getDbUsername(), config.getDbPassword());
        } else {
            String sslParam = config.getDbSslMode().isBlank() ? "" : "?sslmode=" + config.getDbSslMode();
            String jdbcUrl = "jdbc:postgresql://" + config.getDbHost() + ":" + config.getDbPort()
                    + "/" + config.getDbName() + sslParam;
            hc.setJdbcUrl(jdbcUrl);
            hc.setUsername(config.getDbUsername());
            hc.setPassword(config.getDbPassword());
        }

        this.dataSource = new HikariDataSource(hc);

        // 接続確認とテーブル存在保証（既存rankerテーブルがある場合はそのまま利用）
        ensureTablesExist();
        logger.info("PostgreSQL データベースに接続しました。");
    }

    private void configureFromUrl(HikariConfig hc, String rawUrl, String fallbackUser, String fallbackPass) {
        if (rawUrl.startsWith("jdbc:")) {
            hc.setJdbcUrl(rawUrl);
            if (fallbackUser != null && !fallbackUser.isBlank()) {
                hc.setUsername(fallbackUser);
            }
            if (fallbackPass != null && !fallbackPass.isBlank()) {
                hc.setPassword(fallbackPass);
            }
            return;
        }

        // postgresql://user:pass@host:port/db?sslmode=require 形式を JDBC 形式に変換
        String normalized = rawUrl.replaceFirst("^postgresql\\+psycopg2://", "postgresql://");
        URI uri = URI.create(normalized);

        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : 5432;
        String path = uri.getPath();
        String query = uri.getRawQuery();

        StringBuilder jdbc = new StringBuilder("jdbc:postgresql://")
                .append(host).append(":").append(port).append(path);
        if (query != null && !query.isBlank()) {
            jdbc.append("?").append(query);
        }
        hc.setJdbcUrl(jdbc.toString());

        String userInfo = uri.getRawUserInfo();
        if (userInfo != null && !userInfo.isBlank()) {
            int colonIdx = userInfo.indexOf(':');
            if (colonIdx >= 0) {
                hc.setUsername(URLDecoder.decode(userInfo.substring(0, colonIdx), StandardCharsets.UTF_8));
                hc.setPassword(URLDecoder.decode(userInfo.substring(colonIdx + 1), StandardCharsets.UTF_8));
            } else {
                hc.setUsername(URLDecoder.decode(userInfo, StandardCharsets.UTF_8));
            }
        }
    }

    private void ensureTablesExist() throws SQLException {
        try (Connection conn = getConnection(); Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS ranks (
                        id INTEGER GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        rank_name TEXT NOT NULL,
                        role_id BIGINT UNIQUE NOT NULL,
                        required_points INTEGER NOT NULL
                    )
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS users (
                        id BIGINT PRIMARY KEY,
                        points INTEGER NOT NULL,
                        rank_id INTEGER NOT NULL REFERENCES ranks(id),
                        game_username TEXT UNIQUE,
                        is_bedrock BOOLEAN NOT NULL DEFAULT FALSE
                    )
                    """);
        }
    }

    public boolean isConnected() {
        return dataSource != null && !dataSource.isClosed();
    }

    public Connection getConnection() throws SQLException {
        if (dataSource == null || dataSource.isClosed()) {
            throw new SQLException("データベースに接続されていません。");
        }
        return dataSource.getConnection();
    }

    public void close() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
        dataSource = null;
    }

    public Optional<RankUser> findUserByMcid(String mcid) throws SQLException {
        String sql = "SELECT id, points, rank_id, game_username, is_bedrock FROM users WHERE LOWER(game_username) = LOWER(?)";
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, mcid);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapUser(rs));
                }
            }
        }
        return Optional.empty();
    }

    public Optional<RankUser> findUserByDiscordId(long discordId) throws SQLException {
        String sql = "SELECT id, points, rank_id, game_username, is_bedrock FROM users WHERE id = ?";
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, discordId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapUser(rs));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * lovespaces/ranker の utils/whois_top.py と同一条件:
     * WHERE points > 0 AND rank_id >= 1 ORDER BY points DESC
     */
    public List<RankUser> getLeaderboard(int limit) throws SQLException {
        String sql = limit > 0
                ? "SELECT id, points, rank_id, game_username, is_bedrock FROM users WHERE points > 0 AND rank_id >= 1 ORDER BY points DESC LIMIT ?"
                : "SELECT id, points, rank_id, game_username, is_bedrock FROM users WHERE points > 0 AND rank_id >= 1 ORDER BY points DESC";

        List<RankUser> list = new ArrayList<>();
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            if (limit > 0) {
                ps.setInt(1, limit);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapUser(rs));
                }
            }
        }
        return list;
    }

    public List<RankTier> getAllRanks() throws SQLException {
        String sql = "SELECT id, rank_name, role_id, required_points FROM ranks ORDER BY id ASC";
        List<RankTier> ranks = new ArrayList<>();
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ranks.add(mapRank(rs));
            }
        }
        return ranks;
    }

    public Optional<RankTier> getRank(int rankId) throws SQLException {
        String sql = "SELECT id, rank_name, role_id, required_points FROM ranks WHERE id = ?";
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, rankId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(mapRank(rs));
                }
            }
        }
        return Optional.empty();
    }

    public int getRanksCount() throws SQLException {
        String sql = "SELECT COUNT(*) FROM ranks";
        try (Connection conn = getConnection(); PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                return rs.getInt(1);
            }
        }
        return 0;
    }

    /**
     * lovespaces/ranker の utils/modify_points.py (AddPoints) + utils/is_fourth.py (IsFourth) を
     * トランザクション内で忠実に実行する。
     */
    public RankUser addPointsAndRecalculateRank(long discordId, int deltaPoints) throws SQLException {
        try (Connection conn = getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                RankUser current;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT id, points, rank_id, game_username, is_bedrock FROM users WHERE id = ? FOR UPDATE")) {
                    ps.setLong(1, discordId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            throw new SQLException("User not found: " + discordId);
                        }
                        current = mapUser(rs);
                    }
                }

                int newPoints = Math.max(0, current.points() + deltaPoints);

                int ranksCount = 0;
                try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM ranks");
                     ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        ranksCount = rs.getInt(1);
                    }
                }
                int kingRankId = ranksCount - 1;

                Integer matchedRankId = null;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT MAX(id) FROM ranks WHERE required_points <= ? AND id != -1")) {
                    ps.setInt(1, newPoints);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            int val = rs.getInt(1);
                            if (!rs.wasNull()) {
                                matchedRankId = val;
                            }
                        }
                    }
                }

                int newRankId = current.rankId();
                if (matchedRankId != null && matchedRankId != current.rankId()) {
                    if (matchedRankId == kingRankId) {
                        // IsFourth: 四皇（最上位ランク）は最大4人まで
                        int currentKings = 0;
                        try (PreparedStatement ps = conn.prepareStatement(
                                "SELECT COUNT(*) FROM users WHERE rank_id = ?")) {
                            ps.setInt(1, kingRankId);
                            try (ResultSet rs = ps.executeQuery()) {
                                if (rs.next()) {
                                    currentKings = rs.getInt(1);
                                }
                            }
                        }
                        if (currentKings < 4) {
                            newRankId = matchedRankId;
                        } else if (current.rankId() < kingRankId - 1 && kingRankId - 1 >= 0) {
                            // 四皇が満員かつ現在ランクが最高通常ランク未満なら最高通常ランクまで昇格
                            newRankId = kingRankId - 1;
                        }
                    } else {
                        newRankId = matchedRankId;
                    }
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE users SET points = ?, rank_id = ? WHERE id = ?")) {
                    ps.setInt(1, newPoints);
                    ps.setInt(2, newRankId);
                    ps.setLong(3, discordId);
                    ps.executeUpdate();
                }

                conn.commit();
                return new RankUser(current.discordId(), newPoints, newRankId, current.gameUsername(), current.isBedrock());
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(originalAutoCommit);
            }
        }
    }

    private static RankUser mapUser(ResultSet rs) throws SQLException {
        return new RankUser(
                rs.getLong("id"),
                rs.getInt("points"),
                rs.getInt("rank_id"),
                rs.getString("game_username"),
                rs.getBoolean("is_bedrock")
        );
    }

    private static RankTier mapRank(ResultSet rs) throws SQLException {
        return new RankTier(
                rs.getInt("id"),
                rs.getString("rank_name"),
                rs.getLong("role_id"),
                rs.getInt("required_points")
        );
    }
}
