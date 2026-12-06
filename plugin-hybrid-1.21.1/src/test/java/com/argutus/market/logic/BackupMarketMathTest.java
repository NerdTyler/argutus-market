package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §51 backup market: the ledger's never-negative rule, settlement
 * idempotency, activation gating, the daily sell cap, and buys
 * bounded by the shadow stock.
 */
class BackupMarketMathTest {
    private static final double EPS = 1e-9;

    @Test
    void accessOpensOnlyWhileTheRealMarketIsDown() {
        assertTrue(BackupMarketMath.accessOpen(false));
        assertFalse(BackupMarketMath.accessOpen(true)); // never a parallel market
    }

    @Test
    void ledgerNeverGoesNegative() {
        assertEquals(0, BackupMarketMath.afterCredit(0, 0), EPS);
        assertEquals(50, BackupMarketMath.afterCredit(0, 50), EPS);
        assertEquals(30, BackupMarketMath.afterDebit(50, 20), EPS);
        assertEquals(50, BackupMarketMath.afterDebit(50, 80), EPS);  // refused: untouched
        assertFalse(BackupMarketMath.canDebit(50, 80));
        assertTrue(BackupMarketMath.canDebit(50, 50));               // exact balance spends clean
        assertEquals(0, BackupMarketMath.afterDebit(50, 50), EPS);
        assertEquals(30, BackupMarketMath.shortfall(50, 80), EPS);   // the refusal reports the gap
        assertEquals(0, BackupMarketMath.shortfall(50, 20), EPS);
    }

    @Test
    void settlementPaysExactlyOncePerPeriod() {
        double due = BackupMarketMath.settlementDue(120, false);
        assertEquals(120, due, EPS);
        // After the deposit lands and the settled flag is set, a second sweep is due nothing.
        assertEquals(0, BackupMarketMath.settlementDue(120, true), EPS);
        assertEquals(0, BackupMarketMath.settlementDue(0, false), EPS);
        assertEquals(0, BackupMarketMath.settlementDue(-5, false), EPS); // never a negative payout
    }

    @Test
    void dailySellCapSlicesTheSale() {
        assertEquals(400, BackupMarketMath.sellCreditHeadroom(0, 400), EPS);
        assertEquals(150, BackupMarketMath.sellCreditHeadroom(250, 400), EPS);
        assertEquals(0, BackupMarketMath.sellCreditHeadroom(450, 400), EPS);
        // At 0.5/unit with 150 headroom: 300 units fit, not 301.
        assertEquals(300, BackupMarketMath.sellQtyUnderCap(500, 0.5, 150));
        assertEquals(500, BackupMarketMath.sellQtyUnderCap(500, 0.5, 10_000));
        assertEquals(0, BackupMarketMath.sellQtyUnderCap(500, 0.5, 0));
    }

    @Test
    void buysAreBoundedByShadowStock() {
        assertEquals(64, BackupMarketMath.buyQtyBounded(64, 1000));
        assertEquals(30, BackupMarketMath.buyQtyBounded(64, 30.7));  // whole units of stock
        assertEquals(0, BackupMarketMath.buyQtyBounded(64, 0));
        assertEquals(0, BackupMarketMath.buyQtyBounded(0, 1000));
    }

    @Test
    void playerPricesApplyDivinityScales() {
        assertEquals(0.74, BackupMarketMath.playerBuyUnit(0.74, 1.0), EPS);
        assertEquals(0.37, BackupMarketMath.playerSellUnit(0.74, 0.5), EPS);
        assertEquals(1.48, BackupMarketMath.playerBuyUnit(0.74, 2.0), EPS);
    }

    @Test
    void accessIsPerItemClass() {
        // §51.7: vanilla items keep the outage-only rule exactly; modded items trade at all times.
        assertFalse(BackupMarketMath.accessOpen(true, false));
        assertTrue(BackupMarketMath.accessOpen(true, true));
        assertTrue(BackupMarketMath.accessOpen(false, false));
        assertTrue(BackupMarketMath.accessOpen(false, true));
        assertEquals(BackupMarketMath.accessOpen(true), BackupMarketMath.accessOpen(true, false)); // the door verdict is the vanilla class verdict
    }
}
