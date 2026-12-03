package com.gutitubow.connect.rank;

import com.gutitubow.connect.db.DatabaseManager;
import com.gutitubow.connect.model.MatchPlayerResult;
import com.gutitubow.connect.model.PointUpdateResult;
import com.gutitubow.connect.model.RankUser;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * 試合結果のポイント計算・Neon DB への増減反映・ポイント残高キャッシュ管理を担当
 * （Neon DB の権限制約に従い、users.points の取得・増減のみを行う）
 */
public class RankService {

    public record BatchProcessOutcome(
            List<PointUpdateResult> updates,
            List<MatchPlayerResult> unregisteredPlayers,
            Map<String, Integer> pendingTotalsByMcid
    ) {
    }

    public record FlushedPendingResult(
            String mcid,
            int addedPoints,
            int newTotalPoints
    ) {
    }

    private static final class PendingEntry {
        String mcid;
        int points;
        int matches;

        PendingEntry(String mcid, int points, int matches) {
            this.mcid = mcid;
            this.points = points;
            this.matches = matches;
        }
    }

    private final Plugin plugin;
    private final DatabaseManager db;
    private final Logger logger;
    private final File cacheFile;
    private final File pendingFile;

    private final Map<String, RankUser> cachedUsersByMcid = new ConcurrentHashMap<>();
    private final Map<String, PendingEntry> pendingPointsByMcid = new ConcurrentHashMap<>();

    public RankService(Plugin plugin, DatabaseManager db, Logger logger) {
        this.plugin = plugin;
        this.db = db;
        this.logger = logger;
        this.cacheFile = new File(plugin.getDataFolder(), "points-cache.yml");
        this.pendingFile = new File(plugin.getDataFolder(), "pending-points.yml");
        loadCacheFromDisk();
        loadPendingFromDisk();
    }

    public boolean isDatabaseConnected() {
        return db.isConnected();
    }

    private void loadCacheFromDisk() {
        if (!cacheFile.exists()) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(cacheFile);
        for (String key : yaml.getKeys(false)) {
            String mcid = yaml.getString(key + ".mcid", key);
            int points = yaml.getInt(key + ".points", 0);
            boolean bedrock = yaml.getBoolean(key + ".bedrock", false);
            if (mcid != null && !mcid.isBlank()) {
                cachedUsersByMcid.put(mcid.toLowerCase(Locale.ROOT), new RankUser(0L, points, 0, mcid, bedrock));
            }
        }
    }

    private synchronized void saveCacheToDisk() {
        YamlConfiguration yaml = new YamlConfiguration();
        for (Map.Entry<String, RankUser> e : cachedUsersByMcid.entrySet()) {
            RankUser u = e.getValue();
            String safeKey = e.getKey().replace(".", "_dot_");
            yaml.set(safeKey + ".mcid", u.gameUsername());
            yaml.set(safeKey + ".points", u.points());
            yaml.set(safeKey + ".bedrock", u.isBedrock());
        }
        try {
            if (!plugin.getDataFolder().exists()) {
                plugin.getDataFolder().mkdirs();
            }
            yaml.save(cacheFile);
        } catch (IOException e) {
            logger.warning("points-cache.yml の保存に失敗しました: " + e.getMessage());
        }
    }

    private void loadPendingFromDisk() {
        if (!pendingFile.exists()) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(pendingFile);
        for (String key : yaml.getKeys(false)) {
            String mcid = yaml.getString(key + ".mcid", key);
            int points = yaml.getInt(key + ".points", 0);
            int matches = yaml.getInt(key + ".matches", 1);
            if (mcid != null && !mcid.isBlank() && points != 0) {
                pendingPointsByMcid.put(mcid.toLowerCase(Locale.ROOT), new PendingEntry(mcid, points, matches));
            }
        }
    }

    private synchronized void savePendingToDisk() {
        YamlConfiguration yaml = new YamlConfiguration();
        for (Map.Entry<String, PendingEntry> e : pendingPointsByMcid.entrySet()) {
            PendingEntry p = e.getValue();
            String safeKey = e.getKey().replace(".", "_dot_");
            yaml.set(safeKey + ".mcid", p.mcid);
            yaml.set(safeKey + ".points", p.points);
            yaml.set(safeKey + ".matches", p.matches);
        }
        try {
            if (!plugin.getDataFolder().exists()) {
                plugin.getDataFolder().mkdirs();
            }
            yaml.save(pendingFile);
        } catch (IOException e) {
            logger.warning("pending-points.yml の保存に失敗しました: " + e.getMessage());
        }
    }

