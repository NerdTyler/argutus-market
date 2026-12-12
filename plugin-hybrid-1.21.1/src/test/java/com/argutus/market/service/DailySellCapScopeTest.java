package com.argutus.market.service;

import com.argutus.market.economy.EconomyPort;
import com.argutus.market.event.EventLogPort;
import com.argutus.market.event.MarketEvent;
import com.argutus.market.logic.PriceMath;
import com.argutus.market.store.SharedMarketStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §M22 — the daily sell cap's SCOPE. The cap is the §51
 * OUTAGE brake: it bounds the backup-credit (IOU) a player
 * can earn selling into the backup per day. Real-money sales
 * (standalone / PROMOTED, and MIRRORING's real Divinity-money
 * sells) are never sliced or refused by it and never feed
 * the sold-today counter. The 2026-12-07 live incident: a
 * standalone /sellall filled the counter with real-money
 * sales, and the next /sell refused "Daily sell cap reached
 * (400 credit/day)."
 */
class DailySellCapScopeTest {
    private static final double EPS = 1e-6;
    private static final long T0 = 1_700_000_000_000L;
    private static final String SHARP = "enchant:sharpness";
    private static final String CAP_MESSAGE = "Daily sell cap reached (400.0 credit/day). Try again tomorrow.";

    @TempDir File dir;

    private static final class Hook implements MarketService.LifecycleHook {
        @Override public void onPromoted() {}
        @Override public void onHandback() {}
    }

    private static final class CaptureLog implements EventLogPort {
        final List<MarketEvent> events = new ArrayList<>();
        @Override public MarketEvent append(String type, Map<String, String> data, long timestampMillis) {
            MarketEvent e = MarketEvent.create(events.size(), "test", timestampMillis, type, data,
                    events.isEmpty() ? MarketEvent.GENESIS : events.get(events.size() - 1).id());
            events.add(e);
            return e;
        }
        @Override public List<MarketEvent> replay() { return List.copyOf(events); }
        @Override public String instanceId() { return "test"; }
    }

    private MarketService service(SharedMarketStore store, FakeEconomyPort port, CaptureLog log) {
        return new MarketService(store, port, MarketService.Settings.defaults(), Logger.getLogger("test"), new Hook(), log);
    }

    /** A mirroring service with a flat book (elasticity 0), the XP basis, and Divinity's enchant table folded in. */
    private MarketService mirroringWithBook(FakeEconomyPort port, CaptureLog log) {
        return mirroringWithBook(port, log, 0.05);
    }

    private MarketService mirroringWithBook(FakeEconomyPort port, CaptureLog log, double xpPrice) {
        port.table.put("OAK_LOG", new EconomyPort.LiveEntry(1.0, 1000, 0));
        port.enchantTable.put(SHARP, new EconomyPort.LiveEntry(50.0, 0, 0));
        MarketService s = service(new SharedMarketStore(dir), port, log);
        s.onStartup(T0);
        assertEquals(MarketService.State.MIRRORING, s.state());
        assertTrue(s.snapshotPass(100, T0));
        Map<String, Double> basis = new LinkedHashMap<>();
        basis.put(MarketService.XP_KEY, xpPrice);
        basis.putAll(MarketService.withEnchantBasis(Map.of(), port.liveEnchantEntries()));
        s.store().setReferenceBasis(basis, 1.0);
        return s;
    }

    /** Tyler's live shape: standalone/forever mode — the market IS the economy, sales settle in real money. */
    private MarketService promoted(FakeEconomyPort port, CaptureLog log, UUID a) {
        return promoted(port, log, a, 0.05);
    }

    private MarketService promoted(FakeEconomyPort port, CaptureLog log, UUID a, double xpPrice) {
        MarketService s = mirroringWithBook(port, log, xpPrice);
        s.balanceSweepNow(() -> Map.of(a, 1_000.0), T0 + 10);
        port.live = false;
        s.evaluate(T0 + 20);
        s.evaluate(T0 + 20 + MarketService.Settings.defaults().promotionThresholdMillis());
        assertEquals(MarketService.State.PROMOTED, s.state());
        // In forever mode the port IS this market's own Vault face (the fake's money map stands in for it).
        port.live = true;
        port.balances.put(a, 1_000.0);
        return s;
    }

