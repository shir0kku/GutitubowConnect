package com.gutitubow.connect.rank;

import com.gutitubow.connect.db.DatabaseManager;
import com.gutitubow.connect.model.MatchPlayerResult;
import com.gutitubow.connect.model.PointUpdateResult;
import com.gutitubow.connect.model.RankTier;
import com.gutitubow.connect.model.RankUser;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * 試合結果のランク反映・DB保存・スコアボード用キャッシュ管理を担当
 */
public class RankService {

    public record BatchProcessOutcome(
            List<PointUpdateResult> updates,
            List<MatchPlayerResult> unregisteredPlayers
    ) {
    }

    private final DatabaseManager db;
    private final Logger logger;

    // スコアボード描画やトッププレイヤー判定用のスレッドセーフなキャッシュ
    private volatile List<RankUser> cachedLeaderboard = Collections.emptyList();
    private volatile Map<Integer, RankTier> cachedRanks = Collections.emptyMap();
    private volatile int cachedRanksCount = 0;
    private final Map<String, RankUser> cachedUsersByMcid = new ConcurrentHashMap<>();

    public RankService(DatabaseManager db, Logger logger) {
        this.db = db;
        this.logger = logger;
    }

    public boolean isDatabaseConnected() {
        return db.isConnected();
    }

    /**
     * DBから最新ランキング・ランク定義を読み込んでキャッシュを更新する（非同期スレッドから呼び出し）
     */
    public void refreshCache(List<String> onlineMcids) {
        if (!db.isConnected()) {
            return;
        }
        try {
            List<RankTier> allRanks = db.getAllRanks();
            Map<Integer, RankTier> rankMap = new HashMap<>();
            for (RankTier tier : allRanks) {
                rankMap.put(tier.id(), tier);
            }
            this.cachedRanks = Collections.unmodifiableMap(rankMap);
            this.cachedRanksCount = allRanks.size();

            List<RankUser> leaderboard = db.getLeaderboard(-1);
            this.cachedLeaderboard = Collections.unmodifiableList(leaderboard);

            for (RankUser user : leaderboard) {
                if (user.gameUsername() != null && !user.gameUsername().isBlank()) {
                    cachedUsersByMcid.put(user.gameUsername().toLowerCase(Locale.ROOT), user);
                }
            }

            // 未プレイ（rank_id = -1 / points = 0）のオンラインプレイヤーも取得しておく
            for (String mcid : onlineMcids) {
                String key = mcid.toLowerCase(Locale.ROOT);
                if (!cachedUsersByMcid.containsKey(key)) {
                    db.findUserByMcid(mcid).ifPresent(u -> cachedUsersByMcid.put(key, u));
                }
            }
        } catch (SQLException e) {
            logger.warning("ランキングキャッシュの更新に失敗しました: " + e.getMessage());
        }
    }

    /**
     * 1試合分の全プレイヤー結果を lovespaces/ranker 仕様で計算・DB保存する（非同期スレッドから呼び出し）
     */
    public BatchProcessOutcome processMatchResults(List<MatchPlayerResult> matchResults) throws SQLException {
        List<PointUpdateResult> updates = new ArrayList<>();
        List<MatchPlayerResult> unregistered = new ArrayList<>();

        if (!db.isConnected()) {
            throw new SQLException("データベース未接続のため試合結果を保存できません。");
        }

        // 試合前の総合1位とランク総数を取得（ranker の cogs/result.py と同一タイミング）
        List<RankUser> topList = db.getLeaderboard(1);
        Long preMatchTopDiscordId = topList.isEmpty() ? null : topList.get(0).discordId();
        int ranksCount = db.getRanksCount();

        Map<Integer, RankTier> rankMap = new HashMap<>();
        for (RankTier tier : db.getAllRanks()) {
            rankMap.put(tier.id(), tier);
        }

        for (MatchPlayerResult mr : matchResults) {
            Optional<RankUser> optUser = db.findUserByMcid(mr.mcid());
            if (optUser.isEmpty()) {
                unregistered.add(mr);
                logger.info("DB未登録プレイヤーをスキップしました: " + mr.mcid() + "（Discordで /set を実行してください）");
                continue;
            }

            RankUser oldUser = optUser.get();

            // was_first: 試合前に総合ランキング1位だったプレイヤーが今試合で2位以下だった場合
            boolean wasFirst = preMatchTopDiscordId != null
                    && oldUser.discordId() == preMatchTopDiscordId
                    && mr.placement() > 1;

            // was_king: 試合前のランクが四皇（ranksCount - 1 以上）だった場合
            boolean wasKing = ranksCount > 0 && oldUser.rankId() >= ranksCount - 1;

            int delta = RankCalculator.calculate(
                    mr.hits(),
                    mr.kills(),
                    mr.killedFirst(),
                    mr.isLast(),
                    wasKing,
                    wasFirst
            );

            RankUser newUser = db.addPointsAndRecalculateRank(oldUser.discordId(), delta);

            boolean rankChanged = oldUser.rankId() != newUser.rankId();
            boolean isNewRank = rankChanged && oldUser.rankId() == -1;
            boolean isDemote = rankChanged && !isNewRank && oldUser.rankId() > newUser.rankId();

            RankTier oldRank = rankMap.get(oldUser.rankId());
            RankTier newRank = rankMap.get(newUser.rankId());

            updates.add(new PointUpdateResult(
                    oldUser,
                    newUser,
                    oldRank,
                    newRank,
                    mr,
                    wasFirst,
                    wasKing,
                    delta,
                    rankChanged,
                    isNewRank,
                    isDemote,
                    ranksCount
            ));

            if (newUser.gameUsername() != null) {
                cachedUsersByMcid.put(newUser.gameUsername().toLowerCase(Locale.ROOT), newUser);
            }
        }

        // 処理完了後にキャッシュを最新化
        refreshCache(Collections.emptyList());

        return new BatchProcessOutcome(updates, unregistered);
    }

    /**
     * 現在の総合1位プレイヤーのMCIDを返す（killed_first 判定用）
     */
    public Optional<String> getCurrentTopPlayerMcid() {
        List<RankUser> lb = this.cachedLeaderboard;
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

    public int getLeaderboardPosition(long discordId) {
        List<RankUser> lb = this.cachedLeaderboard;
        for (int i = 0; i < lb.size(); i++) {
            if (lb.get(i).discordId() == discordId) {
                return i + 1;
            }
        }
        return -1;
    }

    public List<RankUser> getCachedLeaderboard() {
        return cachedLeaderboard;
    }

    public Map<Integer, RankTier> getCachedRanks() {
        return cachedRanks;
    }

    public int getCachedRanksCount() {
        return cachedRanksCount;
    }

    public Optional<RankTier> getCachedRank(int rankId) {
        return Optional.ofNullable(cachedRanks.get(rankId));
    }
}
