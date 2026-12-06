package com.argutus.market.service;

import com.argutus.market.economy.EconomyPort;
import com.argutus.market.store.SharedMarketStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * THE 0.1.2 SNAPSHOT DIAGNOSTICS FIX, pinned. On Tyler's hybrid
 * server DivinityEconomy is UP but its materials.yml carries no
 * PRICE fields (Divinity-on-Mohist behaviour) — 0.1.1 called that
 * "DivinityEconomy unreachable" every minute, forever, while the
 * shared book (snapshotted by the sister instance) was fine.
 * The pass must now: distinguish ABSENT from UP-BUT-PRICELESS,
 * log each condition ONCE (on entry, and on recovery), stay
 * MIRRORING while the shared book stands, and see the sister
 * instance's snapshot through the shared store.
 */
class SnapshotDiagnosticsTest {
    private static final long T0 = 1_700_000_000_000L;

    @TempDir File dir;

    private static final class Capture extends Handler {
        final List<String> lines = new ArrayList<>();
        @Override public void publish(LogRecord r) { lines.add(r.getMessage()); }
        @Override public void flush() {}
        @Override public void close() {}
        long count(String needle) { return lines.stream().filter(l -> l.contains(needle)).count(); }
    }

    private static final class Hook implements MarketService.LifecycleHook {
        @Override public void onPromoted() {}
        @Override public void onHandback() {}
    }

    private Logger logger(Capture cap) {
        Logger l = Logger.getLogger("snapdiag-" + System.nanoTime());
        l.setUseParentHandlers(false);
        l.setLevel(Level.ALL);
        cap.setLevel(Level.ALL);
        l.addHandler(cap);
        return l;
    }

    private MarketService service(SharedMarketStore store, FakeEconomyPort port, Logger log) {
        return new MarketService(store, port, MarketService.Settings.defaults(), log, new Hook());
    }

    /** A sister instance over the same shared directory records a snapshot and saves — the cross-server book (§M8). */
    private void sisterSnapshots(long day) {
        SharedMarketStore sister = new SharedMarketStore(dir);
        sister.recordSnapshot(day, Map.of("OAK_LOG",
                new SharedMarketStore.PricePoint(1.0, 100, 0.5)), 7);
        sister.save();
    }

    @Test
    void upButPricelessLogsOnceHonestlyAndNeverSaysUnreachable() {
        sisterSnapshots(99); // the shared book holds YESTERDAY's snapshot; today has none yet
        FakeEconomyPort port = new FakeEconomyPort(); // live, table empty — the hybrid condition
        Capture cap = new Capture();
        MarketService s = service(new SharedMarketStore(dir), port, logger(cap));
        s.onStartup(T0);
        assertEquals(MarketService.State.MIRRORING, s.state());

        for (int i = 0; i < 5; i++) assertFalse(s.snapshotPass(100, T0 + i * 60_000L));

        assertEquals(1, cap.count("carries no priced entries"),
                "the empty-table condition is logged once, not every cycle: " + cap.lines);
        assertEquals(0, cap.count("unreachable"),
                "Divinity is UP — 'unreachable' would be a lie: " + cap.lines);
        assertTrue(cap.lines.stream().anyMatch(l -> l.contains("the shared book stands") && l.contains("day 99")),
                "the line names the shared book it is standing on: " + cap.lines);
        assertEquals(MarketService.State.MIRRORING, s.state(), "state stays MIRRORING — the book is fine");
        assertNotNull(s.bookQuote("OAK_LOG"), "the sister instance's snapshot still prices the book");
    }

    @Test
    void sisterSnapshotForTodaySatisfiesThePassSilently() {
        sisterSnapshots(100);
        FakeEconomyPort port = new FakeEconomyPort(); // live, priceless — nothing local to give
        Capture cap = new Capture();
        MarketService s = service(new SharedMarketStore(dir), port, logger(cap));
        s.onStartup(T0);

        for (int i = 0; i < 3; i++) assertFalse(s.snapshotPass(100, T0 + i * 60_000L));
        assertEquals(0, cap.count("price book"),
                "today's shared snapshot already stands — the pass has nothing to say: " + cap.lines);
        assertEquals(MarketService.State.MIRRORING, s.state());
    }

    @Test
    void unreachableLogsOnceAndRecoveryIsAnnouncedOnce() {
        FakeEconomyPort port = new FakeEconomyPort();
        port.table.put("OAK_LOG", new EconomyPort.LiveEntry(1.0, 1000, 0));
        Capture cap = new Capture();
        MarketService s = service(new SharedMarketStore(dir), port, logger(cap));
        s.onStartup(T0);
        assertTrue(s.snapshotPass(100, T0)); // baseline: snapshots flowing

        port.live = false; // Divinity vanishes mid-day (evaluate() would flip state; the pass must still diagnose honestly)
        for (int i = 0; i < 3; i++) assertFalse(s.snapshotPass(101, T0 + 60_000L + i));
        assertEquals(1, cap.count("unreachable"), "one line on entering the condition: " + cap.lines);
        assertEquals(0, cap.count("carries no priced entries"));

        port.live = true; // Divinity returns, prices intact
        assertTrue(s.snapshotPass(101, T0 + 120_000L));
        assertEquals(1, cap.count("snapshots resumed"), "recovery is announced exactly once: " + cap.lines);
        assertTrue(s.snapshotPass(102, T0 + 180_000L));
        assertEquals(1, cap.count("snapshots resumed"), "steady state does not re-announce recovery: " + cap.lines);
    }

    @Test
    void pricelessThenPricedRecoversWithOneAnnouncement() {
        FakeEconomyPort port = new FakeEconomyPort(); // live, empty table
        Capture cap = new Capture();
        MarketService s = service(new SharedMarketStore(dir), port, logger(cap));
        s.onStartup(T0);

        assertFalse(s.snapshotPass(100, T0));
        assertFalse(s.snapshotPass(100, T0 + 60_000L));
        assertEquals(1, cap.count("carries no priced entries"));

        port.table.put("OAK_LOG", new EconomyPort.LiveEntry(2.0, 500, 0.5)); // Divinity's file gains prices
        assertTrue(s.snapshotPass(100, T0 + 120_000L));
        assertEquals(1, cap.count("snapshots resumed"));
        assertEquals(1, cap.count("snapshotted 1 DivinityEconomy prices"));
    }
}