    private MarketService outage(FakeEconomyPort port, CaptureLog log) {
        MarketService s = mirroringWithBook(port, log);
        port.live = false;
        s.evaluate(T0 + 1_000);
        assertEquals(MarketService.State.OUTAGE, s.state());
        return s;
    }

    // ------------------------------------------------------------ real money: no cap, no counter

    @Test
    void realMoneyItemSellsAreNeverCappedAndNeverTouchTheCounter() {
        FakeEconomyPort port = new FakeEconomyPort();
        UUID a = UUID.randomUUID();
        MarketService s = promoted(port, new CaptureLog(), a);

        var j = s.judgeSell(a, "OAK_LOG", 640, 640, 100);
        assertTrue(j.ok());
        assertTrue(j.realMoney());
        assertEquals(640, j.qty()); // the full per-trade amount — NOT sliced to the 400 cap
        var out = s.executeSellMoney(a, "A", "OAK_LOG", 640, 100, T0 + 30);
        assertTrue(out.ok());
        assertEquals(640.0, out.total(), EPS);
        assertEquals(1_640.0, port.balance(a), EPS);
        assertEquals(0.0, s.store().soldToday(a, 100), EPS);

        // The incident replay: a sellall-scale day (1,280 real money sold), then the next /sell.
        assertTrue(s.executeSellMoney(a, "A", "OAK_LOG", 640, 100, T0 + 31).ok());
        var next = s.judgeSell(a, "OAK_LOG", 640, 640, 100);
        assertTrue(next.ok());
        assertEquals(640, next.qty());
        assertEquals(0.0, s.store().soldToday(a, 100), EPS);
    }

    @Test
    void realMoneyPricedSellsAreNeverCappedAndNeverTouchTheCounter() {
        FakeEconomyPort port = new FakeEconomyPort();
        UUID a = UUID.randomUUID();
        MarketService s = promoted(port, new CaptureLog(), a);

        var j = s.judgeSellPriced(a, "OAK_LOG", 100, 900.0, 100); // 900 total — past the 400 cap on its face
        assertTrue(j.ok());
        assertEquals(100, j.qty()); // NOT sliced proportionally to the cap
        assertEquals(900.0, j.total(), EPS);
        assertTrue(s.executeSellPriced(a, "A", "OAK_LOG", 100, 900.0, 100, T0 + 30).ok());
        assertEquals(0.0, s.store().soldToday(a, 100), EPS);
    }

    @Test
    void realMoneyXpSellsPastTheCapLeaveTheCounterUntouched() {
        FakeEconomyPort port = new FakeEconomyPort();
        UUID a = UUID.randomUUID();
        // XP priced at 1.0/point: ONE 640-point sale is 640 credit — past the
        // 400 cap on its face, so under the leak the very first judge refused.
        MarketService s = promoted(port, new CaptureLog(), a, 1.0);

        for (int i = 0; i < 3; i++) {
            var j = s.judgeXpSell(a, 640, 640, 100);
            assertTrue(j.ok(), "trade " + i + " refused: " + j.refusal());
            assertTrue(s.executeXpSellMoney(a, "A", 640, 100, T0 + 30 + i).ok());
        }
        assertTrue(port.balance(a) > 1_600.0, "the real money landed (balance was " + port.balance(a) + ")");
        assertEquals(0.0, s.store().soldToday(a, 100), EPS);
    }

    @Test
    void realMoneyEnchantSellsAreNeverCappedAndNeverTouchTheCounter() {
        FakeEconomyPort port = new FakeEconomyPort();
        UUID a = UUID.randomUUID();
        MarketService s = promoted(port, new CaptureLog(), a);

        double unit = s.sellUnit(SHARP);
        var j = s.judgeEnchantSell(a, SHARP, 20, 20, 100); // 20 × ~50 = ~1,000 — past the cap on its face
        assertTrue(j.ok());
        assertEquals(20, j.qty()); // NOT sliced to the cap
        assertEquals(50.0, unit, EPS); // the marginal quote is unchanged…
        // …but §M23 (0.4.3) settles the 20 levels for the curve integral ∫₁₀₀¹²⁰, not 20 × unit flat.
        assertEquals(PriceMath.integratedTotal(50, 100, 100, 120, 0.5), j.total(), EPS);
        assertTrue(s.executeEnchantSellMoney(a, "A", SHARP, 20, 100, T0 + 30).ok());
        assertEquals(0.0, s.store().soldToday(a, 100), EPS);
        var next = s.judgeEnchantSell(a, SHARP, 20, 20, 100);
        assertTrue(next.ok());
        assertEquals(20, next.qty());
    }

