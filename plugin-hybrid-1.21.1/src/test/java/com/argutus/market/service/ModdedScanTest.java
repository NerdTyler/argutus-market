package com.argutus.market.service;

import com.argutus.market.event.EventLogPort;
import com.argutus.market.event.MarketEvent;
import com.argutus.market.store.SharedMarketStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §M21: the modded-item registry scan at the service seam —
 * missing modded keys are seeded at the seed price and price
 * immediately, priced/banned keys are untouched, a second run
 * adds nothing, the one MODDED_SCAN event replays the seeds
 * into a fresh store exactly, and the seeds survive a save/load
 * round trip (they are book entries, not host state).
 */
class ModdedScanTest {
    private static final double EPS = 1e-9;
    private static final long T0 = 1_700_000_000_000L;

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

    private MarketService service(SharedMarketStore store, CaptureLog log) {
        return new MarketService(store, new FakeEconomyPort(), MarketService.Settings.defaults(),
                Logger.getLogger("test"), new Hook(), log);
    }

    @Test
    void scanSeedsMissingModdedKeysAtTheSeedPrice() {
        SharedMarketStore store = new SharedMarketStore(dir);
        CaptureLog log = new CaptureLog();
        MarketService s = service(store, log);

        var res = s.scanModdedItems("TEST", List.of(
                "minecraft:dirt", "minecraft:stone",           // vanilla: never the scan's business
                "create:cogwheel", "mekanism:ingot_osmium"),   // the mod list
                2.5, T0);

        assertEquals(2, res.added());
        assertEquals(List.of("create:cogwheel", "mekanism:ingot_osmium"), res.addedKeys());
        assertEquals(2.5, res.seedPrice(), EPS);
        // The seeds are real book entries: priced at the seed, in the tradeable list.
        assertEquals(2.5, store.referencePrice("create:cogwheel"), EPS);
        assertEquals(2.5, store.referencePrice("mekanism:ingot_osmium"), EPS);
        assertTrue(store.tradeableKeys().contains("create:cogwheel"));
        assertEquals(2.5, s.bookQuote("create:cogwheel"), EPS);
        // Exactly one event, carrying the replay payload.
        assertEquals(1, log.events.size());
        MarketEvent e = log.events.get(0);
        assertEquals(MarketEvent.MODDED_SCAN, e.type());
        assertEquals("TEST", e.data().get("actor"));
        assertEquals("2", e.data().get("added"));
        assertEquals("2.5", e.data().get("seed"));
    }

    @Test
    void scanIsIdempotentAndNeverOverwrites() {
        SharedMarketStore store = new SharedMarketStore(dir);
        store.setReferenceBasis(Map.of("create:cogwheel", 9.0), 1.0); // an operator table price stands
        CaptureLog log = new CaptureLog();
        MarketService s = service(store, log);

        var first = s.scanModdedItems("TEST", List.of("create:cogwheel", "create:gear"), 1.0, T0);
        assertEquals(List.of("create:gear"), first.addedKeys()); // cogwheel was already priced — skipped
        assertEquals(9.0, store.referencePrice("create:cogwheel"), EPS);

        var second = s.scanModdedItems("TEST", List.of("create:cogwheel", "create:gear"), 5.0, T0 + 1);
        assertEquals(0, second.added());
        assertEquals(1.0, store.scannedBasis().get("create:gear"), EPS); // the first seed stands at its own price
        assertEquals(1, log.events.size()); // a no-op run writes no event
    }

    @Test
    void scanRespectsTheBanSet() {
        SharedMarketStore store = new SharedMarketStore(dir);
        store.setBanned("evilmod:doomsday_device", true);
        CaptureLog log = new CaptureLog();
        MarketService s = service(store, log);

        var res = s.scanModdedItems("TEST", List.of("evilmod:doomsday_device", "evilmod:trinket"), 1.0, T0);
        assertEquals(List.of("evilmod:trinket"), res.addedKeys());
        assertNull(store.scannedBasis().get("evilmod:doomsday_device"));
    }

    @Test
    void scanOnAVanillaRegistryAddsNothingAndWritesNoEvent() {
        SharedMarketStore store = new SharedMarketStore(dir);
        CaptureLog log = new CaptureLog();
        MarketService s = service(store, log);

        var res = s.scanModdedItems("STARTUP", List.of("minecraft:dirt", "minecraft:potion", "minecraft:spawner"), 1.0, T0);
        assertEquals(0, res.added());
        assertTrue(log.events.isEmpty());
        assertTrue(store.scannedBasis().isEmpty());
    }

    @Test
    void theScanEventReplaysTheSeedsExactly() {
        SharedMarketStore live = new SharedMarketStore(new File(dir, "live"));
        CaptureLog log = new CaptureLog();
        MarketService s = service(live, log);
        s.scanModdedItems("STARTUP", List.of("create:cogwheel", "mekanism:ingot_osmium"), 3.0, T0);
        assertEquals(1, log.events.size());

        SharedMarketStore candidate = new SharedMarketStore(new File(dir, "candidate"));
        MarketRebuild.applyEvent(candidate, log.events.get(0), 7);
        assertEquals(live.scannedBasis(), candidate.scannedBasis());
        assertEquals(3.0, candidate.referencePrice("create:cogwheel"), EPS);
        assertNotNull(candidate.referencePrice("mekanism:ingot_osmium"));
    }

    @Test
    void seedsSurviveASaveLoadRoundTrip() {
        SharedMarketStore store = new SharedMarketStore(dir);
        CaptureLog log = new CaptureLog();
        MarketService s = service(store, log);
        s.scanModdedItems("TEST", List.of("create:cogwheel"), 4.0, T0);

        SharedMarketStore reloaded = new SharedMarketStore(dir);
        reloaded.load();
        assertEquals(4.0, reloaded.scannedBasis().get("create:cogwheel"), EPS);
        assertEquals(4.0, reloaded.referencePrice("create:cogwheel"), EPS);
        assertTrue(reloaded.tradeableKeys().contains("create:cogwheel"));
    }
}
