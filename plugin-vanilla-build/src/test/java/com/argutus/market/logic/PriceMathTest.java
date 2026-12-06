package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * §50 price backup mimicry: the anchored V2-elasticity curve,
 * shadow movement from trades, the floor, and the fallback
 * selection order (live → snapshot shadow → flat).
 */
class PriceMathTest {
    private static final double EPS = 1e-6;

    @Test
    void anchorIdentityNoMovementAtSeed() {
        // shadowQty == snapshotQty → the price IS the snapshot price, any elasticity.
        assertEquals(0.74, PriceMath.mimicPrice(0.74, 1000, 1000, 0.5), EPS);
        assertEquals(0.74, PriceMath.mimicPrice(0.74, 1000, 1000, 2.0), EPS);
        assertEquals(12.5, PriceMath.mimicPrice(12.5, 40, 40, 0.9), EPS);
    }

    @Test
    void importRaisesTheFallbackPriceByTheHandComputedAmount() {
        // Snapshot: price 0.74, qty 1000, elasticity 0.5. Import of 250 → shadow 750.
        double shadow = PriceMath.shadowAfterImport(1000, 250);
        assertEquals(750, shadow, EPS);
        // 0.74 × (1000/750)^0.5 = 0.74 × 1.1547005… = 0.854478…
        assertEquals(0.854478, PriceMath.mimicPrice(0.74, 1000, shadow, 0.5), 1e-5);
    }

    @Test
    void exportLowersTheFallbackPrice() {
        // Export of 250 → shadow 1250 → 0.74 × (1000/1250)^0.5 = 0.74 × 0.894427… = 0.661876…
        double shadow = PriceMath.shadowAfterExport(1000, 250);
        assertEquals(1250, shadow, EPS);
        assertEquals(0.661876, PriceMath.mimicPrice(0.74, 1000, shadow, 0.5), 1e-5);
    }

    @Test
    void zeroElasticityNeverMoves() {
        assertEquals(0.74, PriceMath.mimicPrice(0.74, 1000, 10, 0), EPS);
        assertEquals(0.74, PriceMath.mimicPrice(0.74, 1000, 999_999, 0), EPS);
    }

    @Test
    void shadowFloorHoldsAtOne() {
        assertEquals(1.0, PriceMath.shadowAfterImport(100, 100), EPS);
        assertEquals(1.0, PriceMath.shadowAfterImport(100, 10_000), EPS);
        assertEquals(1.0, PriceMath.shadowAfterImport(1, 5), EPS);
        // ...and at the floor the price is finite: 0.74 × (1000/1)^0.5 = 0.74 × 31.622777… ≈ 23.4009.
        assertEquals(23.400855, PriceMath.mimicPrice(0.74, 1000, 1, 0.5), 1e-4);
    }

    @Test
    void degenerateSnapshotsServeTheSnapshotPrice() {
        assertEquals(0.74, PriceMath.mimicPrice(0.74, 0, 500, 0.5), EPS);   // no snapshot qty
        assertEquals(0.74, PriceMath.mimicPrice(0.74, 1000, 0, 0.5), EPS);  // no shadow
        assertEquals(0.0, PriceMath.mimicPrice(0, 1000, 500, 0.5), EPS);    // free stays free
    }

    @Test
    void selectionOrderLiveThenSnapshotThenNull() {
        assertEquals(0.74, PriceMath.selectReference(0.74, 0.85));
        assertEquals(0.85, PriceMath.selectReference(null, 0.85));
        assertNull(PriceMath.selectReference(null, null)); // caller falls to the flat basis
    }

    @Test
    void selectionOrderGainsTheReferenceTier() {
        // §51.7: live → snapshot → reference → null; vanilla items never carry a reference quote.
        assertEquals(0.74, PriceMath.selectReference(0.74, 0.85, 1.0));
        assertEquals(0.85, PriceMath.selectReference(null, 0.85, 1.0));
        assertEquals(1.0, PriceMath.selectReference(null, null, 1.0));
        assertNull(PriceMath.selectReference(null, null, null));
        assertEquals(0.85, PriceMath.selectReference(null, 0.85, null)); // the two-arg order, unchanged
    }

    @Test
    void resyncReseedsToTheAnchor() {
        // After trades moved the shadow, a fresh snapshot reseeds it:
        // shadow := new snapshot qty → price == new snapshot price exactly.
        double movedShadow = PriceMath.shadowAfterImport(1000, 400);
        assertEquals(600, movedShadow, EPS);
        double reseeded = 1200; // next snapshot's QUANTITY
        assertEquals(0.80, PriceMath.mimicPrice(0.80, 1200, reseeded, 0.5), EPS);
    }
}
