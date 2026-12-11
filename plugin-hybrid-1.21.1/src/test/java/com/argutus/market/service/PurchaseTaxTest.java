package com.argutus.market.service;

import com.argutus.market.economy.EconomyPort;
import com.argutus.market.event.EventLogPort;
import com.argutus.market.event.MarketEvent;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §M24 (0.4.4): the faction purchase tax at the service seam —
 * judged on top of the price, fenced with it, collected into
 * the faction treasury, refunded (never destroyed, never
 * blocking the purchase) when collection fails, absent in wilderness; on the backup-credit leg judged as
 * tax OWED (§M26) and collected from the real balance post-outage.
 */
class PurchaseTaxTest {
    private static final double EPS = 1e-9;
    private static final long T0 = 1_700_000_000_000L;
    private static final UUID FACTION = UUID.randomUUID();
    private static final MarketService.PurchaseTax TAX =
            new MarketService.PurchaseTax(FACTION, "Argutus", "republic", 2.0);

    @TempDir File dir;

    private static final class Hook implements MarketService.LifecycleHook {
        @Override public void onPromoted() {}
        @Override public void onHandback() {}
    }

    private static final class Events implements EventLogPort {
        final List<Map<String, String>> appended = new ArrayList<>();
        @Override public MarketEvent append(String type, Map<String, String> data, long ts) {
            appended.add(data);
            return null;
        }
        @Override public List<MarketEvent> replay() { return List.of(); }
        @Override public String instanceId() { return "test"; }
    }

    /** Mirroring service, flat book: OAK_LOG at 10.0, elasticity 0. */
    private MarketService mirroring(FakeEconomyPort port, Events events) {
        port.table.put("OAK_LOG", new EconomyPort.LiveEntry(10.0, 1000, 0));
        MarketService s = new MarketService(new SharedMarketStore(dir), port,
                MarketService.Settings.defaults(), Logger.getLogger("test"), new Hook(), events);
        s.onStartup(T0);
        assertEquals(MarketService.State.MIRRORING, s.state());
        assertTrue(s.snapshotPass(100, T0));
        return s;
    }

