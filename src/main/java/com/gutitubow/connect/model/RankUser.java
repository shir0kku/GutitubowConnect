package com.gutitubow.connect.model;

/**
 * lovespaces/ranker の users テーブルに対応
 */
public record RankUser(
        long discordId,
        int points,
        int rankId,
        String gameUsername,
        boolean isBedrock
) {
}