    @Test
    void realMoneySalesDoNotBurnTheOutageBrake() {
        FakeEconomyPort port = new FakeEconomyPort();
        UUID a = UUID.randomUUID();
        MarketService p = promoted(port, new CaptureLog(), a);
        assertTrue(p.executeSellMoney(a, "A", "OAK_LOG", 640, 100, T0 + 30).ok());
        assertTrue(p.executeSellMoney(a, "A", "OAK_LOG", 640, 100, T0 + 31).ok());
        assertEquals(0.0, p.store().soldToday(a, 100), EPS);

        // Promotion is sticky in the shared store, so no sister instance can
        // re-enter OUTAGE over this dir — the persisted counter IS the artefact
        // an outage day inherits. It must read zero: the real-money day cost
        // the brake nothing. (The brake itself, read at full headroom, is
        // proven by the OUTAGE tests below.)
        SharedMarketStore reloaded = new SharedMarketStore(dir);
        reloaded.load();
        assertEquals(0.0, reloaded.soldToday(a, 100), EPS);
    }

    // ------------------------------------------------------------ backup credit: the cap stands, unchanged

    @Test
    void backupItemSellsStillSliceAndRefuseAtTheCapWithTheSameMessage() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = outage(port, new CaptureLog());
        UUID a = UUID.randomUUID();

        var j = s.judgeSell(a, "OAK_LOG", 10_000, 10_000, 100);
        assertTrue(j.ok());
        assertFalse(j.realMoney());
        assertEquals(400, j.qty()); // the §51 cap slices the trade
        assertTrue(s.executeSellMoney(a, "A", "OAK_LOG", j.qty(), 100, T0 + 2).ok());
        assertEquals(400.0, s.store().soldToday(a, 100), EPS); // backup earnings DO feed the counter

        var refused = s.judgeSell(a, "OAK_LOG", 10, 10, 100);
        assertFalse(refused.ok());
        assertEquals(CAP_MESSAGE, refused.refusal()); // the refusal text is byte-identical
    }

    @Test
    void backupXpSellsStillRefusePastTheCap() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = outage(port, new CaptureLog());
        UUID a = UUID.randomUUID();
        s.store().addSoldToday(a, 100, 390.0); // 10 of headroom left

        var big = s.judgeXpSell(a, 640, 640, 100); // 32 credit > 10 headroom — all-or-nothing refusal
        assertFalse(big.ok());
        assertTrue(big.refusal().contains("daily sell cap"));
        var small = s.judgeXpSell(a, 100, 640, 100); // the integrated credit (≈4.14) fits
        assertTrue(small.ok());
        assertTrue(s.executeXpSellMoney(a, "A", 100, 100, T0 + 2).ok());
        // §M23 (0.4.3): the counter feeds the SETTLED credit — the curve integral
        // ∫₁₀₀²⁰⁰ of the 0.05 XP curve — not the pre-0.4.3 flat 5.0.
        assertEquals(390.0 + PriceMath.integratedTotal(0.05, 100, 100, 200, 0.5), s.store().soldToday(a, 100), EPS);
    }

    @Test
    void backupEnchantSellsStillSliceAtTheCap() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = outage(port, new CaptureLog());
        UUID a = UUID.randomUUID();
        double unit = s.sellUnit(SHARP);
        var j = s.judgeEnchantSell(a, SHARP, 20, 20, 100);
        assertTrue(j.ok());
        assertTrue(j.qty() < 20); // the 400/day cap binds (unit price ~50)
        assertTrue(j.qty() * unit <= 400.0 + EPS);
        assertTrue(s.executeEnchantSellMoney(a, "A", SHARP, j.qty(), 100, T0 + 2).ok());
        // §M23 (0.4.3): the counter feeds the SETTLED total (the curve integral over
        // the sliced quantity), which stays within the cap the flat slice computed.
        assertEquals(j.total(), s.store().soldToday(a, 100), EPS);
        assertEquals(PriceMath.integratedTotal(50, 100, 100, 100 + j.qty(), 0.5), j.total(), EPS);
    }
}
