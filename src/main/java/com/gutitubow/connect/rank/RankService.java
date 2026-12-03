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
            List<MatchPlayerResult> unregisteredPlayers
    ) {
    }

    private final Plugin plugin;
    private final DatabaseManager db;
    private final Logger logger;
    private final File cacheFile;

    private final Map<String, RankUser> cachedUsersByMcid = new ConcurrentHashMap<>();

    public RankService(Plugin plugin, DatabaseManager db, Logger logger) {
        this.plugin = plugin;
        this.db = db;
        this.logger = logger;
        this.cacheFile = new File(plugin.getDataFolder(), "points-cache.yml");
        loadCacheFromDisk();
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
     */
    public BatchProcessOutcome processMatchResults(List<MatchPlayerResult> matchResults) throws SQLException {
        List<PointUpdateResult> updates = new ArrayList<>();
        List<MatchPlayerResult> unregistered = new ArrayList<>();

        if (!db.isConnected()) {
            throw new SQLException("データベース未接続のため試合結果を保存できません。");
        }

        Optional<String> preMatchTopMcid = getCurrentTopPlayerMcid();

        for (MatchPlayerResult mr : matchResults) {
            // クエリ1で登録有無と更新前残高を確認（未登録ユーザーは作成しない）
            Optional<RankUser> optOld = db.findUserByMcid(mr.mcid());
            if (optOld.isEmpty()) {
                unregistered.add(mr);
                logger.info("DB未登録プレイヤーをスキップしました: " + mr.mcid() + "（Discord側でMCID登録が必要です）");
                continue;
            }

            RankUser oldUser = optOld.get();
            boolean wasFirst = preMatchTopMcid.isPresent()
                    && oldUser.gameUsername() != null
                    && oldUser.gameUsername().equalsIgnoreCase(preMatchTopMcid.get())
                    && mr.placement() > 1;

            // ranks テーブルは権限外のため wasKing は false とし、ポイント増減のみ反映
            boolean wasKing = false;

            int delta = RankCalculator.calculate(
                    mr.hits(),
                    mr.kills(),
                    mr.killedFirst(),
                    mr.isLast(),
                    wasKing,
                    wasFirst
            );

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

        return new BatchProcessOutcome(updates, unregistered);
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
