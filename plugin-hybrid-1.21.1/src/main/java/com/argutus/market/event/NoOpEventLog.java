package com.argutus.market.event;

import java.util.List;
import java.util.Map;

/** The event log's empty value: remembers nothing. Used when the host wires no log (tests, minimal embeds). */
public final class NoOpEventLog implements EventLogPort {
    @Override public MarketEvent append(String type, Map<String, String> data, long timestampMillis) { return null; }
    @Override public List<MarketEvent> replay() { return List.of(); }
    @Override public String instanceId() { return "none"; }
}
