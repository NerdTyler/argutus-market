package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** §M20 (GAP-18): the pure arithmetic behind the %de_*% math and valued placeholders. */
class PlaceholderMathTest {
    private static final double EPS = 1e-9;

    @Test
    void balanceMathAppliesDivinityOperators() {
        assertEquals(1100.0, PlaceholderMath.balanceMath(1000, "+_100"), EPS);
        assertEquals(900.0, PlaceholderMath.balanceMath(1000, "-_100"), EPS);
        assertEquals(2000.0, PlaceholderMath.balanceMath(1000, "*_2"), EPS);
        assertEquals(2000.0, PlaceholderMath.balanceMath(1000, "x_2"), EPS);
        assertEquals(250.0, PlaceholderMath.balanceMath(1000, "/_4"), EPS);
        assertEquals(1002.5, PlaceholderMath.balanceMath(1000, "+_2.5"), EPS);
    }

    @Test
    void balanceMathRefusesNonsense() {
        assertNull(PlaceholderMath.balanceMath(1000, "/_0"));   // divide by zero
        assertNull(PlaceholderMath.balanceMath(1000, "%_2"));   // unknown operator
        assertNull(PlaceholderMath.balanceMath(1000, "+_abc")); // unparseable value
        assertNull(PlaceholderMath.balanceMath(1000, "+"));     // no separator
        assertNull(PlaceholderMath.balanceMath(1000, null));
    }

    @Test
    void valuedTailSplitsAtTheLastUnderscore() {
        assertArrayEquals(new String[]{"DIAMOND_SWORD", "5"}, PlaceholderMath.valuedTail("DIAMOND_SWORD_5"));
        assertArrayEquals(new String[]{"POISON_SPLASH_POTION", "3"}, PlaceholderMath.valuedTail("POISON_SPLASH_POTION_3"));
        assertArrayEquals(new String[]{"STONE", "64"}, PlaceholderMath.valuedTail("STONE_64"));
    }

    @Test
    void valuedTailNeedsAPositiveIntegerEnd() {
        assertNull(PlaceholderMath.valuedTail("DIAMOND_SWORD"));   // no amount
        assertNull(PlaceholderMath.valuedTail("DIAMOND_SWORD_0")); // zero is not positive
        assertNull(PlaceholderMath.valuedTail("DIAMOND_SWORD_-1"));
        assertNull(PlaceholderMath.valuedTail("DIAMOND_SWORD_1.5"));
        assertNull(PlaceholderMath.valuedTail(null));
    }
}
