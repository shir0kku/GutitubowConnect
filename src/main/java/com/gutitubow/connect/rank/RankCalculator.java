package com.gutitubow.connect.rank;

/**
 * lovespaces/ranker の utils/calculate_points.py を完全再現したポイント計算ロジック
 */
public final class RankCalculator {

    private RankCalculator() {
    }

    /**
     * 試合結果からポイント増減値を計算する。
     *
     * <ul>
     *   <li>kills * 5 + hits</li>
     *   <li>killedFirst (総合1位をキル): +15</li>
     *   <li>isLast (最下位): -5</li>
     *   <li>wasFirst (試合前総合1位かつ今試合2位以下): -3</li>
     *   <li>wasKing (試合前が四皇ランク): -15</li>
     * </ul>
     */
    public static int calculate(
            int hits,
            int kills,
            boolean killedFirst,
            boolean isLast,
            boolean wasKing,
            boolean wasFirst
    ) {
        int points = 0;
        points += kills * 5 + hits;
        if (killedFirst) {
            points += 15;
        }
        if (isLast) {
            points -= 5;
        }
        if (wasFirst) {
            points -= 3;
        }
        if (wasKing) {
            points -= 15;
        }
        return points;
    }
}
