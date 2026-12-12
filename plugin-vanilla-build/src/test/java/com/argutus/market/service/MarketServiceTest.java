package com.argutus.market.service;

import com.argutus.market.economy.EconomyPort;
import com.argutus.market.logic.PriceMath;
import com.argutus.market.store.SharedMarketStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The §M7 lifecycle at the service seam: quote order, per-class
 * access, the outage ledger (cap, never-negative), settle-exactly-
 * once (including GLOBALLY, across two instances over one shared
 * directory), balance snapshot + promotion seeding, promotion
 * stickiness, the threshold boundary, the closed fresh server,
 * and handback (success, withdraw-diff, abort-restores).
 */
class MarketServiceTest {
    private static final double EPS = 1e-9;
    private static final long T0 = 1_700_000_000_000L;
    private static final String MODDED = "neomod:gear"; // canonical registry-key form (ItemKeys.keyOf lowercases modded keys)

    @TempDir File dir;

    private static final class Hook implements MarketService.LifecycleHook {
        int promoted, handbacks;
        @Override public void onPromoted() { promoted++; }
        @Override public void onHandback() { handbacks++; }
    }

    private MarketService service(SharedMarketStore store, FakeEconomyPort port, Hook hook) {
        return new MarketService(store, port, MarketService.Settings.defaults(), Logger.getLogger("test"), hook);
    }

    private SharedMarketStore store() { return new SharedMarketStore(dir); }

    /** A mirroring service whose book holds the standard flat table (elasticity 0: prices never drift). */
    private MarketService mirroringWithBook(FakeEconomyPort port, Hook hook) {
        port.table.put("OAK_LOG", new EconomyPort.LiveEntry(1.0, 1000, 0));
        port.table.put("COBBLESTONE", new EconomyPort.LiveEntry(0.5, 5000, 0));
        MarketService s = service(store(), port, hook);
        s.onStartup(T0);
        assertEquals(MarketService.State.MIRRORING, s.state());
        assertTrue(s.snapshotPass(100, T0));
        return s;
    }

    // ------------------------------------------------------------ quotes & access

