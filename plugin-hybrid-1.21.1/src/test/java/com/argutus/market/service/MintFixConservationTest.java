package com.argutus.market.service;

import com.argutus.market.economy.DivinityDataSource;
import com.argutus.market.economy.EconomyPort;
import com.argutus.market.economy.StandaloneEconomyPort;
import com.argutus.market.store.SharedMarketStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §M23 (0.4.3) — the money-printer fix's acceptance tests
 * (audit B1). Settlement integrates the item's own anchored
 * curve over the quantity traded, so the economy CONSERVES
 * money across trade cycles: a round trip over the same
 * shadow interval costs exactly what it pays at 1.0 scales,
 * and the only sink anywhere in a pure player↔market cycle
 * is a declared spread (sell scale below buy scale) plus
 * double rounding. Tolerance is declared here once: EPS =
 * 1e-6 absolute — pure double-arithmetic rounding on totals
 * in the thousands; the pre-fix loop profited ≈4,047 per
 * cycle on the audit's worked example, six orders of
 * magnitude above this tolerance.
 *
 * Every scenario runs in STANDALONE mode — the shipped
 * default and the mode the mint lived in — through the real
 * service executes (the same doors the commands and the GUI
 * call), never through the math seam alone.
 */
class MintFixConservationTest {
    private static final double EPS = 1e-6;
    private static final long T0 = 1_700_000_000_000L;
    private static final long DAY = 100;
    private static final UUID A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final String TESTIUM = "TESTIUM"; // the audit's worked example: price 10, qty 100, elasticity 0.5
    private static final String GRAIN = "GRAIN";     // price 2, qty 50, elasticity 0.5
    private static final String SHARP = "enchant:sharpness"; // basis 120 on the reference curve (seed 100, elasticity 0.5)

    @TempDir File root;
    private int dirSeq = 0;

    private static final class Source implements DivinityDataSource {
        @Override public Map<String, EconomyPort.LiveEntry> materials() {
            return Map.of(TESTIUM, new EconomyPort.LiveEntry(10.0, 100, 0.5),
                    GRAIN, new EconomyPort.LiveEntry(2.0, 50, 0.5));
        }
        @Override public Map<String, EconomyPort.LiveEntry> enchants() {
            return Map.of(SHARP, new EconomyPort.LiveEntry(120.0, 40, 0.8));
        }
        @Override public Map<UUID, Double> balances() { return Map.of(A, 1_000_000.0, B, 1_000_000.0); }
        @Override public boolean balancesReadable() { return true; }
    }

    private static final class Hook implements MarketService.LifecycleHook {
        @Override public void onPromoted() {}
        @Override public void onHandback() {}
    }

    /** A standalone service on a fresh store: the audit's book, the XP basis, two funded players. */
    private MarketService standalone() {
        SharedMarketStore store = new SharedMarketStore(new File(root, "s" + (dirSeq++)));
        MarketService s = new MarketService(store, new StandaloneEconomyPort(store),
                MarketService.Settings.defaults(), Logger.getLogger("mintfix"), new Hook());
        s.setStandaloneMode(true);
        s.onStartup(T0);
        assertEquals(MarketService.State.PROMOTED, s.state());
        var res = s.importDivinity(new Source(), false, DAY, T0 + 1);
        assertTrue(res.ok(), res.refusal());
        store.setReferenceBasis(Map.of(MarketService.XP_KEY, 0.05, SHARP, 120.0), 1.0);
        return s;
    }

    private static double balance(MarketService s, UUID p) { return s.store().liveBalance(p); }

    /** Sell then buy back the same quantity; returns the player's net balance change. */
    private static double sellBuyRoundTrip(MarketService s, UUID p, String key, int qty) {
        double start = balance(s, p);
        var sell = s.executeSellMoney(p, "P", key, qty, DAY, T0 + 10);
        assertTrue(sell.ok(), sell.refusal());
        var buy = s.executeBuy(p, "P", key, qty, DAY, T0 + 11);
        assertTrue(buy.ok(), buy.refusal());
        return balance(s, p) - start;
    }

