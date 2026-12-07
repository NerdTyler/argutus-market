package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** §M20 (GAP-22): Divinity's Item Damage Scaling — pro-rata by remaining durability. */
class DurabilityMathTest {
    private static final double EPS = 1e-9;

    @Test
    void undamagedIsFullValue() {
        assertEquals(1.0, DurabilityMath.remainingFraction(0, 100), EPS);
        assertEquals(10.0, DurabilityMath.scaledUnit(10.0, 0, 100, true), EPS);
    }

    @Test
    void damageScalesProRata() {
        assertEquals(0.5, DurabilityMath.remainingFraction(50, 100), EPS);
        assertEquals(0.25, DurabilityMath.remainingFraction(75, 100), EPS);
        assertEquals(5.0, DurabilityMath.scaledUnit(10.0, 50, 100, true), EPS);
    }

    @Test
    void fullySpentIsWorthless() {
        assertEquals(0.0, DurabilityMath.remainingFraction(100, 100), EPS);
        assertEquals(0.0, DurabilityMath.remainingFraction(250, 100), EPS); // over-damage clamps, never negative
    }

    @Test
    void nonDamageableNeverScales() {
        assertEquals(1.0, DurabilityMath.remainingFraction(10, 0), EPS);
        assertEquals(1.0, DurabilityMath.remainingFraction(10, -5), EPS);
    }

    @Test
    void scalingOffPaysFlat() {
        assertEquals(10.0, DurabilityMath.scaledUnit(10.0, 99, 100, false), EPS);
    }
}
