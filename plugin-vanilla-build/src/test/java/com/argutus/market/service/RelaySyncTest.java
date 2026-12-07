package com.argutus.market.service;

import com.argutus.market.economy.EconomyPort;
import com.argutus.market.event.FileEventLog;
import com.argutus.market.event.MarketEvent;
import com.argutus.market.event.nostr.LocalSigner;
import com.argutus.market.event.nostr.NostrEventLog;
import com.argutus.market.event.nostr.NostrEvents;
import com.argutus.market.event.nostr.NostrTransport;
import com.argutus.market.event.nostr.PriceFeed;
import com.argutus.market.store.SharedMarketStore;
import com.argutus.market.sync.RelaySyncEngine;
import com.argutus.market.sync.SyncCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Relay sync (§M16, 0.3.0): the signed receipt stream IS the
 * cross-server transport. Two instances sharing one market
 * identity replicate through an in-test fake relay — remote
 * price-book deltas apply, forged and foreign events are
 * rejected, replay is idempotent, an outage queues and later
 * flushes — and the privacy fence holds: balances ride ONLY
 * the operator's sync relays, never the public price feed.
 */
class RelaySyncTest {
    private static final long T0 = 1_700_000_000_000L;
    private static final UUID A = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @TempDir File root;

    /** The fake relay: an in-memory store with a down switch (outage simulation). Signatures on stored events are real. */
    static final class FakeRelay implements NostrTransport {
        final List<String> stored = new ArrayList<>();
        volatile boolean down = false;
        /** A misbehaving relay: returns events outside the requested author filter. The engine's own trust check is what must stop them. */
        volatile boolean promiscuous = false;
        @Override public boolean publish(String eventJson) {
            if (down) return false;
            stored.add(eventJson);
            return true;
        }
        @Override public List<String> fetch(int kind, List<String> authors, int limit) {
            if (down) return List.of();
            List<String> out = new ArrayList<>();
            for (String json : stored) {
                NostrEvents.SignedEvent e = NostrEvents.parse(json);
                if (e == null || e.kind() != kind) continue;
                if (!promiscuous && authors != null && !authors.isEmpty() && !authors.contains(e.pubkey())) continue;
                out.add(json);
            }
            return out;
        }
        @Override public List<String> fetchGiftWraps(String recipientPubkeyHex, int limit) {
            if (down) return List.of();
            List<String> out = new ArrayList<>();
            for (String json : stored) {
                NostrEvents.SignedEvent e = NostrEvents.parse(json);
                if (e == null || e.kind() != 1059) continue;
                boolean addressed = e.tags().stream().anyMatch(t -> t.size() >= 2 && t.get(0).equals("p") && t.get(1).equals(recipientPubkeyHex));
                if (addressed) out.add(json);
            }
            return out;
        }
    }

    private static LocalSigner fleetSigner() {
        byte[] key = new byte[32];
        key[31] = 7;
        return new LocalSigner(key, com.argutus.market.event.nostr.NostrSigner.Mode.OWN_KEY);
    }

    private record Instance(SharedMarketStore store, FileEventLog log, RelaySyncEngine engine, MarketService service) {}

    private Instance instance(String id, LocalSigner signer, FakeRelay relay) {
        File dir = new File(root, id);
        SharedMarketStore store = new SharedMarketStore(new File(dir, "store"));
        FileEventLog log = new FileEventLog(new File(dir, "events"), id, Logger.getLogger("sync"));
        RelaySyncEngine engine = new RelaySyncEngine(signer, relay, store, log::replay, id,
                () -> Set.of(signer.pubkeyHex()),
                SyncCursor.load(new File(dir, "cursor.txt")), new File(dir, "cursor.txt"),
                7, Logger.getLogger("sync"));
        engine.setStateName(() -> "MIRRORING");
        return new Instance(store, log, engine, null);
    }

