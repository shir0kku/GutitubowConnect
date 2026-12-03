package com.gutitubow.connect.model;

/**
 * 1試合における1プレイヤーの結果データ
 */
public record MatchPlayerResult(
        String mcid,
        int placement,
        int hits,
        int kills,
        boolean killedFirst,
        boolean isLast
) {
}
