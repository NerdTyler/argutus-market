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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Standalone mode (§M16, 0.3.0): the market IS the economy
 * from boot — no Divinity reads on any tick, no 24h wait, no
 * promotion path — and the one-time import is the ONLY
 * Divinity read left, fenced so it cannot silently overwrite
 * a book that already holds player money.
 */
class StandaloneModeTest {
    private static final long T0 = 1_700_000_000_000L;
    private static final UUID A = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @TempDir File root;

    /** A Divinity source that counts every read — the zero-reads proof's instrument. */
    private static final class CountingSource implements DivinityDataSource {
        final AtomicInteger reads = new AtomicInteger();
        @Override public Map<String, EconomyPort.LiveEntry> materials() {
            reads.incrementAndGet();
            return Map.of("DIAMOND", new EconomyPort.LiveEntry(42.5, 100, 0.5),
                    "OAK_LOG", new EconomyPort.LiveEntry(1.25, 1000, 0.5));
        }
        @Override public Map<String, EconomyPort.LiveEntry> enchants() {
            reads.incrementAndGet();
            return Map.of("enchant:sharpness", new EconomyPort.LiveEntry(120.0, 40, 0.8));
        }
        @Override public Map<UUID, Double> balances() {
            reads.incrementAndGet();
            return Map.of(A, 500.25);
        }
        @Override public boolean balancesReadable() { reads.incrementAndGet(); return true; }
    }

    private static final class Hook implements MarketService.LifecycleHook {
        final AtomicBoolean promoted = new AtomicBoolean();
        @Override public void onPromoted() { promoted.set(true); }
        @Override public void onHandback() {}
    }

    private MarketService standalone(SharedMarketStore store, Hook hook) {
        MarketService s = new MarketService(store, new StandaloneEconomyPort(store),
                MarketService.Settings.defaults(), Logger.getLogger("standalone"), hook);
        s.setStandaloneMode(true);
        return s;
    }

    @Test
    void bootIsPromotedImmediatelyAndStays() {
        SharedMarketStore store = new SharedMarketStore(new File(root, "s1"));
        Hook hook = new Hook();
        MarketService s = standalone(store, hook);
        s.onStartup(T0);
        assertEquals(MarketService.State.PROMOTED, s.state());
        assertTrue(hook.promoted.get(), "the host's provider registration hook fires at boot in standalone");
        s.evaluate(T0 + 86_400_000L);
        assertEquals(MarketService.State.PROMOTED, s.state(), "no lifecycle drift in standalone — the market is the economy, permanently");
    }

    @Test
    void importSeedsPricesBalancesAndLiveAccountsWithFidelity() {
        SharedMarketStore store = new SharedMarketStore(new File(root, "s2"));
        MarketService s = standalone(store, new Hook());
        s.onStartup(T0);
        var res = s.importDivinity(new CountingSource(), false, 100, T0 + 1);
        assertTrue(res.ok(), res.refusal());
        assertEquals(2, res.priceEntries());
        assertEquals(1, res.enchantEntries());
        assertEquals(1, res.balances());
        assertTrue(res.balancesRead());
        // Import fidelity: the seeded book quote EQUALS Divinity's table quote for the same item.
        assertEquals(42.5, s.bookQuote("DIAMOND"));
        assertEquals(1.25, s.bookQuote("OAK_LOG"));
        // The enchant basis is Divinity's table price — the export and the reference book both stand on it.
        assertEquals(120.0, store.referenceBasis("enchant:sharpness"));
        // Balances to the cent, and live at once: Argutus owns the money from the import on.
        assertEquals(500.25, store.liveBalance(A), 1e-9);
    }

    @Test
    void zeroDivinityReadsAfterTheOneImport() {
        SharedMarketStore store = new SharedMarketStore(new File(root, "s3"));
        MarketService s = standalone(store, new Hook());
        s.onStartup(T0);
        CountingSource source = new CountingSource();
        assertTrue(s.importDivinity(source, false, 100, T0 + 1).ok());
        int readsAtImport = source.reads.get();
        assertTrue(readsAtImport > 0, "the import itself reads — exactly once, deliberately");
        // Every periodic path and a real trade: none of them may touch the Divinity source (or any Divinity-shaped read).
        s.evaluate(T0 + 2);
        s.snapshotPass(101, T0 + 3);
        s.balanceSweepTick(() -> Map.of(A, 999.0), T0 + 4);
        s.settleSweep(101, T0 + 5, id -> "A");
        var trade = s.executeSellMoney(A, "A", "DIAMOND", 2, 101, T0 + 6);
        assertTrue(trade.ok(), "standalone trades run on the Argutus book: " + trade);
        s.gateError(101);
        assertEquals(readsAtImport, source.reads.get(), "no Divinity reads after the import — standalone means standalone");
        // And the balance sweep did NOT overwrite Argutus-owned money with the sweep's stale view:
        assertTrue(store.liveBalance(A) > 500.25, "the trade paid into the live account and no sweep clobbered it: " + store.liveBalance(A));
    }

    @Test
    void importRefusesOverANonEmptyBookUnlessForced() {
        SharedMarketStore store = new SharedMarketStore(new File(root, "s4"));
        MarketService s = standalone(store, new Hook());
        s.onStartup(T0);
        CountingSource source = new CountingSource();
        assertTrue(s.importDivinity(source, false, 100, T0 + 1).ok());
        var refused = s.importDivinity(source, false, 100, T0 + 2);
        assertFalse(refused.ok());
        assertTrue(refused.refusal().contains("force"), refused.refusal());
        var forced = s.importDivinity(source, true, 100, T0 + 3);
        assertTrue(forced.ok(), forced.refusal());
    }

    @Test
    void handbackRefusesInStandalone() {
        SharedMarketStore store = new SharedMarketStore(new File(root, "s5"));
        MarketService s = standalone(store, new Hook());
        s.onStartup(T0);
        var res = s.handback(T0 + 1);
        assertFalse(res.ok());
        assertEquals(MarketService.State.PROMOTED, s.state(), "there is nothing to hand back to — standalone is the end state");
    }

    @Test
    void providerBlockedRefusesMoneyActs() {
        SharedMarketStore store = new SharedMarketStore(new File(root, "s6"));
        MarketService s = standalone(store, new Hook());
        s.setProviderBlocked("Argutus Market is in standalone mode but OtherEcon is registered as the Vault economy, and market.take-over-economy is not set — this market is read-only until the operator resolves the conflict.");
        s.onStartup(T0);
        assertTrue(s.providerBlocked());
        var trade = s.executeSellMoney(A, "A", "DIAMOND", 1, 100, T0 + 1);
        assertFalse(trade.ok(), "a provider-blocked market refuses money acts");
        assertTrue(trade.refusal() != null && trade.refusal().contains("OtherEcon"), String.valueOf(trade.refusal()));
    }

    @Test
    void legacyBootStillMirrors() {
        SharedMarketStore store = new SharedMarketStore(new File(root, "s7"));
        FakeEconomyPort port = new FakeEconomyPort();
        MarketService s = new MarketService(store, port, MarketService.Settings.defaults(),
                Logger.getLogger("legacy"), new Hook());
        s.onStartup(T0);
        assertEquals(MarketService.State.MIRRORING, s.state(), "legacy-mirror keeps the 0.2.0 lifecycle untouched");
    }
}
