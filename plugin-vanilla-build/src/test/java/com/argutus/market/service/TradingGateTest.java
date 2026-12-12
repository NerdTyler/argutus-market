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
 * The master trading gate (0.1.1, config market.trading-enabled):
 * OFF, every trade path — item buy/sell (the sellall core), XP
 * buy/sell, /sendcash — refuses with the one plain message at the
 * MarketService choke points and mutates NOTHING (no balance,
 * ledger, book, trade-log, or event-log movement), while reads,
 * mirroring passes, and promotion evaluation keep working. ON
 * (the default), prior behaviour is unchanged.
 */
class TradingGateTest {
    private static final double EPS = 1e-9;
    private static final long T0 = 1_700_000_000_000L;
    private static final String MODDED = "neomod:gear";
    private static final String GATE = MarketService.TRADING_OFF_REFUSAL;

    @TempDir File dir;

    private static final class Hook implements MarketService.LifecycleHook {
        int promoted, handbacks;
        @Override public void onPromoted() { promoted++; }
        @Override public void onHandback() { handbacks++; }
    }

    /** An event log that keeps everything it is handed, so a test can prove a refusal wrote nothing. */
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

    private MarketService service(SharedMarketStore store, FakeEconomyPort port, Hook hook, CaptureLog log) {
        return new MarketService(store, port, MarketService.Settings.defaults(), Logger.getLogger("test"), hook, log);
    }

    /** A mirroring service with the standard flat book, a priced modded item, and a seeded XP price. */
    private MarketService mirroring(FakeEconomyPort port, Hook hook, CaptureLog log) {
        port.table.put("OAK_LOG", new EconomyPort.LiveEntry(1.0, 1000, 0));
        port.table.put("COBBLESTONE", new EconomyPort.LiveEntry(0.5, 5000, 0));
        MarketService s = service(new SharedMarketStore(dir), port, hook, log);
        s.onStartup(T0);
        assertEquals(MarketService.State.MIRRORING, s.state());
        assertTrue(s.snapshotPass(100, T0));
        s.store().setReferenceBasis(Map.of(MODDED, 2.0, MarketService.XP_KEY, 0.05), 1.0);
        return s;
    }

    @Test
    void gateOffRefusesEveryTradePathAndMutatesNothing() {
        FakeEconomyPort port = new FakeEconomyPort();
        CaptureLog log = new CaptureLog();
        MarketService s = mirroring(port, new Hook(), log);
        s.setTradingEnabled(false);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        port.balances.put(a, 1_000.0);
        int eventsBefore = log.events.size();
        double moddedShadow = s.store().shadowQty(MODDED);
        double oakShadow = s.store().shadowQty("OAK_LOG");
        double xpShadow = s.store().shadowQty(MarketService.XP_KEY);

        // Item trades — judge AND execute, modded (real money while mirroring: the exact 0.1.0 gap) and vanilla.
        assertEquals(GATE, s.judgeBuy(a, MODDED, 5).refusal());
        assertEquals(GATE, s.executeBuy(a, "A", MODDED, 5, 100, T0 + 1).refusal());
        assertEquals(GATE, s.judgeSell(a, MODDED, 5, 5, 100).refusal());
        assertEquals(GATE, s.executeSellMoney(a, "A", MODDED, 5, 100, T0 + 1).refusal());
        assertEquals(GATE, s.judgeBuy(a, "OAK_LOG", 5).refusal());
        assertEquals(GATE, s.executeSellMoney(a, "A", "OAK_LOG", 5, 100, T0 + 1).refusal());
        // XP trades — judge AND execute, both directions.
        assertEquals(GATE, s.judgeXpBuy(a, 10).refusal());
        assertEquals(GATE, s.executeXpBuy(a, "A", 10, 100, T0 + 1).refusal());
        assertEquals(GATE, s.judgeXpSell(a, 10, 500, 100).refusal());
        assertEquals(GATE, s.executeXpSellMoney(a, "A", 10, 100, T0 + 1).refusal());
        // /sendcash.
        var pay = s.transfer(a, "A", b, "B", 50.0, 100, T0 + 1);
        assertFalse(pay.ok());
        assertEquals(GATE, pay.refusal());

        // NOTHING moved: balances, ledger, book, trade log, event log.
        assertEquals(1_000.0, port.balance(a), EPS);
        assertEquals(0.0, port.balance(b), EPS);
        assertTrue(port.deposits.isEmpty());
        assertTrue(port.withdrawals.isEmpty());
        assertEquals(0.0, s.store().ledgerBalance(a), EPS);
        assertEquals(0.0, s.store().soldToday(a, 100), EPS);
        assertEquals(moddedShadow, s.store().shadowQty(MODDED), EPS);
        assertEquals(oakShadow, s.store().shadowQty("OAK_LOG"), EPS);
        assertEquals(xpShadow, s.store().shadowQty(MarketService.XP_KEY), EPS);
        assertTrue(s.store().tradeLog().isEmpty());
        assertEquals(eventsBefore, log.events.size());   // a refusal is not an economic act
    }

