package com.gutitubow.connect.model;

/**
 * lovespaces/ranker の ranks テーブルに対応
 */
public record RankTier(
        int id,
        String rankName,
        long roleId,
        int requiredPoints
) {
}