    @Test
    void quoteOrderIsLiveThenSnapshotThenReferenceThenNull() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroringWithBook(port, new Hook());
        port.table.put("OAK_LOG", new EconomyPort.LiveEntry(2.5, 1000, 0));
        assertEquals(2.5, s.quote("OAK_LOG"), EPS);            // live wins while mirroring
        port.live = false;
        s.evaluate(T0 + 1);
        assertEquals(1.0, s.quote("OAK_LOG"), EPS);            // snapshot shadow next
        s.store().setReferenceBasis(Map.of(MODDED, 3.0), 1.0);
        assertEquals(3.0, s.quote(MODDED), EPS);               // reference for the never-priced
        assertNull(s.quote("UNPRICED_THING"));                 // and nothing invents a price
    }

    @Test
    void perClassAccessFollowsTheLifecycle() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroringWithBook(port, new Hook());
        assertNotNull(s.itemGateError("OAK_LOG"));             // vanilla trades at Divinity while it lives
        assertNull(s.itemGateError(MODDED));                   // modded trades here at all times
        port.live = false;
        s.evaluate(T0 + 1);
        assertNull(s.itemGateError("OAK_LOG"));                // outage: everything trades at the backup
        assertNull(s.itemGateError(MODDED));
    }

    // ------------------------------------------------------------ outage ledger

    @Test
    void outageSellsSliceAtTheDailyCapAndBuysDebitTheLedger() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroringWithBook(port, new Hook());
        UUID a = UUID.randomUUID();
        port.live = false;
        s.evaluate(T0 + 1);
        assertEquals(MarketService.State.OUTAGE, s.state());
        assertNull(s.gateError(101));
        var j = s.judgeSell(a, "OAK_LOG", 10_000, 10_000, 101);
        assertTrue(j.ok());
        assertEquals(400, j.qty());                            // the §51 cap slices the trade
        var out = s.executeSellMoney(a, "A", "OAK_LOG", j.qty(), 101, T0 + 2);
        assertTrue(out.ok());
        assertEquals(400.0, s.store().ledgerBalance(a), EPS);
        var buy = s.executeBuy(a, "A", "OAK_LOG", 40, 101, T0 + 3);
        assertTrue(buy.ok());
        assertEquals(360.0, s.store().ledgerBalance(a), EPS);  // ledger debited, never negative
        var tooBig = s.judgeBuy(a, "OAK_LOG", 640);
        assertFalse(tooBig.ok());                              // 640 > 360 credit: refused at judgement
    }

    @Test
    void settleOnceOnReturnAndNeverTwice() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroringWithBook(port, new Hook());
        UUID a = UUID.randomUUID();
        port.live = false;
        s.evaluate(T0 + 1);
        s.gateError(101);
        s.executeSellMoney(a, "A", "OAK_LOG", 100, 101, T0 + 2);   // +100 ledger
        port.live = true;
        s.evaluate(T0 + 3);
        assertEquals(MarketService.State.MIRRORING, s.state());
        assertEquals(1, s.settleSweep(102, T0 + 4, id -> "A"));
        assertEquals(100.0, port.balance(a), EPS);
        assertEquals(0.0, s.store().ledgerBalance(a), EPS);
        assertEquals(100.0, s.store().knownBalance(a), EPS);       // folded into the balance book
        assertEquals(0, s.settleSweep(102, T0 + 5, id -> "A"));    // exactly once
        assertEquals(1, port.deposits.size());
        assertFalse(s.store().outageActive());                     // the outage bookkeeping closed
    }

    @Test
    void settleFailureStaysUnsettledAndRetries() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroringWithBook(port, new Hook());
        UUID a = UUID.randomUUID();
        port.live = false;
        s.evaluate(T0 + 1);
        s.gateError(101);
        s.executeSellMoney(a, "A", "OAK_LOG", 50, 101, T0 + 2);
        port.live = true;
        port.depositOk = false;
        s.evaluate(T0 + 3);
        assertEquals(0, s.settleSweep(102, T0 + 4, id -> "A"));
        assertEquals(50.0, s.store().ledgerBalance(a), EPS);       // untouched
        port.depositOk = true;
        assertEquals(1, s.settleSweep(102, T0 + 5, id -> "A"));
        assertEquals(50.0, port.balance(a), EPS);
    }

    @Test
    void settleOnceIsGlobalAcrossTwoInstances() {
        FakeEconomyPort portA = new FakeEconomyPort();
        FakeEconomyPort portB = new FakeEconomyPort();
        MarketService a = mirroringWithBook(portA, new Hook());
        MarketService b = service(store(), portB, new Hook());
        b.onStartup(T0);
        UUID player = UUID.randomUUID();
        portA.live = false;
        portB.live = false;
        a.evaluate(T0 + 1);
        b.evaluate(T0 + 1);
        a.gateError(101);
        a.executeSellMoney(player, "P", "OAK_LOG", 100, 101, T0 + 2);
        portA.live = true;
        portB.live = true;
        a.evaluate(T0 + 3);
        b.evaluate(T0 + 3);
        assertEquals(1, b.settleSweep(102, T0 + 4, id -> "P"));    // the sister instance pays it
        assertEquals(100.0, portB.balance(player), EPS);
        assertEquals(0, a.settleSweep(102, T0 + 5, id -> "P"));    // and this instance sees the settled flag — never twice
        assertEquals(0.0, portA.balance(player), EPS);
    }

    // ------------------------------------------------------------ survival: snapshots, promotion, handback

    @Test
    void promotionSeedsLiveBalancesFromBookPlusLedger() {
        FakeEconomyPort port = new FakeEconomyPort();
        Hook hook = new Hook();
        MarketService s = mirroringWithBook(port, hook);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();
        s.balanceSweepNow(() -> Map.of(a, 100.0, b, 50.0), T0 + 10);
        port.live = false;
        s.evaluate(T0 + 20);                                       // outage begins
        s.gateError(101);
        s.executeSellMoney(a, "A", "OAK_LOG", 30, 101, T0 + 21);   // ledger +30
        s.executeSellMoney(c, "C", "OAK_LOG", 20, 101, T0 + 22);   // ledger-only player +20
        long threshold = MarketService.Settings.defaults().promotionThresholdMillis();
        s.evaluate(T0 + 20 + threshold);
        assertEquals(MarketService.State.PROMOTED, s.state());
        assertEquals(130.0, s.store().liveBalance(a), EPS);        // 100 book + 30 ledger
        assertEquals(50.0, s.store().liveBalance(b), EPS);
        assertEquals(20.0, s.store().liveBalance(c), EPS);         // no book entry: the ledger alone
        assertEquals(1, hook.promoted);
    }

    @Test
    void promotionIsStickyWhenDivinityReturns() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroringWithBook(port, new Hook());
        UUID a = UUID.randomUUID();
        s.balanceSweepNow(() -> Map.of(a, 100.0), T0 + 10);
        port.live = false;
        s.evaluate(T0 + 20);
        s.gateError(101);
        s.executeSellMoney(a, "A", "OAK_LOG", 30, 101, T0 + 21);
        s.evaluate(T0 + 20 + MarketService.Settings.defaults().promotionThresholdMillis());
        assertEquals(MarketService.State.PROMOTED, s.state());
        port.live = true;                                          // Divinity returns…
        s.evaluate(T0 + 30 + MarketService.Settings.defaults().promotionThresholdMillis());
        assertEquals(MarketService.State.PROMOTED, s.state());     // …and nothing changes
        assertEquals(0, s.settleSweep(102, T0 + 40, id -> "A"));   // no settlement under promotion
        assertEquals(0.0, port.balance(a), EPS);
    }

    @Test
    void thresholdBoundaryIsExact() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroringWithBook(port, new Hook());
        port.live = false;
        s.evaluate(T0 + 20);
        long threshold = MarketService.Settings.defaults().promotionThresholdMillis();
        s.evaluate(T0 + 20 + threshold - 1);
        assertEquals(MarketService.State.OUTAGE, s.state());
        s.evaluate(T0 + 20 + threshold);
        assertEquals(MarketService.State.PROMOTED, s.state());
    }

    @Test
    void freshServerWithNoBooksStaysClosed() {
        FakeEconomyPort port = new FakeEconomyPort();
        port.live = false;
        MarketService s = service(store(), port, new Hook());
        s.onStartup(T0);
        assertEquals(MarketService.State.CLOSED, s.state());
        assertNotNull(s.gateError(100));
    }

    @Test
    void absentAtStartupWithBooksPromotesImmediately() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroringWithBook(port, new Hook());
        UUID a = UUID.randomUUID();
        s.balanceSweepNow(() -> Map.of(a, 100.0), T0 + 5);   // money history: the balance book is the promotion basis
        port.live = false;
        MarketService rebooted = service(store(), port, new Hook());
        rebooted.onStartup(T0 + 100);
        assertEquals(MarketService.State.PROMOTED, rebooted.state());
    }

    @Test
    void pricesAloneNeverPromoteAtStartup() {
        // A price book with NO money history (e.g. a federated seed, §M11)
        // is not a basis to become an economy on.
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroringWithBook(port, new Hook());
        port.live = false;
        MarketService rebooted = service(store(), port, new Hook());
        rebooted.onStartup(T0 + 100);
        assertEquals(MarketService.State.CLOSED, rebooted.state());
    }

    @Test
    void handbackTransfersDifferencesAndResumesMirroring() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroringWithBook(port, new Hook());
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        s.balanceSweepNow(() -> Map.of(a, 130.0, b, 50.0), T0 + 10);
        port.live = false;
        s.evaluate(T0 + 20);
        s.evaluate(T0 + 20 + MarketService.Settings.defaults().promotionThresholdMillis());
        assertEquals(MarketService.State.PROMOTED, s.state());
        s.store().setLiveBalance(a, 200.0);                        // promoted-era movement
        s.store().setLiveBalance(b, 40.0);
        port.live = true;
        port.balances.put(a, 130.0);                               // Divinity still holds the old book
        port.balances.put(b, 50.0);
        var res = s.handback(T0 + 30);
        assertTrue(res.ok(), res.message());
        assertEquals(200.0, port.balance(a), EPS);                 // +70 deposited
        assertEquals(40.0, port.balance(b), EPS);                  // −10 withdrawn
        assertEquals(200.0, s.store().knownBalance(a), EPS);       // the book now records Divinity's truth
        assertEquals(MarketService.State.MIRRORING, s.state());
        assertFalse(s.handback(T0 + 31).ok());                     // no second handback
    }

    @Test
    void handbackAbortRestoresForeverModeWhole() {
        FakeEconomyPort port = new FakeEconomyPort();
        Hook hook = new Hook();
        MarketService s = mirroringWithBook(port, hook);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        s.balanceSweepNow(() -> Map.of(a, 100.0, b, 100.0), T0 + 10);
        port.live = false;
        s.evaluate(T0 + 20);
        s.evaluate(T0 + 20 + MarketService.Settings.defaults().promotionThresholdMillis());
        s.store().setLiveBalance(a, 150.0);
        s.store().setLiveBalance(b, 160.0);
        port.live = true;
        port.balances.put(a, 100.0);
        port.balances.put(b, 100.0);
        port.depositOk = false;                                    // transfers cannot land
        var res = s.handback(T0 + 30);
        assertFalse(res.ok());
        assertEquals(MarketService.State.PROMOTED, s.state());     // still forever mode
        assertTrue(s.store().hasLiveAccount(a));                   // accounts restored
        assertTrue(s.store().hasLiveAccount(b));
        assertEquals(150.0, s.store().liveBalance(a), EPS);        // balances intact
        assertEquals(160.0, s.store().liveBalance(b), EPS);
    }

    @Test
    void moddedItemsTradeInRealMoneyWhileMirroring() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroringWithBook(port, new Hook());
        s.store().setReferenceBasis(Map.of(MODDED, 2.0), 1.0);
        UUID a = UUID.randomUUID();
        var out = s.executeSellMoney(a, "A", MODDED, 10, 100, T0 + 1);
        assertTrue(out.ok());
        assertTrue(out.realMoney());
        // §M23 (0.4.3): the sale settles for the reference-curve integral ∫₁₀₀¹¹⁰
        // of the 2.0 basis (≈19.52 Divinity money, live), not 10 × 2.0 flat.
        assertEquals(PriceMath.integratedTotal(2.0, 100, 100, 110, 0.5), port.balance(a), EPS);
        assertEquals(0.0, s.store().ledgerBalance(a), EPS);        // the ledger was never touched
    }
}
