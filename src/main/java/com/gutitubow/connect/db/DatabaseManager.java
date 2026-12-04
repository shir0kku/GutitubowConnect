package com.gutitubow.connect.db;

import com.gutitubow.connect.config.PluginConfig;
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
import java.util.Optional;
import java.util.OptionalInt;
import java.util.logging.Logger;

/**
 * Neon DB (PostgreSQL) 接続マネージャ
 * ガイドのルールに従い、以下の2クエリのみを実行する:
 * 1. SELECT game_username, points, is_bedrock FROM users WHERE lower(game_username) = lower(?);
 * 2. UPDATE users SET points = GREATEST(0, points + ?) WHERE lower(game_username) = lower(?) RETURNING points;
 */
public class DatabaseManager {

    private static final int MAX_ALLOWED_POOL_SIZE = 5;
    private static final int MAX_SINGLE_DELTA = 10_000;
    private static final int MAX_RETRIES = 2;

    private static final String SQL_SELECT_BALANCE = """
            SELECT game_username, points, is_bedrock
            FROM users
            WHERE lower(game_username) = lower(?)
            """;

    private static final String SQL_UPDATE_POINTS = """
            UPDATE users
            SET points = GREATEST(0, points + ?)
            WHERE lower(game_username) = lower(?)
            RETURNING points
            """;

    private final Logger logger;
    private HikariDataSource dataSource;

    public DatabaseManager(Logger logger) {
        this.logger = logger;
    }

    public void connect(PluginConfig config) throws SQLException {
        close();

        if (!config.isDatabaseEnabled()) {
            logger.info("データベース連携は config.yml (database.enabled: false) で無効化されています。");
            return;
        }

        String rawUrl = config.getDatabaseUrl();
        boolean hasUrl = rawUrl != null && !rawUrl.isBlank();
        boolean hasHost = (config.getDbHost() != null && !config.getDbHost().isBlank());

        if (!hasUrl && !hasHost) {
            throw new SQLException("database.enabled が true ですが接続情報（database.url または database.host）が未設定です。");
        }

        int poolSize = Math.min(MAX_ALLOWED_POOL_SIZE, Math.max(1, config.getDbPoolSize()));

        HikariConfig hc = new HikariConfig();
        hc.setDriverClassName("org.postgresql.Driver");
        hc.setMaximumPoolSize(poolSize);
        hc.setMinimumIdle(1);
        hc.setConnectionTimeout(10_000L);
        hc.setConnectionInitSql("SET statement_timeout = '10s'");
        hc.setPoolName("GutitubowConnect-DB");

        if (hasUrl) {
            configureFromUrl(hc, rawUrl, config.getDbUsername(), config.getDbPassword());
        } else {
            String sslMode = config.getDbSslMode().isBlank() ? "require" : config.getDbSslMode();
            String jdbcUrl = "jdbc:postgresql://" + config.getDbHost() + ":" + config.getDbPort()
                    + "/" + config.getDbName() + "?sslmode=" + sslMode + "&channel_binding=require";
            hc.setJdbcUrl(jdbcUrl);
            hc.setUsername(config.getDbUsername());
            hc.setPassword(config.getDbPassword());
        }

        this.dataSource = new HikariDataSource(hc);

        // 接続テスト（権限不要な SELECT 1 のみ）
        try (Connection conn = this.dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT 1")) {
            ps.executeQuery();
        }
        logger.info("PostgreSQL (Neon DB) に接続しました (poolSize=" + poolSize + ", statement_timeout=10s)。");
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

        // postgres:// または postgresql:// を JDBC 形式に変換
        String normalized = rawUrl
                .replaceFirst("^postgresql\\+psycopg2://", "postgresql://")
                .replaceFirst("^postgres://", "postgresql://");
        URI uri = URI.create(normalized);

        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : 5432;
        String path = uri.getPath();
        String query = uri.getRawQuery();

        StringBuilder jdbc = new StringBuilder("jdbc:postgresql://")
                .append(host).append(":").append(port).append(path);
        if (query != null && !query.isBlank()) {
            jdbc.append("?").append(query);
        } else {
            jdbc.append("?sslmode=require&channel_binding=require");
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

    public boolean isConnected() {
        return dataSource != null && !dataSource.isClosed();
    }

    public void close() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
        dataSource = null;
    }

    /**
     * 許可クエリ1: 残高の取得
     * SELECT game_username, points, is_bedrock FROM users WHERE lower(game_username) = lower(?);
     */
    public Optional<RankUser> findUserByMcid(String mcid) throws SQLException {
        Optional<RankUser> direct = queryUserByMcidExact(mcid);
        if (direct.isPresent()) {
            return direct;
        }
        // Geyser/Floodgate の統合版プレイヤー（先頭ドット ".Player"）で登録時にドット無しだった場合も照合
        if (mcid != null && mcid.startsWith(".") && mcid.length() > 1) {
            return queryUserByMcidExact(mcid.substring(1));
        }
        return Optional.empty();
    }

    private Optional<RankUser> queryUserByMcidExact(String mcid) throws SQLException {
        return executeWithRetry(() -> {
            try (Connection conn = getConnection();
                 PreparedStatement ps = conn.prepareStatement(SQL_SELECT_BALANCE)) {
                ps.setString(1, mcid);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return Optional.of(new RankUser(
                                0L,
                                rs.getInt("points"),
                                0,
                                rs.getString("game_username"),
                                rs.getBoolean("is_bedrock")
                        ));
                    }
                    return Optional.empty();
                }
            }
        });
    }

    /**
     * 許可クエリ2: ポイントの増減
     * UPDATE users SET points = GREATEST(0, points + ?) WHERE lower(game_username) = lower(?) RETURNING points;
     */
    public OptionalInt addPoints(String gameUsername, int delta) throws SQLException {
        int clampedDelta = Math.max(-MAX_SINGLE_DELTA, Math.min(MAX_SINGLE_DELTA, delta));
        if (clampedDelta != delta) {
            logger.warning("増減量が許容範囲(±" + MAX_SINGLE_DELTA + ")を超えたため制限しました: " + delta + " -> " + clampedDelta);
        }

        return executeWithRetry(() -> {
            try (Connection conn = getConnection();
                 PreparedStatement ps = conn.prepareStatement(SQL_UPDATE_POINTS)) {
                ps.setInt(1, clampedDelta);
                ps.setString(2, gameUsername);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return OptionalInt.of(rs.getInt("points"));
                    }
                    return OptionalInt.empty(); // 未登録ユーザー
                }
            }
        });
    }

    private Connection getConnection() throws SQLException {
        if (dataSource == null || dataSource.isClosed()) {
            throw new SQLException("データベースに接続されていません。");
        }
        return dataSource.getConnection();
    }

    @FunctionalInterface
    private interface SqlSupplier<T> {
        T get() throws SQLException;
    }

    private <T> T executeWithRetry(SqlSupplier<T> action) throws SQLException {
        SQLException lastEx = null;
        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            try {
                return action.get();
            } catch (SQLException e) {
                lastEx = e;
                // permission denied 等の権限エラーはリトライしても無意味なので即座に投げる
                String state = e.getSQLState();
                if (state != null && state.startsWith("42")) {
                    throw e;
                }
                if (attempt < MAX_RETRIES) {
                    logger.warning("DBクエリに失敗しました（リトライ " + attempt + "/" + (MAX_RETRIES - 1) + "）: " + e.getMessage());
                    try {
                        Thread.sleep(500L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
        }
        throw lastEx;
    }
}
