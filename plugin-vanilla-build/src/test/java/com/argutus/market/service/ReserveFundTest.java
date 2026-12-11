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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §M25 (0.4.5) the market-maker reserve — no burned money. Buys
 * credit the reserve, sells debit it, player money + reserve is
 * conserved exactly, the reserve has NO floor (sell-first goes
 * negative = net issued, never blocked, settlement untouched),
 * the §M24 tax leg is not reserve money, and the backup-credit
 * leg keeps its own reserve.
 */
class ReserveFundTest {
    private static final double EPS = 1e-9;
    private static final long T0 = 1_700_000_000_000L;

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
    void buyCreditsReserveSellDebitsRoundTripConserves() {
        FakeEconomyPort port = new FakeEconomyPort();
        Events events = new Events();
        MarketService s = mirroring(port, events);
        UUID a = UUID.randomUUID();
        port.balances.put(a, 1000.0);
        var buy = s.executeBuy(a, "A", "OAK_LOG", 10, 100, T0 + 1);
        assertTrue(buy.ok());
        assertEquals(900.0, port.balance(a), EPS);
        assertEquals(100.0, s.reserveBalance(true), EPS, "buy price leg credits the reserve");
        assertEquals(1000.0, port.balance(a) + s.reserveBalance(true), EPS, "player + reserve conserved");
        var sell = s.executeSellMoney(a, "A", "OAK_LOG", 10, 100, T0 + 2);
        assertTrue(sell.ok());
        assertEquals(1000.0, port.balance(a), EPS);
        assertEquals(0.0, s.reserveBalance(true), EPS, "sell payment debits the reserve back to zero");
        // Receipts carry the reserve after-value + leg (additive).
        var tradeReceipts = events.appended.stream().filter(m -> m.containsKey("reserve-after")).toList();
        assertEquals(2, tradeReceipts.size());
        assertEquals("100.0", tradeReceipts.get(0).get("reserve-after"));
        assertEquals("real", tradeReceipts.get(0).get("reserve-leg"));
        assertEquals("0.0", tradeReceipts.get(1).get("reserve-after"));
    }

    @Test
    void sellFirstGoesNegativeNeverBlocked() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroring(port, new Events());
        UUID a = UUID.randomUUID();
        port.balances.put(a, 0.0);
        var sell = s.executeSellMoney(a, "A", "OAK_LOG", 5, 100, T0 + 1);
        assertTrue(sell.ok(), "no floor: the first sell ever is not blocked by an empty reserve");
        assertEquals(50.0, port.balance(a), EPS);
        assertEquals(-50.0, s.reserveBalance(true), EPS, "negative reserve = net coin issued by the market maker");
        assertEquals(0.0, port.balance(a) + s.reserveBalance(true), EPS, "still conserved exactly");
    }

    @Test
    void purchaseTaxLegIsNotReserveMoney() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroring(port, new Events());
        s.setTaxCollector((tax, fee) -> true);
        UUID a = UUID.randomUUID();
        port.balances.put(a, 1000.0);
        var tax = new MarketService.PurchaseTax(UUID.randomUUID(), "Argutus", "republic", 2.0);
        var buy = s.executeBuy(a, "A", "OAK_LOG", 10, 100, T0 + 1, tax);
        assertTrue(buy.ok());
        assertEquals(898.0, port.balance(a), EPS, "price 100 + tax 2");
        assertEquals(100.0, s.reserveBalance(true), EPS, "reserve takes the price leg only; the fee went to the faction");
    }

    @Test
    void backupLegKeepsItsOwnReserve() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroring(port, new Events());
        UUID a = UUID.randomUUID();
        port.live = false;
        s.evaluate(T0 + 1);
        assertEquals(MarketService.State.OUTAGE, s.state());
        var sell = s.executeSellMoney(a, "A", "OAK_LOG", 10, 101, T0 + 2);
        assertTrue(sell.ok());
        assertEquals(100.0, s.store().ledgerBalance(a), EPS);
        assertEquals(-100.0, s.reserveBalance(false), EPS, "backup sell debits the backup reserve");
        assertEquals(0.0, s.reserveBalance(true), EPS, "real reserve untouched by IOU credit");
        var buy = s.executeBuy(a, "A", "OAK_LOG", 4, 101, T0 + 3);
        assertTrue(buy.ok());
        assertEquals(-60.0, s.reserveBalance(false), EPS);
        assertEquals(0.0, s.store().ledgerBalance(a) + s.reserveBalance(false), EPS,
                "ledger + backup reserve conserved");
    }

    @Test
    void reservePersistsInTheBook() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroring(port, new Events());
        UUID a = UUID.randomUUID();
        port.balances.put(a, 1000.0);
        assertTrue(s.executeBuy(a, "A", "OAK_LOG", 10, 100, T0 + 1).ok());
        SharedMarketStore fresh = new SharedMarketStore(dir);
        fresh.load();
        assertEquals(100.0, fresh.reserveBalance(true), EPS);
        assertEquals(0.0, fresh.reserveBalance(false), EPS);
    }
}
