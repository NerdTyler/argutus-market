package com.argutus.market.service;

import com.argutus.market.economy.EconomyPort;
import com.argutus.market.event.CompositeEventLog;
import com.argutus.market.event.EventLogPort;
import com.argutus.market.event.FileEventLog;
import com.argutus.market.event.MarketEvent;
import com.argutus.market.event.nostr.NostrEventLog;
import com.argutus.market.event.nostr.NostrEvents;
import com.argutus.market.event.nostr.NostrTransport;
import com.argutus.market.store.SharedMarketStore;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * THE REBUILD DRILL (§M9): build a store through the service
 * API — snapshot, balance sweep, outage trades, settle, a
 * second death, promotion, a promoted-era trade — then BURN it
 * and rebuild from the event stream alone. The rebuilt books
 * must match the originals exactly (balances, ledger, price
 * book, promotion flag), through BOTH receipt implementations:
 * the file log, and the Nostr log against an in-test fake relay
 * with real Schnorr signatures.
 */
class MarketRebuildDrillTest {
    private static final long T0 = 1_700_000_000_000L;
    private static final UUID A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID B = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @TempDir File root;

    /** An in-memory fake relay: stores published event JSON, serves fetches. The signatures on them are real. */
    private static final class FakeRelay implements NostrTransport {
        final List<String> stored = new ArrayList<>();
        @Override public boolean publish(String eventJson) { stored.add(eventJson); return true; }
        @Override public List<String> fetch(int kind, List<String> authors, int limit) {
            List<String> out = new ArrayList<>();
            for (String json : stored) {
                NostrEvents.SignedEvent e = NostrEvents.parse(json);
                if (e == null || e.kind() != kind) continue;
                if (authors != null && !authors.isEmpty() && !authors.contains(e.pubkey())) continue;
                out.add(json);
            }
            return out;
        }
    }

    private record Run(SharedMarketStore live, List<MarketEvent> stream) {}

    /** The scripted history, run against a service wired to the given event log. */
    private Run script(File sharedDir, EventLogPort events) {
        FakeEconomyPort port = new FakeEconomyPort();
        port.table.put("OAK_LOG", new EconomyPort.LiveEntry(1.0, 1000, 0));
        port.table.put("COBBLESTONE", new EconomyPort.LiveEntry(0.5, 5000, 0));
        SharedMarketStore store = new SharedMarketStore(sharedDir);
        MarketService s = new MarketService(store, port, MarketService.Settings.defaults(),
                Logger.getLogger("drill"), new MarketService.LifecycleHook() {
                    @Override public void onPromoted() {}
                    @Override public void onHandback() {}
                }, events);
        s.onStartup(T0);
        s.snapshotPass(100, T0 + 1);                                          // the price book is born
        s.balanceSweepNow(() -> Map.of(A, 500.0, B, 200.0), T0 + 2);          // the balance book
        port.live = false;
        s.evaluate(T0 + 3);                                                   // OUTAGE
        s.gateError(101);
        s.executeSellMoney(A, "A", "OAK_LOG", 100, 101, T0 + 4);              // A ledger +100
        s.executeBuy(A, "A", "OAK_LOG", 40, 101, T0 + 5);                     // A ledger −40 → 60
        s.executeSellMoney(B, "B", "COBBLESTONE", 50, 101, T0 + 6);           // B ledger +25
        port.live = true;
        s.evaluate(T0 + 7);                                                   // back: settle exactly once
        s.settleSweep(102, T0 + 8, id -> id.equals(A) ? "A" : "B");
        port.live = false;
        s.evaluate(T0 + 9);                                                   // dies again…
        s.evaluate(T0 + 9 + MarketService.Settings.defaults().promotionThresholdMillis()); // …forever: PROMOTION
        // Promoted-era trade: the port now answers as the promoted book would (Vault resolves to us).
        port.live = true;
        port.balances.put(A, store.liveBalance(A));
        var out = s.executeSellMoney(A, "A", "OAK_LOG", 10, 103, T0 + 10 + MarketService.Settings.defaults().promotionThresholdMillis());
        assertTrue(out.ok());
        store.setLiveBalance(A, port.balance(A)); // what PromotedEconomy does with that Vault deposit in production
        return new Run(store, events.replay());
    }

    @Test
    void rebuildFromTheFileLogReproducesTheBooks() {
        File shared = new File(root, "shared-file");
        FileEventLog log = new FileEventLog(new File(shared, "events"), "drill", Logger.getLogger("drill"));
        Run run = script(shared, log);
        assertTrue(run.stream().size() >= 8, "the script must leave a real stream, got " + run.stream().size());
        MarketRebuild.Report report = MarketRebuild.rebuild(run.stream(), new File(root, "candidate-file"),
                Map.of(), 1.0, 7);
        assertTrue(report.chain().ok(), "chain: " + report.chain().problem());
        List<String> diffs = MarketRebuild.diff(run.live(), report.candidate());
        assertEquals(List.of(), diffs, "the rebuilt books must match the originals exactly");
        assertTrue(report.candidate().promoted());
        assertEquals(run.live().liveBalance(A), report.candidate().liveBalance(A), 1e-9);
    }

    @Test
    void rebuildFromTheNostrLogReproducesTheBooks() {
        File shared = new File(root, "shared-nostr");
        FakeRelay relay = new FakeRelay();
        byte[] key = new byte[32];
        key[31] = 7;
        NostrEventLog nostr = new NostrEventLog(new com.argutus.market.event.nostr.LocalSigner(key, com.argutus.market.event.nostr.NostrSigner.Mode.OWN_KEY), relay, "drill", Set.of(), Logger.getLogger("drill"));
        FileEventLog file = new FileEventLog(new File(shared, "events"), "drill", Logger.getLogger("drill"));
        Run run = script(shared, new CompositeEventLog(List.of(file, nostr)));
        assertTrue(relay.stored.size() >= 8, "receipts must actually reach the relay, got " + relay.stored.size());
        // Rebuild from the NOSTR stream alone (fresh log object, as a cold admin tool would).
        NostrEventLog cold = new NostrEventLog(new com.argutus.market.event.nostr.LocalSigner(key, com.argutus.market.event.nostr.NostrSigner.Mode.OWN_KEY), relay, "drill", Set.of(), Logger.getLogger("drill"));
        List<MarketEvent> stream = cold.replay();
        assertEquals(run.stream().size(), stream.size());
        MarketRebuild.Report report = MarketRebuild.rebuild(stream, new File(root, "candidate-nostr"),
                Map.of(), 1.0, 7);
        assertTrue(report.chain().ok(), "chain: " + report.chain().problem());
        assertEquals(List.of(), MarketRebuild.diff(run.live(), report.candidate()));
    }
}