    /** Buy then sell back the same quantity; returns the player's net balance change. */
    private static double buySellRoundTrip(MarketService s, UUID p, String key, int qty) {
        double start = balance(s, p);
        var buy = s.executeBuy(p, "P", key, qty, DAY, T0 + 10);
        assertTrue(buy.ok(), buy.refusal());
        var sell = s.executeSellMoney(p, "P", key, qty, DAY, T0 + 11);
        assertTrue(sell.ok(), sell.refusal());
        return balance(s, p) - start;
    }

    // ------------------------------------------------------------ the audit's worked example

    @Test
    void auditWorkedExampleIsDead() {
        MarketService s = standalone();
        // Pre-fix: sell 640 @ flat 10.00 = 6,400, buy back @ 3.68 = 2,353, profit ≈ 4,047/cycle.
        var sell = s.executeSellMoney(A, "A", TESTIUM, 640, DAY, T0 + 10);
        assertTrue(sell.ok(), sell.refusal());
        // Post-fix the sale settles for the curve integral ∫₁₀₀⁷⁴⁰ 100/√q dq = 3440.588204…
        assertEquals(3440.588204, sell.total(), 1e-3);
        assertTrue(sell.total() < 6400, "the flat pre-trade payout is gone");
        var buy = s.executeBuy(A, "A", TESTIUM, 640, DAY, T0 + 11);
        assertTrue(buy.ok(), buy.refusal());
        // The buyback walks the same interval back: it costs exactly what the sale paid.
        assertEquals(sell.total(), buy.total(), EPS);
        assertEquals(1_000_000.0, balance(s, A), EPS);
        assertEquals(100.0, s.store().shadowQty(TESTIUM), EPS);
    }

    // ------------------------------------------------------------ round trips across the matrix

    @Test
    void sellBuyRoundTripsConserveAcrossItemsAndQuantities() {
        MarketService s = standalone();
        for (int qty : new int[]{1, 7, 64, 100, 640}) {
            assertEquals(0.0, sellBuyRoundTrip(s, A, TESTIUM, qty), EPS, "TESTIUM sell→buy " + qty);
        }
        for (int qty : new int[]{1, 50, 640}) {
            assertEquals(0.0, sellBuyRoundTrip(s, B, GRAIN, qty), EPS, "GRAIN sell→buy " + qty);
        }
        assertEquals(100.0, s.store().shadowQty(TESTIUM), EPS);
        assertEquals(50.0, s.store().shadowQty(GRAIN), EPS);
    }

    @Test
    void buySellRoundTripsConserveAcrossItemsAndQuantities() {
        MarketService s = standalone();
        for (int qty : new int[]{1, 7, 64, 99}) {
            assertEquals(0.0, buySellRoundTrip(s, A, TESTIUM, qty), EPS, "TESTIUM buy→sell " + qty);
        }
        for (int qty : new int[]{1, 25, 49}) { // 50 would drain GRAIN's book — the drain case has its own test
            assertEquals(0.0, buySellRoundTrip(s, B, GRAIN, qty), EPS, "GRAIN buy→sell " + qty);
        }
        assertEquals(100.0, s.store().shadowQty(TESTIUM), EPS);
        assertEquals(50.0, s.store().shadowQty(GRAIN), EPS);
    }

    @Test
    void fullDrainBuyBackRoundTripLosesTheScarcityTail() {
        MarketService s = standalone();
        // Buying the ENTIRE stock (100 of a 100-shadow book) prices the curve below the
        // book's display floor: the buy costs ∫₀¹⁰⁰ 100/√q dq = 2,000, while the sale
        // back starts from the floored shadow (1) and pays ∫₁¹⁰¹ — the round trip must
        // LOSE, never profit: net = 200(√101 − 1) − 2000 ≈ −190.03.
        double net = buySellRoundTrip(s, A, TESTIUM, 100);
        assertTrue(net < 0, "a full-drain round trip must not profit, net was " + net);
        assertEquals(-190.03, net, 0.5);
    }