    /** Instance A with a real service producing genuine events (snapshot + balance sweep) into its file log. */
    private Instance producingInstance(LocalSigner signer, FakeRelay relay) {
        File dir = new File(root, "inst-a");
        SharedMarketStore store = new SharedMarketStore(new File(dir, "store"));
        FileEventLog log = new FileEventLog(new File(dir, "events"), "inst-a", Logger.getLogger("sync"));
        FakeEconomyPort port = new FakeEconomyPort();
        port.table.put("DIAMOND", new EconomyPort.LiveEntry(42.5, 100, 0.5));
        MarketService service = new MarketService(store, port, MarketService.Settings.defaults(),
                Logger.getLogger("sync"), new MarketService.LifecycleHook() {
                    @Override public void onPromoted() {}
                    @Override public void onHandback() {}
                }, log);
        service.onStartup(T0);
        service.snapshotPass(100, T0 + 1);
        service.balanceSweepNow(() -> Map.of(A, 500.25), T0 + 2);
        RelaySyncEngine engine = new RelaySyncEngine(signer, relay, store, log::replay, "inst-a",
                () -> Set.of(signer.pubkeyHex()),
                SyncCursor.load(new File(dir, "cursor.txt")), new File(dir, "cursor.txt"),
                7, Logger.getLogger("sync"));
        engine.setStateName(() -> service.state().name());
        return new Instance(store, log, engine, service);
    }

    @Test
    void remotePriceBookAndBalancesApply() {
        FakeRelay relay = new FakeRelay();
        LocalSigner signer = fleetSigner();
        Instance a = producingInstance(signer, relay);
        Instance b = instance("inst-b", signer, relay);
        a.engine().tick(T0 + 10);
        var result = b.engine().tick(T0 + 11);
        assertTrue(result.applied() >= 2, "snapshot + balance events apply, got " + result);
        assertEquals(100, b.store().latest().day());
        assertEquals(42.5, b.store().latest().entries().get("DIAMOND").price());
        assertEquals(500.25, b.store().knownBalance(A), 1e-9, "balances replicate over the private sync relay");
    }

    @Test
    void replayIsIdempotent() {
        FakeRelay relay = new FakeRelay();
        LocalSigner signer = fleetSigner();
        Instance a = producingInstance(signer, relay);
        Instance b = instance("inst-b", signer, relay);
        a.engine().tick(T0 + 10);
        assertTrue(b.engine().tick(T0 + 11).applied() > 0);
        var second = b.engine().tick(T0 + 12);
        assertEquals(0, second.applied(), "a second pass over the same relay state applies nothing twice");
        assertEquals(500.25, b.store().knownBalance(A), 1e-9);
    }

    @Test
    void stateAnnouncementLandsInPeerStates() {
        FakeRelay relay = new FakeRelay();
        LocalSigner signer = fleetSigner();
        Instance a = producingInstance(signer, relay);
        Instance b = instance("inst-b", signer, relay);
        a.engine().tick(T0 + 10);
        b.engine().tick(T0 + 11);
        assertTrue(b.engine().peerStates().containsKey("inst-a"), b.engine().peerStates().toString());
        assertEquals("MIRRORING", b.engine().peerStates().get("inst-a").state());
    }

    @Test
    void forgedSignatureIsRejected() {
        FakeRelay relay = new FakeRelay();
        LocalSigner signer = fleetSigner();
        Instance a = producingInstance(signer, relay);
        Instance b = instance("inst-b", signer, relay);
        a.engine().tick(T0 + 10);
        b.engine().tick(T0 + 11);
        double before = b.store().knownBalance(A);
        // Corrupt one stored event's signature and republish it as a "new" event.
        String genuine = relay.stored.stream()
                .filter(j -> j.contains("BALANCE_SNAPSHOT")).findFirst().orElseThrow();
        String forged = genuine.replaceFirst("\"sig\":\"[0-9a-f]{4}", "\"sig\":\"ffff");
        assertFalse(forged.equals(genuine));
        relay.stored.add(forged);
        var result = b.engine().tick(T0 + 12);
        assertTrue(result.rejected() >= 1, "the forged event is rejected, got " + result);
        assertEquals(before, b.store().knownBalance(A), 1e-9, "a forged event changes nothing");
    }

