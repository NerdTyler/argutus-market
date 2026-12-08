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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The enchant market (§M15) at the service seam: the basis folds
 * from Divinity's enchant table into the reference book, the
 * desk takes the vanilla access class (closed while Divinity
 * lives, open in outage and forever mode), held-item trades are
 * judged on (current level, max level) integers, refusals are
 * total for the lying classes, the daily cap slices sells, the
 * trading gate binds, and the book is shared cross-server.
 */
class EnchantMarketTest {
    private static final double EPS = 1e-6;
    private static final long T0 = 1_700_000_000_000L;
    private static final String SHARP = "enchant:sharpness";
    private static final String GATE = MarketService.TRADING_OFF_REFUSAL;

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

    /** A mirroring service whose host has folded Divinity's enchant table into the reference basis (the ArgutusMarket refresh). */
    private MarketService mirroring(FakeEconomyPort port, CaptureLog log) {
        port.table.put("OAK_LOG", new EconomyPort.LiveEntry(1.0, 1000, 0));
        port.enchantTable.put(SHARP, new EconomyPort.LiveEntry(50.0, 0, 0));
        MarketService s = service(new SharedMarketStore(dir), port, log);
        s.onStartup(T0);
        assertEquals(MarketService.State.MIRRORING, s.state());
        assertTrue(s.snapshotPass(100, T0));
        s.store().setReferenceBasis(MarketService.withEnchantBasis(Map.of(), port.liveEnchantEntries()), 1.0);
        return s;
    }

    private MarketService outage(FakeEconomyPort port, CaptureLog log) {
        MarketService s = mirroring(port, log);
        port.live = false;
        s.evaluate(T0 + 1_000);
        assertEquals(MarketService.State.OUTAGE, s.state());
        return s;
    }

    // ------------------------------------------------------------ the basis fold

    @Test
    void withEnchantBasisLetsDivinityWinAndConfigFillGaps() {
        Map<String, Double> base = Map.of(SHARP, 5.0, "enchant:unbreaking", 30.0);
        Map<String, EconomyPort.LiveEntry> live = Map.of(
                SHARP, new EconomyPort.LiveEntry(50.0, 0, 0),
                "enchant:mending", new EconomyPort.LiveEntry(900.0, 0, 0));
        Map<String, Double> out = MarketService.withEnchantBasis(base, live);
        assertEquals(50.0, out.get(SHARP));            // Divinity's price wins for what it prices
        assertEquals(30.0, out.get("enchant:unbreaking")); // config fills what Divinity never priced
        assertEquals(900.0, out.get("enchant:mending"));
        assertEquals(base, MarketService.withEnchantBasis(base, Map.of())); // an empty live table changes nothing
    }

    @Test
    void keyDisciplineNeverCollides() {
        assertEquals(SHARP, MarketService.enchantKeyOf("sharpness"));
        assertEquals(SHARP, MarketService.enchantKeyOf("minecraft:sharpness"));
        assertEquals(SHARP, MarketService.enchantKeyOf("enchant:sharpness"));
        assertEquals("enchant:somemod:rage", MarketService.enchantKeyOf("somemod:rage"));
        assertTrue(MarketService.isEnchantKey(SHARP));
        assertFalse(MarketService.isEnchantKey("DIAMOND"));
        assertFalse(MarketService.isEnchantKey(MarketService.XP_KEY));
        assertEquals("sharpness", MarketService.enchantPathOf(SHARP));
    }

    // ------------------------------------------------------------ the access class