    @Test
    void gateOffRefusesLedgerTradesInOutageToo() {
        FakeEconomyPort port = new FakeEconomyPort();
        CaptureLog log = new CaptureLog();
        MarketService s = mirroring(port, new Hook(), log);
        UUID a = UUID.randomUUID();
        port.live = false;
        s.evaluate(T0 + 1);
        assertEquals(MarketService.State.OUTAGE, s.state());
        assertNull(s.gateError(101));                       // the outage door itself still opens (reads run)
        s.setTradingEnabled(false);
        int eventsBefore = log.events.size();
        assertEquals(GATE, s.executeSellMoney(a, "A", "OAK_LOG", 10, 101, T0 + 2).refusal());
        assertEquals(GATE, s.executeBuy(a, "A", "OAK_LOG", 10, 101, T0 + 2).refusal());
        assertEquals(GATE, s.transfer(a, "A", UUID.randomUUID(), "B", 5.0, 101, T0 + 2).refusal());
        assertEquals(0.0, s.store().ledgerBalance(a), EPS); // the ledger never woke
        assertTrue(s.store().tradeLog().isEmpty());
        assertEquals(eventsBefore, log.events.size());
    }

    @Test
    void gateOffLeavesReadsMirroringAndSweepsWorking() {
        FakeEconomyPort port = new FakeEconomyPort();
        CaptureLog log = new CaptureLog();
        MarketService s = mirroring(port, new Hook(), log);
        s.setTradingEnabled(false);
        UUID a = UUID.randomUUID();
        port.balances.put(a, 250.0);
        assertNotNull(s.bookQuote(MODDED));                       // quotes answer
        assertEquals(2.0, s.quote(MODDED), EPS);
        assertEquals(250.0, s.displayedBalance(a), EPS);          // balance reads answer
        assertNull(s.gateError(100));
        assertNull(s.itemGateError(MODDED));
        assertTrue(s.snapshotPass(101, T0 + 10));                 // the price mirror still sweeps
        s.balanceSweepNow(() -> Map.of(a, 250.0), T0 + 11);       // the balance mirror still sweeps
        assertEquals(250.0, s.store().knownBalance(a), EPS);
    }

    @Test
    void gateOffPromotionStillFiresAndStaysGated() {
        FakeEconomyPort port = new FakeEconomyPort();
        Hook hook = new Hook();
        CaptureLog log = new CaptureLog();
        MarketService s = mirroring(port, hook, log);
        s.setTradingEnabled(false);
        UUID a = UUID.randomUUID();
        s.balanceSweepNow(() -> Map.of(a, 100.0), T0 + 10);
        port.live = false;
        s.evaluate(T0 + 20);
        assertEquals(MarketService.State.OUTAGE, s.state());
        s.evaluate(T0 + 20 + MarketService.Settings.defaults().promotionThresholdMillis());
        assertEquals(MarketService.State.PROMOTED, s.state());    // forever mode fires under the gate
        assertEquals(1, hook.promoted);
        assertEquals(100.0, s.displayedBalance(a), EPS);          // the promoted book reads
        assertEquals(GATE, s.executeSellMoney(a, "A", MODDED, 5, 102, T0 + 30).refusal());  // promoted-but-gated
        assertEquals(GATE, s.transfer(a, "A", UUID.randomUUID(), "B", 5.0, 102, T0 + 30).refusal());
        assertEquals(100.0, s.store().liveBalance(a), EPS);
    }

    @Test
    void gateOnByDefaultKeepsPriorBehaviour() {
        FakeEconomyPort port = new FakeEconomyPort();
        CaptureLog log = new CaptureLog();
        MarketService s = mirroring(port, new Hook(), log);
        assertTrue(s.tradingEnabled());                           // default TRUE — a fresh install trades
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        port.balances.put(a, 100.0);
        var sell = s.executeSellMoney(a, "A", MODDED, 10, 100, T0 + 1);
        assertTrue(sell.ok());                                    // the modded real-money trade of 0.1.0, unchanged
        // §M23 (0.4.3): the sale settles for the curve integral (≈19.52), not 10 × 2.0 flat.
        assertEquals(100.0 + PriceMath.integratedTotal(2.0, 100, 100, 110, 0.5), port.balance(a), EPS);
        var pay = s.transfer(a, "A", b, "B", 5.0, 100, T0 + 2);
        assertTrue(pay.ok());
        assertEquals(5.0, port.balance(b), EPS);
        var xp = s.executeXpBuy(a, "A", 10, 100, T0 + 3);
        assertTrue(xp.ok());
        s.setTradingEnabled(false);                               // and the same service, gated, refuses the same trade
        assertEquals(GATE, s.executeSellMoney(a, "A", MODDED, 10, 100, T0 + 4).refusal());
        s.setTradingEnabled(true);
        assertTrue(s.executeSellMoney(a, "A", MODDED, 1, 100, T0 + 5).ok());
    }
}