    // ------------------------------------------------------------ the other desks

    @Test
    void xpRoundTripsConserve() {
        MarketService s = standalone();
        // Sell first (the desk's shadow grows, so the buyback is always in stock).
        double start = balance(s, A);
        var sell = s.executeXpSellMoney(A, "A", 640, DAY, T0 + 10);
        assertTrue(sell.ok(), sell.refusal());
        var buy = s.executeXpBuy(A, "A", 640, DAY, T0 + 11);
        assertTrue(buy.ok(), buy.refusal());
        assertEquals(sell.total(), buy.total(), EPS);
        assertEquals(start, balance(s, A), EPS);
        // Buy first, including the full 100-point seed stock.
        assertEquals(0.0, xpBuySell(s, A, 37), EPS);
        double drain = xpBuySell(s, A, 100);
        assertTrue(drain <= EPS, "XP full-drain round trip must not profit, net was " + drain);
    }

    private static double xpBuySell(MarketService s, UUID p, int points) {
        double start = balance(s, p);
        var buy = s.executeXpBuy(p, "P", points, DAY, T0 + 12);
        assertTrue(buy.ok(), buy.refusal());
        var sell = s.executeXpSellMoney(p, "P", points, DAY, T0 + 13);
        assertTrue(sell.ok(), sell.refusal());
        return balance(s, p) - start;
    }

    @Test
    void enchantRoundTripsConserve() {
        MarketService s = standalone();
        for (int levels : new int[]{1, 3, 5}) {
            double start = balance(s, A);
            var sell = s.executeEnchantSellMoney(A, "A", SHARP, levels, DAY, T0 + 10);
            assertTrue(sell.ok(), sell.refusal());
            var buy = s.executeEnchantBuy(A, "A", SHARP, levels, 0, 5, DAY, T0 + 11);
            assertTrue(buy.ok(), buy.refusal());
            assertEquals(sell.total(), buy.total(), EPS, "enchant sell→buy " + levels);
            assertEquals(start, balance(s, A), EPS);
        }
    }

    // ------------------------------------------------------------ the priced (durability) path

    @Test
    void pricedSellKeepsDurabilityProportionsAndPricesImpact() {
        MarketService flat = standalone();
        MarketService priced = standalone();
        var flatSell = flat.executeSellMoney(A, "A", TESTIUM, 100, DAY, T0 + 10);
        assertTrue(flatSell.ok(), flatSell.refusal());
        // The same 100 units valued at half durability: the caller's total is the flat
        // total halved BEFORE impact — the priced core must scale it by the same curve
        // ratio, landing at exactly half the flat settlement.
        double flatUnit = priced.sellUnit(TESTIUM);
        var pricedSell = priced.executeSellPriced(A, "A", TESTIUM, 100, 100 * flatUnit * 0.5, DAY, T0 + 10);
        assertTrue(pricedSell.ok(), pricedSell.refusal());
        assertEquals(flatSell.total() * 0.5, pricedSell.total(), EPS);
        assertTrue(pricedSell.total() < 100 * flatUnit * 0.5,
                "the priced path also prices the impact in (old code paid the caller's total verbatim)");
    }

    // ------------------------------------------------------------ whole-system conservation

