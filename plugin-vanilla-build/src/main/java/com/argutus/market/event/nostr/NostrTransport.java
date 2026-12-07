package com.argutus.market.event.nostr;

import java.util.ArrayList;
import java.util.List;

/**
 * The relay transport seam (SPEC §M9/§M10): publish one signed
 * event; fetch stored events by kind/authors. The production
 * implementation speaks WebSocket to the configured relays;
 * tests substitute an in-memory fake relay. NOTHING is ever
 * published anywhere except the relays the host configured
 * (receipts) or the public feed's relay list (prices only).
 */
public interface NostrTransport {

    /** Publish one signed event JSON. True when at least one relay accepted it. Never throws. */
    boolean publish(String eventJson);

    /** Fetch stored events of a kind, optionally restricted to authors (hex pubkeys). Returns raw event JSON strings. Never throws. */
    List<String> fetch(int kind, List<String> authors, int limit);

    /**
     * Fetch events of a kind by authors created at or after
     * {@code sinceSeconds} (NIP-01 `since`) — the relay sync
     * engine's backfill window (§M16). The default fetches and
     * filters client-side; transports that speak to real relays
     * push the bound into the filter.
     */
    default List<String> fetchSince(int kind, List<String> authors, long sinceSeconds, int limit) {
        List<String> out = new ArrayList<>();
        for (String json : fetch(kind, authors, limit)) {
            NostrEvents.SignedEvent e = NostrEvents.parse(json);
            if (e != null && e.createdAt() >= sinceSeconds) out.add(json);
        }
        return out;
    }

    /** Fetch NIP-17 gift wraps (kind 1059) addressed to a pubkey. Returns raw event JSON strings. Never throws. */
    default List<String> fetchGiftWraps(String recipientPubkeyHex, int limit) {
        return List.of();
    }
}
