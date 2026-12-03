package com.gutitubow.connect.model;

/**
 * 試合結果をDBへ反映した後の更新詳細（Discord送信・ロール変更に使用）
 */
public record PointUpdateResult(
        RankUser oldUser,
        RankUser newUser,
        RankTier oldRank,
        RankTier newRank,
        MatchPlayerResult matchResult,
        boolean wasFirst,
        boolean wasKing,
        int calculatedDelta,
        boolean rankChanged,
        boolean isNewRank,
        boolean isDemote,
        int totalRanksCount
) {
}
