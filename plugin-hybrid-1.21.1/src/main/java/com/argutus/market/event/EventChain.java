package com.argutus.market.event;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Hash-chain verification (SPEC §M9): per instance, sequences
 * run 1, 2, 3…, each event names its predecessor's id, and every
 * id recomputes. A stream that fails any of these is reported,
 * never silently trusted — the rebuild tool prints the verdict
 * beside its diff.
 */
public final class EventChain {
    private EventChain() {}

    public record Verdict(boolean ok, String problem) {
        static Verdict good() { return new Verdict(true, ""); }
        static Verdict bad(String p) { return new Verdict(false, p); }
    }

    /** Replay order: timestamp, then instance id, then per-instance sequence. */
    public static List<MarketEvent> replayOrder(List<MarketEvent> events) {
        List<MarketEvent> out = new ArrayList<>(events);
        out.sort(Comparator.comparingLong(MarketEvent::timestampMillis)
                .thenComparing(MarketEvent::instanceId)
                .thenComparingLong(MarketEvent::seq));
        return out;
    }

    public static Verdict verify(List<MarketEvent> events) {
        Map<String, MarketEvent> lastByInstance = new HashMap<>();
        Map<String, Long> seqByInstance = new HashMap<>();
        for (MarketEvent e : replayOrder(events)) {
            if (!e.idValid()) return Verdict.bad("event " + e.id() + " (" + e.type() + " from " + e.instanceId()
                    + ") does not recompute — its content was altered after the fact.");
            long expectedSeq = seqByInstance.getOrDefault(e.instanceId(), 0L) + 1;
            if (e.seq() != expectedSeq) return Verdict.bad("instance " + e.instanceId() + ": sequence gap at "
                    + e.seq() + " (expected " + expectedSeq + ") — an event is missing from the stream.");
            MarketEvent prev = lastByInstance.get(e.instanceId());
            String expectedPrev = prev == null ? MarketEvent.GENESIS : prev.id();
            if (!e.prevId().equals(expectedPrev)) return Verdict.bad("instance " + e.instanceId() + " event "
                    + e.id() + ": chain link broken — it names prev " + e.prevId() + " but follows " + expectedPrev + ".");
            seqByInstance.put(e.instanceId(), e.seq());
            lastByInstance.put(e.instanceId(), e);
        }
        return Verdict.good();
    }
}