    public int getPendingPoints(String mcid) {
        if (mcid == null) {
            return 0;
        }
        PendingEntry e = pendingPointsByMcid.get(mcid.toLowerCase(Locale.ROOT));
        return e != null ? e.points : 0;
    }

    /**
     * 保留中の未登録プレイヤーが Discord の /set で登録済みになっていれば、
     * 保留ポイントを Neon DB へ自動合算する（許可クエリ2のみ使用）
     */
    public List<FlushedPendingResult> flushPendingPoints() {
        List<FlushedPendingResult> flushed = new ArrayList<>();
        if (!db.isConnected() || pendingPointsByMcid.isEmpty()) {
            return flushed;
        }
        boolean modified = false;
        for (Map.Entry<String, PendingEntry> entry : new ArrayList<>(pendingPointsByMcid.entrySet())) {
            String key = entry.getKey();
            PendingEntry p = entry.getValue();
            try {
                Optional<RankUser> opt = db.findUserByMcid(p.mcid);
                if (opt.isEmpty()) {
                    continue;
                }
                OptionalInt updated = db.addPoints(p.mcid, p.points);
                if (updated.isPresent()) {
                    int newTotal = updated.getAsInt();
                    pendingPointsByMcid.remove(key);
                    modified = true;

                    RankUser u = opt.get();
                    cachedUsersByMcid.put(u.gameUsername().toLowerCase(Locale.ROOT),
                            new RankUser(0L, newTotal, 0, u.gameUsername(), u.isBedrock()));

                    flushed.add(new FlushedPendingResult(u.gameUsername(), p.points, newTotal));
                    logger.info("保留ポイントを自動反映しました: " + u.gameUsername()
                            + " (+" + p.points + "P -> " + newTotal + "P)");
                }
            } catch (SQLException e) {
                logger.warning("保留ポイント反映中にDBエラー (" + p.mcid + "): " + e.getMessage());
                break;
            }
        }
        if (modified) {
            savePendingToDisk();
            saveCacheToDisk();
        }
        return flushed;
    }

    /**
     * 許可クエリ1（SELECT game_username, points, is_bedrock ...）のみを使って
     * オンラインプレイヤー＋既知プレイヤーのポイント残高を非同期更新する
     */
    public void refreshCache(List<String> onlineMcids) {
        if (!db.isConnected()) {
            return;
        }
        Set<String> targets = new LinkedHashSet<>();
        for (String mcid : onlineMcids) {
            if (mcid != null && !mcid.isBlank()) {
                targets.add(mcid);
            }
        }
        for (RankUser u : cachedUsersByMcid.values()) {
            if (u.gameUsername() != null && !u.gameUsername().isBlank()) {
                targets.add(u.gameUsername());
            }
        }

        boolean changed = false;
        for (String mcid : targets) {
            try {
                Optional<RankUser> opt = db.findUserByMcid(mcid);
                if (opt.isPresent()) {
                    RankUser u = opt.get();
                    cachedUsersByMcid.put(u.gameUsername().toLowerCase(Locale.ROOT), u);
                    changed = true;
                }
            } catch (SQLException e) {
                logger.warning("ポイント残高の取得に失敗 (" + mcid + "): " + e.getMessage());
                break;
            }
        }
        if (changed) {
            saveCacheToDisk();
        }
    }

