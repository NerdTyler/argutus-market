package com.argutus.market.event;

import java.util.List;
import java.util.Map;

/**
 * The event log seam (SPEC §M9): append committed acts, replay
 * them for the admin rebuild tool. Nothing else reads the log —
 * spend and quote paths NEVER consult it; the log authorizes
 * nothing.
 *
 * Implementations are append-only and hash-chained (see
 * MarketEvent). append() must never throw into the caller: a
 * failed memory must not fail the economic act it remembers
 * (the act is already committed in the store, which decides).
 */
public interface EventLogPort {

    /**
     * Append one committed act of the given type with its flat
     * data payload. Returns the stored event (chain id assigned),
     * or null when the append failed (logged by the impl).
     */
    MarketEvent append(String type, Map<String, String> data, long timestampMillis);

    /** The full stream in replay order (per-instance chains merged by timestamp, then instance, then sequence). */
    List<MarketEvent> replay();

    /** This instance's id, as stamped on its events. */
    String instanceId();
}
