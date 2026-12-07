package com.argutus.market.event.nostr;

import com.argutus.market.event.EventChain;
import com.argutus.market.event.EventLogPort;
import com.argutus.market.event.MarketEvent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/**
 * The Nostr receipt log (SPEC §M9): the same hash-chained
 * MarketEvents as the file log, each published as a signed
 * kind-30078 event (NIP-78 application-specific data) whose
 * content is the event payload and whose d-tag is the event's
 * chain id (unique per event — nothing replaces anything).
 *
 * Receipts sign with THE market identity (§M10 — one identity
 * for the feed, the profile, and the receipts; whichever mode
 * the operator chose). Events go ONLY to the relays the host
 * configured; with no relays the implementation is absent (the
 * file log still runs beside it). Replay fetches the kind from
 * the relays, verifies every signature and id, and keeps only
 * trusted authors when a trust set is configured (otherwise
 * only the market identity's own key).
 *
 * PRIVACY: these are FULL economic receipts — balances, trades,
 * settlements. They belong on the owner's relays and nowhere
 * else. The public price feed (§M10) is a different stream with
 * different content rules and a different key.
 *
 * THREADING (0.1.2): the transport BLOCKS (WebSocket round
 * trips with timeouts), and append() is called from the server
 * thread (commands, the sync tick) — so the whole resume +
 * sign + publish body runs on the DISPATCH executor, never on
 * the caller. The host passes its plugin-owned async executor;
 * the chain is assigned inside the dispatched task, serialized
 * on this instance, so submission order IS chain order even
 * though the caller never waits. With an async executor,
 * append() therefore returns null (the event exists once the
 * task runs; the file log beside this one returns its own event
 * synchronously, and no caller depends on this leg's return).
 * The no-executor constructor runs the body on the caller —
 * for tests and embeddings only; production wiring always
 * passes the executor.
 */
public final class NostrEventLog implements EventLogPort {

    private final NostrSigner signer;
    private final String pubkeyHex;
    private final NostrTransport transport;
    private final String instanceId;
    private final Set<String> trustedPubkeys;
    private final Logger logger;
    private final Executor dispatch;
    private long nextSeq = 1;
    private String lastId = MarketEvent.GENESIS;
    private boolean resumed;

    public NostrEventLog(NostrSigner signer, NostrTransport transport, String instanceId,
                         Set<String> trustedPubkeys, Logger logger) {
        this(signer, transport, instanceId, trustedPubkeys, logger, Runnable::run);
    }

    public NostrEventLog(NostrSigner signer, NostrTransport transport, String instanceId,
                         Set<String> trustedPubkeys, Logger logger, Executor dispatch) {
        this.signer = signer;
        this.pubkeyHex = signer.pubkeyHex();
        this.transport = transport;
        this.instanceId = instanceId;
        this.trustedPubkeys = trustedPubkeys == null ? Set.of() : Set.copyOf(trustedPubkeys);
        this.logger = logger;
        this.dispatch = dispatch == null ? Runnable::run : dispatch;
    }

    public String pubkeyHex() { return pubkeyHex; }

    /**
     * Sign + publish ONE already-chained MarketEvent (the relay
     * sync engine's outbox flush, §M16, reuses the receipt
     * publication exactly — same kind, same tags, same content —
     * so a flushed receipt is indistinguishable from a directly
     * published one, and relays/consumers dedupe by event id).
     * True when at least one relay accepted it. Never throws.
     */
    public static boolean publishEvent(NostrSigner signer, NostrTransport transport, MarketEvent e) {
        List<List<String>> tags = List.of(
                List.of("d", e.id()),
                List.of("t", "argutus-market"));
        long createdAt = e.timestampMillis() > 0 ? e.timestampMillis() / 1000 : System.currentTimeMillis() / 1000;
        NostrEvents.SignedEvent signed = signer.signEvent(createdAt, NostrEvents.KIND_APP_DATA, tags, e.toJson());
        return transport.publish(signed.toJson());
    }

    /** Continue this instance's chain from what the relays already hold (lazy, once, best-effort). */
    private void resumeIfNeeded() {
        if (resumed) return;
        resumed = true;
        for (MarketEvent e : replay()) {
            if (e.instanceId().equals(instanceId) && e.seq() >= nextSeq) {
                nextSeq = e.seq() + 1;
                lastId = e.id();
            }
        }
    }

    /**
     * Queue one receipt for publication. The caller NEVER touches
     * the transport: resume, chain assignment, signing, and the
     * blocking publish all happen inside the dispatched task.
     */
    @Override
    public MarketEvent append(String type, Map<String, String> data, long timestampMillis) {
        AtomicReference<MarketEvent> done = new AtomicReference<>();
        try {
            dispatch.execute(() -> done.set(appendNow(type, data, timestampMillis)));
        } catch (RuntimeException rejected) {
            // Executor gone (shutdown race): the act stands; this receipt is missing — the file log still has it.
            logger.warning("ArgutusMarket nostr receipts: dispatch refused an event (" + type + ") — the act stands; its receipt is missing.");
            return null;
        }
        return done.get();
    }

    private synchronized MarketEvent appendNow(String type, Map<String, String> data, long timestampMillis) {
        try {
            resumeIfNeeded();
            MarketEvent e = MarketEvent.create(nextSeq, instanceId, timestampMillis, type, data, lastId);
            boolean accepted = publishEvent(signer, transport, e);
            if (!accepted) {
                logger.warning("ArgutusMarket nostr receipts: no configured relay accepted event " + e.id()
                        + " (" + type + ") — the act stands; this receipt exists only in the file log.");
            }
            nextSeq++;
            lastId = e.id();
            return e;
        } catch (RuntimeException ex) {
            logger.warning("ArgutusMarket nostr receipts: append failed (" + ex.getMessage() + ") — the act stands; its receipt is missing.");
            return null;
        }
    }

    @Override
    public List<MarketEvent> replay() {
        List<String> authors = trustedPubkeys.isEmpty() ? List.of(pubkeyHex) : new ArrayList<>(trustedPubkeys);
        List<String> raw = transport.fetch(NostrEvents.KIND_APP_DATA, authors, 10_000);
        Map<String, MarketEvent> byId = new LinkedHashMap<>();
        for (String json : raw) {
            try {
                NostrEvents.SignedEvent e = NostrEvents.parse(json);
                if (e == null || e.kind() != NostrEvents.KIND_APP_DATA) continue;
                if (!NostrEvents.verify(e)) continue;                       // forged or torn: not evidence
                if (!authors.contains(e.pubkey())) continue;                // untrusted author
                MarketEvent me = MarketEvent.fromJson(e.content());
                if (me.idValid()) byId.putIfAbsent(me.id(), me);
            } catch (RuntimeException ignored) {}
        }
        return EventChain.replayOrder(new ArrayList<>(byId.values()));
    }

    @Override public String instanceId() { return instanceId; }
}
