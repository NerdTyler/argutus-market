package com.argutus.market.service;

import com.argutus.market.economy.DivinityDataSource;
import com.argutus.market.economy.EconomyPort;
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
 * §M20 (0.4.0) service-level closure proofs: the ban toggle
 * (GAP-11), the priced sell's cap slicing + exact-total credit
 * (GAP-22's money core), and the Divinity import folding the
 * variant tables into the book (GAP-19/20).
 */
class ParityClosureTest {
    private static final double EPS = 1e-9;
    private static final long T0 = 1_700_000_000_000L;

    @TempDir File dir;

    private static final class Hook implements MarketService.LifecycleHook {
        @Override public void onPromoted() {}
        @Override public void onHandback() {}
    }

    private MarketService mirroringWithBook(FakeEconomyPort port) {
        port.table.put("OAK_LOG", new EconomyPort.LiveEntry(1.0, 1000, 0));
        port.table.put("COBBLESTONE", new EconomyPort.LiveEntry(0.5, 5000, 0));
        MarketService s = new MarketService(new SharedMarketStore(dir), port,
                MarketService.Settings.defaults(), Logger.getLogger("test"), new Hook());
        s.onStartup(T0);
        assertEquals(MarketService.State.MIRRORING, s.state());
        assertTrue(s.snapshotPass(100, T0));
        return s;
    }

    // ------------------------------------------------------------ GAP-11: the ban toggle

    @Test
    void bannedKeyDoesNotTradeAndUnbanRestoresIt() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroringWithBook(port);
        UUID player = UUID.randomUUID();
        assertNotNull(s.bookQuote("OAK_LOG"));

        s.adminSetBanned("OAK_LOG", true, T0);
        assertTrue(s.banned("OAK_LOG"));
        assertNull(s.bookQuote("OAK_LOG")); // a banned key keeps its book line but has no quote
        String gate = s.itemGateError("OAK_LOG");
        assertNotNull(gate);
        assertTrue(gate.contains("banned"), gate);
        assertFalse(s.judgeBuy(player, "OAK_LOG", 1).ok());
        assertFalse(s.judgeSell(player, "OAK_LOG", 1, 10, 100).ok());
        assertFalse(s.judgeSellPriced(player, "OAK_LOG", 1, 1.0, 100).ok());

        s.adminSetBanned("OAK_LOG", false, T0);
        assertFalse(s.banned("OAK_LOG"));
        assertNotNull(s.bookQuote("OAK_LOG"));
    }

    @Test
    void banPersistsInTheBook() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroringWithBook(port);
        s.adminSetBanned("COBBLESTONE", true, T0);
        SharedMarketStore reloaded = new SharedMarketStore(dir);
        reloaded.load();
        assertTrue(reloaded.isBanned("COBBLESTONE"));
        assertTrue(reloaded.bannedKeys().contains("COBBLESTONE"));
    }

    // ------------------------------------------------------------ GAP-22: the priced sell

    @Test
    void pricedSellSlicesAtTheDailyCapProportionally() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroringWithBook(port);
        UUID player = UUID.randomUUID();
        // §M22: the daily cap's slicing is a BACKUP-CREDIT behaviour,
        // so this runs in OUTAGE — in MIRRORING (real money) the same
        // judgement now passes whole (DailySellCapScopeTest).
        port.live = false;
        s.evaluate(T0 + 1);
        assertEquals(MarketService.State.OUTAGE, s.state());
        // 10 units valued at 1000 total against the 400/day cap: the
        // judge slices to the units the cap affords at the same average.
        var j = s.judgeSellPriced(player, "OAK_LOG", 10, 1000.0, 100);
        assertTrue(j.ok());
        assertEquals(4, j.qty());
        assertEquals(400.0, j.total(), EPS);
        assertEquals(100.0, j.unitPrice(), EPS);
    }

    @Test
    void pricedSellCreditsExactlyTheValuedTotal() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroringWithBook(port);
        UUID player = UUID.randomUUID();
        // A damaged stack's valued total (37.5 for 5 units) is what
        // lands — not the flat 5 × unit the old flow would have paid.
        var out = s.executeSellPriced(player, "Tester", "OAK_LOG", 5, 37.5, 100, T0);
        assertTrue(out.ok());
        assertEquals(37.5, out.total(), EPS);
        assertEquals(37.5, port.balance(player), EPS);
        assertEquals(37.5, out.balanceAfter(), EPS);
    }

    @Test
    void pricedSellRefusesAZeroValueStack() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = mirroringWithBook(port);
        UUID player = UUID.randomUUID();
        var j = s.judgeSellPriced(player, "OAK_LOG", 3, 0.0, 100);
        assertFalse(j.ok());
        assertTrue(j.refusal().contains("too damaged"), j.refusal());
    }

    // ------------------------------------------------------------ GAP-19/20: the variant import

    @Test
    void importFoldsPotionAndSpawnerVariantsIntoTheBook() {
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = new MarketService(new SharedMarketStore(dir), port,
                MarketService.Settings.defaults(), Logger.getLogger("test"), new Hook());
        s.onStartup(T0);
        DivinityDataSource source = new DivinityDataSource() {
            @Override public Map<String, EconomyPort.LiveEntry> materials() {
                return Map.of("STONE", new EconomyPort.LiveEntry(1.0, 100, 0));
            }
            @Override public Map<String, EconomyPort.LiveEntry> potions() {
                return Map.of("AWKWARD_POTION", new EconomyPort.LiveEntry(2.5, 40, 0),
                              "LONG_POISON_POTION", new EconomyPort.LiveEntry(7.0, 12, 0));
            }
            @Override public Map<String, EconomyPort.LiveEntry> entities() {
                return Map.of("BOGGED_SPAWNER", new EconomyPort.LiveEntry(500.0, 3, 0),
                              "BREEZE_SPAWNER", new EconomyPort.LiveEntry(450.0, 2, 0));
            }
            @Override public Map<String, EconomyPort.LiveEntry> enchants() { return Map.of(); }
            @Override public Map<UUID, Double> balances() { return Map.of(); }
            @Override public boolean balancesReadable() { return false; }
        };
        var result = s.importDivinity(source, true, 100, T0);
        assertTrue(result.ok(), String.valueOf(result.refusal()));
        var entries = s.store().latest().entries();
        assertTrue(entries.containsKey("AWKWARD_POTION"));
        assertTrue(entries.containsKey("LONG_POISON_POTION"));
        assertTrue(entries.containsKey("BOGGED_SPAWNER"));
        assertTrue(entries.containsKey("BREEZE_SPAWNER"));
        assertEquals(2.5, s.bookQuote("AWKWARD_POTION"), EPS);
        assertEquals(500.0, s.bookQuote("BOGGED_SPAWNER"), EPS);
        // The plain spawner was NOT imported as a variant: only the two ALLOWED tokens exist.
        assertNull(s.bookQuote("SPAWNER"));
    }
}