    @Test
    void interleavedMultiPlayerSequenceConservesTotalMoney() {
        MarketService s = standalone();
        double totalStart = balance(s, A) + balance(s, B);
        // Closed cycles only, interleaved across players, items, desks and directions:
        // no faucet fires (no jobs, no admin), no sink exists at 1.0 scales, so the
        // total across BOTH players must return to the start and every shadow with it.
        sellBuyRoundTrip(s, A, TESTIUM, 200);
        buySellRoundTrip(s, B, TESTIUM, 60);
        sellBuyRoundTrip(s, B, GRAIN, 300);
        xpBuySell(s, A, 40);
        var es = s.executeEnchantSellMoney(B, "B", SHARP, 4, DAY, T0 + 20);
        assertTrue(es.ok(), es.refusal());
        var eb = s.executeEnchantBuy(B, "B", SHARP, 4, 0, 5, DAY, T0 + 21);
        assertTrue(eb.ok(), eb.refusal());
        buySellRoundTrip(s, A, GRAIN, 49);
        sellBuyRoundTrip(s, B, TESTIUM, 640);
        // A player-to-player transfer moves money; it cannot create or destroy it.
        var tr = s.transfer(A, "A", B, "B", 12_345.0, DAY, T0 + 22);
        assertTrue(tr.ok(), tr.refusal());
        assertEquals(totalStart, balance(s, A) + balance(s, B), EPS);
        assertEquals(100.0, s.store().shadowQty(TESTIUM), EPS);
        assertEquals(50.0, s.store().shadowQty(GRAIN), EPS);
        assertEquals(100.0, s.store().shadowQty(MarketService.XP_KEY), EPS);
        assertEquals(100.0, s.store().shadowQty(SHARP), EPS);
    }

    @Test
    void theOnlySinkIsADeclaredSpread() {
        // A PROMOTED service on a fake port with sell scale 0.9 / buy scale 1.0:
        // a sell→buy round trip must lose EXACTLY the spread on the sell leg —
        // loss = (1 − 0.9) × the curve integral — and nothing else.
        FakeEconomyPort port = new FakeEconomyPort();
        port.table.put(TESTIUM, new EconomyPort.LiveEntry(10.0, 100, 0.5));
        port.buyScale = 1.0;
        port.sellScale = 0.9;
        MarketService s = new MarketService(new SharedMarketStore(new File(root, "spread")),
                port, MarketService.Settings.defaults(), Logger.getLogger("mintfix-spread"), new Hook(),
                new DailySellCapScopeCapture());
        s.onStartup(T0);
        assertEquals(MarketService.State.MIRRORING, s.state());
        assertTrue(s.snapshotPass(DAY, T0));
        s.balanceSweepNow(() -> Map.of(A, 1_000_000.0), T0 + 10);
        port.live = false;
        s.evaluate(T0 + 20);
        s.evaluate(T0 + 20 + MarketService.Settings.defaults().promotionThresholdMillis());
        assertEquals(MarketService.State.PROMOTED, s.state());
        port.live = true;
        port.balances.put(A, 1_000_000.0);

        var sell = s.executeSellMoney(A, "A", TESTIUM, 640, DAY, T0 + 30);
        assertTrue(sell.ok(), sell.refusal());
        var buy = s.executeBuy(A, "A", TESTIUM, 640, DAY, T0 + 31);
        assertTrue(buy.ok(), buy.refusal());
        double loss = buy.total() - sell.total();
        // sell.total() = 0.9 × integral, buy.total() = 1.0 × integral → loss = sell.total() / 9.
        assertEquals(sell.total() / 9.0, loss, 1e-4);
        assertEquals(1_000_000.0 - loss, port.balance(A), 1e-4);
    }

    /** Minimal event sink for the spread scenario (the service's six-arg constructor wants one). */
    private static final class DailySellCapScopeCapture implements com.argutus.market.event.EventLogPort {
        private final java.util.List<com.argutus.market.event.MarketEvent> events = new java.util.ArrayList<>();
        @Override public com.argutus.market.event.MarketEvent append(String type, Map<String, String> data, long ts) {
            var e = com.argutus.market.event.MarketEvent.create(events.size(), "test", ts, type, data,
                    events.isEmpty() ? com.argutus.market.event.MarketEvent.GENESIS : events.get(events.size() - 1).id());
            events.add(e);
            return e;
        }
        @Override public java.util.List<com.argutus.market.event.MarketEvent> replay() { return java.util.List.copyOf(events); }
        @Override public String instanceId() { return "test"; }
    }
}