    /**
     * 1試合分の全プレイヤー結果を計算し、許可クエリ2（UPDATE ... RETURNING points）でDBへ反映する
     *
     * @param rankModeEnabled true: ランク増減（TOPキル/最下位/1位防衛ペナルティ）を含める / false: キル・ヒット分のみ加算
     */
    public BatchProcessOutcome processMatchResults(List<MatchPlayerResult> matchResults, boolean rankModeEnabled) throws SQLException {
        List<PointUpdateResult> updates = new ArrayList<>();
        List<MatchPlayerResult> unregistered = new ArrayList<>();

        if (!db.isConnected()) {
            throw new SQLException("データベース未接続のため試合結果を保存できません。");
        }

        Optional<String> preMatchTopMcid = rankModeEnabled ? getCurrentTopPlayerMcid() : Optional.empty();
        Map<String, Integer> pendingTotals = new ConcurrentHashMap<>();
        boolean pendingModified = false;

        for (MatchPlayerResult mr : matchResults) {
            boolean applyKilledFirst = rankModeEnabled && mr.killedFirst();
            boolean applyIsLast = rankModeEnabled && mr.isLast();

            // クエリ1で登録有無と更新前残高を確認（未登録ユーザーはDBにINSERTせず一時保留）
            Optional<RankUser> optOld = db.findUserByMcid(mr.mcid());
            if (optOld.isEmpty()) {
                unregistered.add(mr);
                int pendingDelta = RankCalculator.calculate(
                        mr.hits(),
                        mr.kills(),
                        applyKilledFirst,
                        applyIsLast,
                        false,
                        false
                );
                String key = mr.mcid().toLowerCase(Locale.ROOT);
                PendingEntry updatedPending = pendingPointsByMcid.compute(key, (k, existing) -> {
                    if (existing == null) {
                        return new PendingEntry(mr.mcid(), Math.max(0, pendingDelta), 1);
                    }
                    existing.points = Math.max(0, existing.points + pendingDelta);
                    existing.matches += 1;
                    return existing;
                });
                pendingTotals.put(mr.mcid(), updatedPending.points);
                pendingModified = true;
                logger.info("DB未登録プレイヤーのポイントを一時保留しました: " + mr.mcid()
                        + " (今回: " + pendingDelta + "P / 保留合計: " + updatedPending.points + "P)");
                continue;
            }

            RankUser oldUser = optOld.get();
            boolean wasFirst = rankModeEnabled
                    && preMatchTopMcid.isPresent()
                    && oldUser.gameUsername() != null
                    && oldUser.gameUsername().equalsIgnoreCase(preMatchTopMcid.get())
                    && mr.placement() > 1;

            boolean wasKing = false;

            int delta = RankCalculator.calculate(
                    mr.hits(),
                    mr.kills(),
                    applyKilledFirst,
                    applyIsLast,
                    wasKing,
                    wasFirst
            );

            // 過去に保留されていたポイントがあれば同時に合算してクリア
            PendingEntry prevPending = pendingPointsByMcid.remove(mr.mcid().toLowerCase(Locale.ROOT));
            if (prevPending != null) {
                delta += prevPending.points;
                pendingModified = true;
            }

            // クエリ2: UPDATE users SET points = GREATEST(0, points + ?) WHERE lower(game_username) = lower(?) RETURNING points
            OptionalInt updatedPoints = db.addPoints(mr.mcid(), delta);
            if (updatedPoints.isEmpty()) {
                unregistered.add(mr);
                continue;
            }

            int newPoints = updatedPoints.getAsInt();
            RankUser newUser = new RankUser(0L, newPoints, 0, oldUser.gameUsername(), oldUser.isBedrock());

            updates.add(new PointUpdateResult(
                    oldUser,
                    newUser,
                    null,
                    null,
                    mr,
                    wasFirst,
                    wasKing,
                    delta,
                    false,
                    false,
                    false,
                    0
            ));

            if (newUser.gameUsername() != null) {
                cachedUsersByMcid.put(newUser.gameUsername().toLowerCase(Locale.ROOT), newUser);
            }
        }

        if (!updates.isEmpty()) {
            saveCacheToDisk();
        }
        if (pendingModified) {
            savePendingToDisk();
        }

        return new BatchProcessOutcome(updates, unregistered, pendingTotals);
    }

    public Optional<String> getCurrentTopPlayerMcid() {
        List<RankUser> lb = getCachedLeaderboard();
        if (lb.isEmpty()) {
            return Optional.empty();
        }
        String mcid = lb.get(0).gameUsername();
        return (mcid == null || mcid.isBlank()) ? Optional.empty() : Optional.of(mcid);
    }

    public Optional<RankUser> getCachedUser(String mcid) {
        if (mcid == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(cachedUsersByMcid.get(mcid.toLowerCase(Locale.ROOT)));
    }

    public void updateCachedUser(RankUser user) {
        if (user != null && user.gameUsername() != null && !user.gameUsername().isBlank()) {
            cachedUsersByMcid.put(user.gameUsername().toLowerCase(Locale.ROOT), user);
            saveCacheToDisk();
        }
    }

    public List<RankUser> getCachedLeaderboard() {
        return cachedUsersByMcid.values().stream()
                .filter(u -> u.points() > 0)
                .sorted(Comparator.comparingInt(RankUser::points).reversed()
                        .thenComparing(u -> u.gameUsername() != null ? u.gameUsername().toLowerCase(Locale.ROOT) : ""))
                .toList();
    }

    public int getLeaderboardPosition(String mcid) {
        if (mcid == null) {
            return -1;
        }
        List<RankUser> lb = getCachedLeaderboard();
        for (int i = 0; i < lb.size(); i++) {
            String name = lb.get(i).gameUsername();
            if (name != null && name.equalsIgnoreCase(mcid)) {
                return i + 1;
            }
        }
        return -1;
    }

    public int getCachedPlayerCount() {
        return cachedUsersByMcid.size();
    }
}
