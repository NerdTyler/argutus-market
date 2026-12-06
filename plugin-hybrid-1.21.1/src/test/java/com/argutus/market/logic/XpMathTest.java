package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The vanilla XP curve at its seams (16/17 and 31/32 change formula), and total↔(level, progress) round-trips. */
class XpMathTest {

    @Test
    void curveAnchors() {
        assertEquals(0, XpMath.totalForLevel(0));
        assertEquals(7, XpMath.totalForLevel(1));
        assertEquals(352, XpMath.totalForLevel(16));   // 16² + 6·16
        assertEquals(394, XpMath.totalForLevel(17));   // first level on the second formula
        assertEquals(1507, XpMath.totalForLevel(31));
        assertEquals(1628, XpMath.totalForLevel(32));  // first level on the third formula
    }

    @Test
    void roundTripsAcrossTheSeams() {
        for (int total : new int[]{0, 1, 7, 100, 351, 352, 353, 393, 394, 1000, 1507, 1628, 5000, 25000}) {
            XpMath.LevelProgress lp = XpMath.fromTotal(total);
            assertEquals(total, XpMath.totalPoints(lp.level(), lp.pointsIntoLevel()), "total " + total);
            assertTrue(lp.pointsIntoLevel() < lp.pointsToNext());
        }
    }

    @Test
    void deductionLandsWhereExpected() {
        // Level 10 with 20 points of progress holds 160 + 20 = 180; selling 50 leaves 130 = level 8 (112) + 18.
        assertEquals(180, XpMath.totalPoints(10, 20));
        XpMath.LevelProgress after = XpMath.fromTotal(180 - 50);
        assertEquals(8, after.level());
        assertEquals(18, after.pointsIntoLevel());
    }
}
