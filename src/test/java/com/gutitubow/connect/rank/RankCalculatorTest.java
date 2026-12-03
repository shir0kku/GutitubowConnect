package com.gutitubow.connect.rank;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RankCalculatorTest {

    @Test
    void normalMatchPoints() {
        // kills=3 (*5 = 15) + hits=10 = 25
        assertEquals(25, RankCalculator.calculate(10, 3, false, false, false, false));
    }

    @Test
    void killedTopPlayerBonus() {
        // kills=1 (5) + hits=4 + killedFirst(15) = 24
        assertEquals(24, RankCalculator.calculate(4, 1, true, false, false, false));
    }

    @Test
    void bottomPenalty() {
        // kills=0 + hits=2 - isLast(5) = -3
        assertEquals(-3, RankCalculator.calculate(2, 0, false, true, false, false));
    }

    @Test
    void wasFirstAndWasKingPenalties() {
        // kills=2 (10) + hits=5 - wasKing(15) - wasFirst(3) = -3
        assertEquals(-3, RankCalculator.calculate(5, 2, false, false, true, true));
    }

    @Test
    void allModifiersCombined() {
        // kills=4 (20) + hits=8 + killedFirst(15) - isLast(5) - wasKing(15) - wasFirst(3) = 20
        assertEquals(20, RankCalculator.calculate(8, 4, true, true, true, true));
    }
}
