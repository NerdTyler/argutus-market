package com.argutus.market.event;

import java.util.List;
import java.util.Map;

/**
 * Both memories at once (SPEC §M9): appends fan out to every
 * active log (the file log always; the Nostr log when the host
 * configured it), and replay prefers the first log that holds a
 * stream — the local file record — falling back to the next
 * (the relays) when the local record is gone. That fallback is
 * the Nostr leg's whole purpose: the memory survives the disk.
 */
public final class CompositeEventLog implements EventLogPort {

    private final List<EventLogPort> logs;
    private final EventLogPort primary;

    public CompositeEventLog(List<EventLogPort> logs) {
        this.logs = List.copyOf(logs);
        this.primary = logs.isEmpty() ? new NoOpEventLog() : logs.get(0);
    }

    @Override
    public MarketEvent append(String type, Map<String, String> data, long timestampMillis) {
        MarketEvent out = null;
        for (EventLogPort log : logs) {
            MarketEvent e = log.append(type, data, timestampMillis);
            if (out == null) out = e;
        }
        return out;
    }

    @Override
    public List<MarketEvent> replay() {
        for (EventLogPort log : logs) {
            List<MarketEvent> stream = log.replay();
            if (!stream.isEmpty()) return stream;
        }
        return List.of();
    }

    @Override public String instanceId() { return primary.instanceId(); }
}