    @Test
    void feeJudgedOnTopAndFencedWithThePrice() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroring(port, new Events());
        UUID a = UUID.randomUUID();
        port.balances.put(a, 100.0); // exactly the price of 10, not price + fee
        var short_ = s.judgeBuy(a, "OAK_LOG", 10, TAX);
        assertFalse(short_.ok());
        assertTrue(short_.refusal().contains("market tax to Argutus"), short_.refusal());
        port.balances.put(a, 102.0); // price 100 + 2% fee
        var j = s.judgeBuy(a, "OAK_LOG", 10, TAX);
        assertTrue(j.ok());
        assertEquals(100.0, j.total(), EPS);
        assertEquals(2.0, j.tax(), EPS);
        assertEquals(102.0, j.grandTotal(), EPS);
        assertEquals("Argutus", j.taxFactionName());
    }

    @Test
    void executeCollectsIntoTheTreasuryAndConserves() {
        FakeEconomyPort port = new FakeEconomyPort();
        Events events = new Events();
        MarketService s = mirroring(port, events);
        List<Double> collected = new ArrayList<>();
        s.setTaxCollector((tax, fee) -> { collected.add(fee); return true; });
        UUID a = UUID.randomUUID();
        port.balances.put(a, 200.0);
        var out = s.executeBuy(a, "A", "OAK_LOG", 10, 100, T0 + 1, TAX);
        assertTrue(out.ok());
        assertEquals(100.0, out.total(), EPS);
        assertEquals(2.0, out.tax(), EPS);
        assertEquals("Argutus", out.taxFactionName());
        assertFalse(out.taxRefunded());
        assertEquals(98.0, port.balance(a), EPS);          // charged price + fee, once
        assertEquals(List.of(2.0), collected);              // faction received exactly the fee
        assertEquals(1, port.withdrawals.size());           // one withdrawal, not two
        var log = s.store().tradeLog().get(s.store().tradeLog().size() - 1);
        assertEquals(-102.0, log.delta(), EPS);             // log reconciles with balance movement
        assertEquals(2.0, log.tax(), EPS);
        assertEquals(FACTION.toString(), log.taxFactionId());
        var receipt = events.appended.get(events.appended.size() - 1);
        assertEquals("2.0", receipt.get("tax"));
        assertEquals(FACTION.toString(), receipt.get("tax-faction"));
        assertEquals("Argutus", receipt.get("tax-faction-name"));
    }

    @Test
    void failedCollectionRefundsAndPurchaseStands() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroring(port, new Events());
        s.setTaxCollector((tax, fee) -> false); // treasury leg refuses
        UUID a = UUID.randomUUID();
        port.balances.put(a, 200.0);
        var out = s.executeBuy(a, "A", "OAK_LOG", 10, 100, T0 + 1, TAX);
        assertTrue(out.ok());                                // never blocked after money moved
        assertEquals(0, out.tax(), EPS);
        assertTrue(out.taxRefunded());
        assertEquals(100.0, port.balance(a), EPS);           // bare price only — fee handed back
        var log = s.store().tradeLog().get(s.store().tradeLog().size() - 1);
        assertEquals(-100.0, log.delta(), EPS);
        assertEquals(0, log.tax(), EPS);
    }

    @Test
    void unwiredCollectorAlsoRefunds() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroring(port, new Events());
        UUID a = UUID.randomUUID();
        port.balances.put(a, 200.0);
        var out = s.executeBuy(a, "A", "OAK_LOG", 10, 100, T0 + 1, TAX);
        assertTrue(out.ok());
        assertTrue(out.taxRefunded());
        assertEquals(100.0, port.balance(a), EPS);
    }

    @Test
    void wildernessBuyIsThePreTaxTradeExactly() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroring(port, new Events());
        UUID a = UUID.randomUUID();
        port.balances.put(a, 200.0);
        var j = s.judgeBuy(a, "OAK_LOG", 10, null);
        assertTrue(j.ok());
        assertEquals(0, j.tax(), EPS);
        var out = s.executeBuy(a, "A", "OAK_LOG", 10, 100, T0 + 1, null);
        assertTrue(out.ok());
        assertEquals(0, out.tax(), EPS);
        assertEquals(100.0, port.balance(a), EPS);
    }

    @Test
    void backupCreditBuyRecordsTaxOwedAndCollectsPostOutage() {
        FakeEconomyPort port = new FakeEconomyPort();
        Events events = new Events();
        MarketService s = mirroring(port, events);
        List<Double> collected = new ArrayList<>();
        s.setTaxCollector((tax, fee) -> { collected.add(fee); return true; });
        UUID a = UUID.randomUUID();
        port.live = false;
        s.evaluate(T0 + 1);
        assertEquals(MarketService.State.OUTAGE, s.state());
        s.gateError(101);
        var sell = s.executeSellMoney(a, "A", "OAK_LOG", 40, 101, T0 + 2); // +400 ledger credit
        assertTrue(sell.ok());
        var j = s.judgeBuy(a, "OAK_LOG", 10, TAX);
        assertTrue(j.ok());
        assertEquals(0, j.tax(), EPS);                       // not charged from IOU credit
        assertEquals(2.0, j.taxOwed(), EPS);                 // §M26: judged + shown as owed
        assertEquals(100.0, j.grandTotal(), EPS);
        var out = s.executeBuy(a, "A", "OAK_LOG", 10, 101, T0 + 3, TAX);
        assertTrue(out.ok());
        assertEquals(0, out.tax(), EPS);
        assertEquals(2.0, out.taxOwed(), EPS);
        assertEquals(300.0, s.store().ledgerBalance(a), EPS); // bare price only from ledger
        assertTrue(collected.isEmpty());                      // nothing minted into treasury
        assertEquals(1, s.store().taxOwed(a).size());
        assertEquals(2.0, s.store().taxOwed(a).get(0).amount(), EPS);
        var receipt = events.appended.get(events.appended.size() - 1);
        assertEquals("2.0", receipt.get("tax-owed"));
        // Real money returns: settlement deposits 300, owed 2 collects to faction.
        port.live = true;
        s.evaluate(T0 + 4);
        assertEquals(MarketService.State.MIRRORING, s.state());
        s.settleSweep(102, T0 + 5, id -> "A");
        assertEquals(List.of(2.0), collected);
        assertEquals(298.0, port.balance(a), EPS);
        assertTrue(s.store().taxOwed(a).isEmpty());
    }

    @Test
    void owedTaxPartialCollectionAndCollectorFailureRefund() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroring(port, new Events());
        UUID a = UUID.randomUUID();
        s.store().addTaxOwed(a, new SharedMarketStore.TaxOwed(
                FACTION.toString(), "Argutus", "republic", 10.0, 5.0, 100));
        port.balances.put(a, 4.0); // covers only part
        List<Double> collected = new ArrayList<>();
        s.setTaxCollector((tax, fee) -> { collected.add(fee); return true; });
        assertEquals(4.0, s.collectOwedTax(a, "A", 101, T0 + 1), EPS);
        assertEquals(0.0, port.balance(a), EPS);
        assertEquals(6.0, s.store().taxOwed(a).get(0).amount(), EPS); // remainder stands
        // Collector refuses: withdrawal refunds, debt unchanged.
        port.balances.put(a, 100.0);
        s.setTaxCollector((tax, fee) -> false);
        assertEquals(0.0, s.collectOwedTax(a, "A", 101, T0 + 2), EPS);
        assertEquals(100.0, port.balance(a), EPS);
        assertEquals(6.0, s.store().taxOwed(a).get(0).amount(), EPS);
        // Next real transaction (a buy) collects first.
        s.setTaxCollector((tax, fee) -> { collected.add(fee); return true; });
        var out = s.executeBuy(a, "A", "OAK_LOG", 1, 101, T0 + 3, null);
        assertTrue(out.ok());
        assertEquals(List.of(4.0, 6.0), collected);
        assertTrue(s.store().taxOwed(a).isEmpty());
        assertEquals(84.0, port.balance(a), EPS); // 100 - 6 owed - 10 price
    }
}
