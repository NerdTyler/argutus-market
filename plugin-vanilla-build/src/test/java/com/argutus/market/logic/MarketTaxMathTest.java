package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** §M24 purchase-tax math: rate resolution and cent-exact fees. */
class MarketTaxMathTest {

    @Test
    void flatDefaultForEveryGovernmentButAnarchist() {
        for (String gov : new String[]{"fascist", "monarchy", "junta", "theocracy", "feudal",
                "warband", "technocracy", "republic", "collective", "oligarchy", "something-new"}) {
            assertEquals(2.0, MarketTaxMath.percentFor(gov, 2.0, Map.of()), gov);
        }
        assertEquals(0, MarketTaxMath.percentFor("anarchist", 2.0, Map.of()));
        assertEquals(0, MarketTaxMath.percentFor("ANARCHIST", 2.0, Map.of()));
    }

    @Test
    void wildernessAndBlankCollectNothing() {
        assertEquals(0, MarketTaxMath.percentFor(null, 2.0, Map.of()));
        assertEquals(0, MarketTaxMath.percentFor("", 2.0, Map.of()));
        assertEquals(0, MarketTaxMath.percentFor("  ", 2.0, Map.of()));
    }

    @Test
    void perGovernmentOverrideWinsEvenForAnarchist() {
        Map<String, Double> rates = Map.of("fascist", 5.0, "anarchist", 1.0, "republic", 0.0);
        assertEquals(5.0, MarketTaxMath.percentFor("fascist", 2.0, rates));
        assertEquals(1.0, MarketTaxMath.percentFor("anarchist", 2.0, rates));
        assertEquals(0, MarketTaxMath.percentFor("republic", 2.0, rates));
        assertEquals(2.0, MarketTaxMath.percentFor("monarchy", 2.0, rates));
        // Override keys match case-insensitively.
        assertEquals(5.0, MarketTaxMath.percentFor("Fascist", 2.0, Map.of("FASCIST", 5.0)));
    }

    @Test
    void negativeConfigurationNeverPaysTheBuyer() {
        assertEquals(0, MarketTaxMath.percentFor("republic", -3.0, Map.of()));
        assertEquals(0, MarketTaxMath.percentFor("republic", 2.0, Map.of("republic", -1.0)));
        assertEquals(0, MarketTaxMath.fee(100, -2.0));
    }

    @Test
    void feeRoundsToCentsAndConservesExactly() {
        assertEquals(2.0, MarketTaxMath.fee(100, 2.0), 1e-9);
        assertEquals(0.67, MarketTaxMath.fee(33.33, 2.0), 1e-9);   // 0.6666 -> 0.67
        assertEquals(0.01, MarketTaxMath.fee(0.25, 2.0), 1e-9);    // 0.005 -> 0.01 half up
        assertEquals(0, MarketTaxMath.fee(0.24, 2.0), 1e-9);       // sub-cent fee vanishes
        assertEquals(0, MarketTaxMath.fee(0, 2.0), 1e-9);
        assertEquals(0, MarketTaxMath.fee(100, 0), 1e-9);
        // Buyer pays total + fee, faction receives fee: exact.
        double total = 123.45, fee = MarketTaxMath.fee(total, 2.0);
        assertEquals(total + fee, total + 2.47, 1e-9);
    }
}