    @Test
    void unknownNpubIsRejected() {
        FakeRelay relay = new FakeRelay();
        LocalSigner signer = fleetSigner();
        Instance b = instance("inst-b", signer, relay);
        // A validly-signed, chain-valid event from a key that is NOT the market identity and NOT trusted.
        File rogueDir = new File(root, "rogue");
        FileEventLog rogueLog = new FileEventLog(new File(rogueDir, "events"), "rogue", Logger.getLogger("sync"));
        MarketEvent rogueEvent = rogueLog.append(MarketEvent.PRICE_SNAPSHOT,
                Map.of("day", "999", "entries", ""), T0 + 20);
        byte[] otherKey = new byte[32];
        otherKey[31] = 9;
        LocalSigner rogue = new LocalSigner(otherKey, com.argutus.market.event.nostr.NostrSigner.Mode.OWN_KEY);
        assertTrue(NostrEventLog.publishEvent(rogue, relay, rogueEvent));
        // The engine asks relays only for trusted authors — so the rejection this test
        // exercises is the engine's own author check, against a relay that over-returns.
        relay.promiscuous = true;
        var result = b.engine().tick(T0 + 21);
        assertTrue(result.rejected() >= 1, "an unknown npub's event is rejected, got " + result);
        assertTrue(b.store().latest() == null || b.store().latest().day() != 999, "the rogue book never lands");
    }

    @Test
    void outageQueuesAndRecoveryFlushes() {
        FakeRelay relay = new FakeRelay();
        LocalSigner signer = fleetSigner();
        Instance a = producingInstance(signer, relay);
        Instance b = instance("inst-b", signer, relay);
        relay.down = true;
        var whileDown = a.engine().tick(T0 + 10);
        assertEquals(0, whileDown.published(), "nothing publishes into a down relay — it queues in the local log");
        assertEquals(0, b.engine().tick(T0 + 11).applied());
        relay.down = false;
        var flushed = a.engine().tick(T0 + 12);
        assertTrue(flushed.published() >= 2, "the queue flushes on recovery, got " + flushed);
        assertTrue(b.engine().tick(T0 + 13).applied() >= 2);
        assertEquals(42.5, b.store().latest().entries().get("DIAMOND").price());
    }

    @Test
    void noBalanceDataEverReachesThePublicFeed() {
        FakeRelay syncRelay = new FakeRelay();
        FakeRelay feedRelay = new FakeRelay();
        LocalSigner signer = fleetSigner();
        Instance a = producingInstance(signer, relayOf(syncRelay));
        a.engine().tick(T0 + 10);
        // The sync relay DOES carry the balance event — it is the operator's private relay, and that is the design.
        assertTrue(syncRelay.stored.stream().anyMatch(j -> j.contains("BALANCE_SNAPSHOT")),
                "balance replication rides the private sync relay");
        // The public feed: profile + price book only.
        PriceFeed feed = new PriceFeed(signer, feedRelay, true, 0, 0, Logger.getLogger("sync"));
        feed.publishProfile();
        boolean published = feed.maybePublish(List.of(
                new PriceFeed.Quote("DIAMOND", 42.5, 100, 42.5, 42.5, 0.5)), "MIRRORING", 100, T0 + 20);
        assertTrue(published);
        assertFalse(feedRelay.stored.isEmpty());
        for (String json : feedRelay.stored) {
            assertFalse(json.contains("BALANCE_SNAPSHOT"), "no balance events on the public feed");
            assertFalse(json.contains(A.toString()), "no player UUIDs on the public feed");
            assertFalse(json.contains("500.25"), "no balance amounts on the public feed");
            NostrEvents.SignedEvent e = NostrEvents.parse(json);
            assertTrue(e.kind() == 0 || (e.kind() == NostrEvents.KIND_APP_DATA && json.contains("price-book")),
                    "the feed carries only its profile and its price book, got kind " + e.kind());
        }
    }

    private static FakeRelay relayOf(FakeRelay relay) { return relay; }
}
