package com.argutus.market.event.nostr;

import com.argutus.market.event.EventChain;
import com.argutus.market.event.EventLogPort;
import com.argutus.market.event.MarketEvent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 */
public final class NostrEventLog implements EventLogPort {

    private final NostrSigner signer;
    private final String pubkeyHex;
    private final NostrTransport transport;
    private final String instanceId;
    private final Set<String> trustedPubkeys;
    private final Logger logger;
    private long nextSeq = 1;
    private String lastId = MarketEvent.GENESIS;
    private boolean resumed;

    public NostrEventLog(NostrSigner signer, NostrTransport transport, String instanceId,
                         Set<String> trustedPubkeys, Logger logger) {
        this.signer = signer;
        this.pubkeyHex = signer.pubkeyHex();
        this.transport = transport;
        this.instanceId = instanceId;
        this.trustedPubkeys = trustedPubkeys == null ? Set.of() : Set.copyOf(trustedPubkeys);
        this.logger = logger;
    }

    public String pubkeyHex() { return pubkeyHex; }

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

    @Override
    public synchronized MarketEvent append(String type, Map<String, String> data, long timestampMillis) {
        try {
            resumeIfNeeded();
            MarketEvent e = MarketEvent.create(nextSeq, instanceId, timestampMillis, type, data, lastId);
            List<List<String>> tags = List.of(
                    List.of("d", e.id()),
                    List.of("t", "argutus-market"));
            long createdAt = timestampMillis > 0 ? timestampMillis / 1000 : System.currentTimeMillis() / 1000;
            NostrEvents.SignedEvent signed = signer.signEvent(createdAt, NostrEvents.KIND_APP_DATA, tags, e.toJson());
            boolean accepted = transport.publish(signed.toJson());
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