    @Test
    void deskIsClosedWhileDivinityLivesAndKnownFromItsTable() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroring(port, new CaptureLog());
        assertFalse(s.enchantTradeableNow());
        assertNotNull(s.enchantGateError(SHARP)); // Divinity's own desk answers while it lives
        assertTrue(s.knownEnchantKeys().contains(SHARP));
        assertEquals(50.0, s.enchantQuote(SHARP), EPS); // the folded basis prices it at the seed
    }

    // ------------------------------------------------------------ outage trades

    @Test
    void outageBuyAndSellMoveMoneyBookAndLog() {
        FakeEconomyPort port = new FakeEconomyPort();
        CaptureLog log = new CaptureLog();
        MarketService s = outage(port, log);
        UUID a = UUID.randomUUID();
        s.store().ledgerCredit(a, 500.0);
        assertNull(s.enchantGateError(SHARP));

        var j = s.judgeEnchantBuy(a, SHARP, 2, 3, 5);
        assertTrue(j.ok());
        // §M23 (0.4.3): settlement integrates the curve — buying 2 levels from the
        // 100-seed shadow costs ∫₉₈¹⁰⁰, not 2 × the flat 50 quote (pre-0.4.3 shape).
        double buyTotal = PriceMath.integratedTotal(50, 100, 98, 100, 0.5);
        assertEquals(buyTotal / 2, j.unitPrice(), EPS);
        assertEquals(buyTotal, j.total(), EPS);
        assertFalse(j.realMoney()); // outage money is ledger money
        var out = s.executeEnchantBuy(a, "A", SHARP, 2, 3, 5, 100, T0 + 2_000);
        assertTrue(out.ok());
        assertEquals(500.0 - buyTotal, s.store().ledgerBalance(a), EPS);
        assertEquals(98.0, s.store().shadowQty(SHARP), EPS); // the buy drew the book down

        double unitAfter = s.sellUnit(SHARP);
        var js = s.judgeEnchantSell(a, SHARP, 2, 5, 100);
        assertTrue(js.ok());
        var sold = s.executeEnchantSellMoney(a, "A", SHARP, 2, 100, T0 + 3_000);
        assertTrue(sold.ok());
        // §M23: the sell back over the same shadow interval pays exactly what the buy
        // cost — the ledger closes the round trip at the 500 it started with.
        assertEquals(500.0, s.store().ledgerBalance(a), EPS);
        assertEquals(100.0, s.store().shadowQty(SHARP), EPS); // the sell restocked the book
        assertEquals(sold.total(), s.store().soldToday(a, 100), EPS);
        assertEquals(2, s.store().tradeLog().size());
        assertTrue(log.events.stream().anyMatch(e -> e.type().equals(MarketEvent.TRADE_BUY) && SHARP.equals(e.data().get("item"))));
        assertTrue(log.events.stream().anyMatch(e -> e.type().equals(MarketEvent.TRADE_SELL) && SHARP.equals(e.data().get("item"))));
    }

    @Test
    void refusalsAreTotal() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = outage(port, new CaptureLog());
        UUID a = UUID.randomUUID();
        s.store().ledgerCredit(a, 60.0);

        // Levels beyond the item's max — refused whole, nothing moves.
        var beyond = s.judgeEnchantBuy(a, SHARP, 2, 4, 5);
        assertFalse(beyond.ok());
        assertTrue(beyond.refusal().contains("all-or-nothing"));
        assertFalse(s.executeEnchantBuy(a, "A", SHARP, 2, 4, 5, 100, T0 + 1).ok());
        // Insufficient funds (2 levels cost ≈100.5 integrated, the ledger holds 60).
        assertFalse(s.judgeEnchantBuy(a, SHARP, 2, 0, 5).ok());
        // Not on the item, and more levels than the item carries.
        assertFalse(s.judgeEnchantSell(a, SHARP, 1, 0, 100).ok());
        var tooMany = s.judgeEnchantSell(a, SHARP, 3, 2, 100);
        assertFalse(tooMany.ok());
        assertTrue(tooMany.refusal().contains("all-or-nothing"));
        // Book stock bounds buys totally, like the XP desk.
        s.store().setShadowQty(SHARP, 1);
        assertFalse(s.judgeEnchantBuy(a, SHARP, 2, 0, 5).ok());

        assertEquals(60.0, s.store().ledgerBalance(a), EPS);
        assertEquals(0.0, s.store().soldToday(a, 100), EPS);
        assertTrue(s.store().tradeLog().isEmpty());
    }

    @Test
    void dailyCapSlicesEnchantSellsLikeItemSells() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = outage(port, new CaptureLog());
        UUID a = UUID.randomUUID();
        double unit = s.sellUnit(SHARP);
        var j = s.judgeEnchantSell(a, SHARP, 20, 20, 100);
        assertTrue(j.ok());
        assertTrue(j.qty() < 20); // the 400/day cap binds (unit price ~50)
        assertTrue(j.qty() * unit <= 400.0 + EPS);
        assertTrue((j.qty() + 1) * unit > 400.0 - EPS);
        // §M23 (0.4.3): the sliced quantity is unchanged; the settled total walks the
        // curve, so it lands just under the flat slice total — still within the cap.
        assertEquals(PriceMath.integratedTotal(50, 100, 100, 100 + j.qty(), 0.5), j.total(), EPS);
        assertTrue(j.total() <= 400.0 + EPS);
    }

    // ------------------------------------------------------------ the gate + forever mode

    @Test
    void tradingGateBindsTheEnchantDesk() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = outage(port, new CaptureLog());
        UUID a = UUID.randomUUID();
        s.store().ledgerCredit(a, 500.0);
        s.setTradingEnabled(false);
        assertEquals(GATE, s.judgeEnchantBuy(a, SHARP, 1, 0, 5).refusal());
        assertEquals(GATE, s.executeEnchantBuy(a, "A", SHARP, 1, 0, 5, 100, T0 + 1).refusal());
        assertEquals(GATE, s.judgeEnchantSell(a, SHARP, 1, 1, 100).refusal());
        assertEquals(GATE, s.executeEnchantSellMoney(a, "A", SHARP, 1, 100, T0 + 1).refusal());
        assertEquals(500.0, s.store().ledgerBalance(a), EPS);
        assertTrue(s.store().tradeLog().isEmpty());
    }

    @Test
    void promotedDeskTradesRealMoney() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroring(port, new CaptureLog());
        UUID a = UUID.randomUUID();
        s.balanceSweepNow(() -> Map.of(a, 1_000.0), T0 + 10);
        port.live = false;
        s.evaluate(T0 + 20);
        s.evaluate(T0 + 20 + MarketService.Settings.defaults().promotionThresholdMillis());
        assertEquals(MarketService.State.PROMOTED, s.state());
        assertNull(s.enchantGateError(SHARP));
        assertTrue(s.enchantTradeableNow());
        // In forever mode the port IS this market's own Vault face (the fake's money map stands in for it).
        port.live = true;
        port.balances.put(a, 1_000.0);
        var out = s.executeEnchantBuy(a, "A", SHARP, 2, 0, 5, 100, T0 + 30);
        assertTrue(out.ok());
        assertTrue(out.realMoney());
        // §M23 (0.4.3): the buy settles for the curve integral ∫₉₈¹⁰⁰ (≈100.51), not 2 × 50 flat.
        assertEquals(1000.0 - PriceMath.integratedTotal(50, 100, 98, 100, 0.5), port.balance(a), EPS);
    }

    // ------------------------------------------------------------ cross-server

    @Test
    void enchantPricesAreSharedAcrossInstances() {
        FakeEconomyPort port = new FakeEconomyPort();
        CaptureLog log = new CaptureLog();
        MarketService a = outage(port, log);
        UUID player = UUID.randomUUID();
        a.store().ledgerCredit(player, 5_000.0);
        double quoteBefore = a.enchantQuote(SHARP);

        // A sister instance over the same shared store dir.
        MarketService b = service(new SharedMarketStore(dir), port, new CaptureLog());
        b.onStartup(T0);
        b.store().setReferenceBasis(MarketService.withEnchantBasis(Map.of(), port.liveEnchantEntries()), 1.0);

        var out = a.executeEnchantBuy(player, "A", SHARP, 10, 0, 5 + 5, 100, T0 + 5_000);
        assertTrue(out.ok());
        assertEquals(90.0, a.store().shadowQty(SHARP), EPS);

        b.store().reloadBookIfChanged(); // the sister's read path, as /market status and the feed do
        assertEquals(90.0, b.store().shadowQty(SHARP), EPS);
        assertTrue(b.enchantQuote(SHARP) > quoteBefore); // the shared book moved for both servers
    }
}
