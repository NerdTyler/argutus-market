package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** §M26 uniform purchase-tax math: one rate per faction type, cent-exact fees. */
class MarketTaxMathTest {

    @Test
    void uniformRateByFactionType() {
        assertEquals(10.0, MarketTaxMath.uniformPercent("fascist"));
        for (String gov : new String[]{"monarchy", "junta", "theocracy", "feudal",
                "technocracy", "republic", "collective"}) {
            assertEquals(5.0, MarketTaxMath.uniformPercent(gov), gov);
        }
        assertEquals(1.0, MarketTaxMath.uniformPercent("oligarchy"));
        assertEquals(0, MarketTaxMath.uniformPercent("anarchist"));
        assertEquals(0, MarketTaxMath.uniformPercent("warband"));   // §M26: warband 0 (was flat 2%)
        assertEquals(0, MarketTaxMath.uniformPercent("something-new"));
        assertEquals(0, MarketTaxMath.uniformPercent("ANARCHIST"));
        assertEquals(5.0, MarketTaxMath.uniformPercent(" Republic "));
    }

    @Test
    void wildernessAndBlankCollectNothing() {
        assertEquals(0, MarketTaxMath.uniformPercent(null));
        assertEquals(0, MarketTaxMath.uniformPercent(""));
        assertEquals(0, MarketTaxMath.uniformPercent("  "));
        assertEquals(0, MarketTaxMath.uniformPercent(null, 0.05));
    }

    @Test
    void liveCompaniesClimateRateIsSingleSource() {
        // climate.<gov>.tax-rate fraction wins over the fallback table.
        assertEquals(7.5, MarketTaxMath.uniformPercent("republic", 0.075), 1e-9);
        assertEquals(0, MarketTaxMath.uniformPercent("fascist", 0.0));
        assertEquals(3.0, MarketTaxMath.uniformPercent("unknown-gov", 0.03), 1e-9);
        assertEquals(0, MarketTaxMath.uniformPercent("republic", -0.05)); // never pays buyer
    }

    @Test
    void feeRoundsToCentsAndConservesExactly() {
        assertEquals(5.0, MarketTaxMath.fee(100, 5.0), 1e-9);
        assertEquals(1.67, MarketTaxMath.fee(33.33, 5.0), 1e-9);   // 1.6665 -> 1.67
        assertEquals(0.01, MarketTaxMath.fee(0.25, 5.0), 1e-9);    // 0.0125 -> 0.01
        assertEquals(0, MarketTaxMath.fee(0, 5.0), 1e-9);
        assertEquals(0, MarketTaxMath.fee(100, 0), 1e-9);
        assertEquals(0, MarketTaxMath.fee(100, -5.0), 1e-9);
        double total = 123.45, fee = MarketTaxMath.fee(total, 5.0);
        assertEquals(total + fee, total + 6.17, 1e-9);
    }
}
