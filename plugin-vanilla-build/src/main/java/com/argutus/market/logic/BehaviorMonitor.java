package com.argutus.market.logic;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The federation behavior check (§M11) — deterministic and
 * statistical. It scores CONSISTENCY; it does not claim to
 * prove intent. Five signals, evaluated once per member per
 * sync window:
 *
 *   1 SELF_CONSISTENCY — the member's reported volumes vs its
 *     own published book: volume that large should have moved
 *     its prices along the curve.
 *   2 CURVE_CONSISTENCY — the member's published prices vs
 *     what the COMBINED-volume curve predicts from its reports.
 *   3 VOLUME_PLAUSIBILITY — reported volume vs federation
 *     norms, and repeated cap-hitting (probing the influence
 *     cap window after window).
 *   4 MANIPULATION — offsetting buy/sell volume on the same
 *     item (wash), and alternating-sign nets window after
 *     window (pump shaping).
 *   5 PROTOCOL_HYGIENE — replayed windows (rejected + flagged),
 *     malformed reports, clock-skew abuse.
 *
 * The ladder: flags cost score; clean windows restore it
 * slowly. Below the de-weight threshold a member's influence
 * scales down proportionally; below the quarantine threshold
 * its reports are ignored; sustained quarantine auto-revokes
 * it into the denylist. Reinstatement is the operator's act.
 */
public final class BehaviorMonitor {

    public enum Signal { SELF_CONSISTENCY, CURVE_CONSISTENCY, VOLUME_PLAUSIBILITY, MANIPULATION, PROTOCOL_HYGIENE }

    public record Config(double flagCost, double restorePerCleanWindow,
                         double deweightThreshold, double quarantineThreshold,
                         int quarantineWindowsToRevoke,
                         double consistencyTolerance, int consistencyWindowsToFlag,
                         int capProbeWindowsToFlag, double plausibilityFactor,
                         int plausibilityWindowsToFlag) {
        public static Config defaults() {
            return new Config(15, 2, 70, 40, 3, 0.25, 2, 3, 5.0, 2);
        }
    }

    /** One item's line in a member's published book. */
    public record BookSnap(double price, double stock, double elasticity) {}

    /** Everything one window's evaluation needs. Volumes: item -> [buyVol, sellVol]. */
    public record WindowInput(Map<String, double[]> volumes,
                              Map<String, BookSnap> bookPrev,
                              Map<String, BookSnap> bookNow,
                              Map<String, Double> combinedNets,
                              Map<String, Double> peerNetTotals, int peerCount,
                              double perReporterCap,
                              long windowStart, long windowEnd, long hubNow) {}

    public record Outcome(List<Signal> flags, boolean rejectReport, boolean becameQuarantined, boolean autoRevoke) {}

    /** Mutable per-member behavior state. Score + quarantine persist with the registry; the counters are working state. */
    public static final class MemberState {
        public double score = 100;
        public boolean quarantined = false;
        public int quarantineWindows = 0;
        public Double weightOverride = null;
        public long lastWindowStart = -1;
        final Map<String, Integer> selfBad = new LinkedHashMap<>();
        final Map<String, Integer> curveBad = new LinkedHashMap<>();
        final Map<String, Integer> plausBad = new LinkedHashMap<>();
        final Map<String, Integer> washBad = new LinkedHashMap<>();
        final Map<String, List<Integer>> signHistory = new LinkedHashMap<>();
        int capProbeWindows = 0;
        Set<Signal> lastFlags = EnumSet.noneOf(Signal.class);

        /** The influence weight this member's reports currently carry: 0 quarantined, proportional below the de-weight line, 1 clean. */
        public double weight(Config cfg) {
            if (weightOverride != null) return Math.max(0, Math.min(1, weightOverride));
            if (quarantined) return 0;
            if (score >= cfg.deweightThreshold()) return 1;
            return Math.max(0, score / cfg.deweightThreshold());
        }

        public Set<Signal> lastFlags() { return Set.copyOf(lastFlags); }
    }

    /** A quarantined member kept reporting: count the window toward auto-revocation. */
    public boolean noteQuarantinedWindow(MemberState st, Config cfg) {
        st.quarantineWindows++;
        return st.quarantineWindows >= cfg.quarantineWindowsToRevoke();
    }

    /** A malformed report arrived from a known member: hygiene flag + score cost. */
    public void noteMalformed(MemberState st, Config cfg) {
        st.score = Math.max(0, st.score - cfg.flagCost());
        st.lastFlags = EnumSet.of(Signal.PROTOCOL_HYGIENE);
        updateQuarantine(st, cfg);
    }

    public Outcome evaluate(MemberState st, WindowInput in, Config cfg) {
        List<Signal> flags = new ArrayList<>();
        // Signal 5 — replay: a window at or before the last accepted one is rejected outright.
        if (in.windowStart() <= st.lastWindowStart) {
            flags.add(Signal.PROTOCOL_HYGIENE);
            applyScore(st, flags, cfg);
            return new Outcome(flags, true, becameQuarantined(st, cfg), false);
        }
        st.lastWindowStart = in.windowStart();
        // Signal 5 — clock skew: a window ending far in the hub's future.
        long windowLen = Math.max(1, in.windowEnd() - in.windowStart());
        if (in.windowEnd() > in.hubNow() + windowLen) flags.add(Signal.PROTOCOL_HYGIENE);

        boolean capHit = false;
        for (var e : in.volumes().entrySet()) {
            String item = e.getKey();
            double buy = e.getValue()[0], sell = e.getValue()[1];
            double net = sell - buy;
            if (Math.abs(net) >= 0.99 * in.perReporterCap() && in.perReporterCap() > 0) capHit = true;

            BookSnap prev = in.bookPrev().get(item), now = in.bookNow().get(item);
            if (prev != null && now != null && prev.stock() > 0) {
                // Signal 1: own volume alone should explain the member's own price move.
                if (badWindow(st.selfBad, item, prev, now, net, cfg)) flags.add(Signal.SELF_CONSISTENCY);
                // Signal 2: the combined pool's volume should explain it.
                double combined = in.combinedNets().getOrDefault(item, net);
                if (badWindow(st.curveBad, item, prev, now, combined, cfg)) flags.add(Signal.CURVE_CONSISTENCY);
            }
            // Signal 3: plausibility vs the federation's per-item norms (no peers = no norm = no judgement).
            double peerAvg = in.peerCount() <= 0 ? 0 : in.peerNetTotals().getOrDefault(item, 0.0) / in.peerCount();
            if (in.peerCount() > 0 && Math.abs(net) > cfg.plausibilityFactor() * Math.max(peerAvg, 10) && Math.abs(net) >= 50) {
                if (bump(st.plausBad, item) >= cfg.plausibilityWindowsToFlag()) flags.add(Signal.VOLUME_PLAUSIBILITY);
            } else st.plausBad.put(item, 0);
            // Signal 4: wash volume (offsetting both ways, same window).
            double hi = Math.max(buy, sell), lo = Math.min(buy, sell);
            if (hi >= 20 && lo >= 0.5 * hi) {
                if (bump(st.washBad, item) >= 2) flags.add(Signal.MANIPULATION);
            } else st.washBad.put(item, 0);
            // Signal 4: alternating-sign nets, window after window (pump shaping).
            if (Math.abs(net) >= 20) {
                List<Integer> signs = st.signHistory.computeIfAbsent(item, k -> new ArrayList<>());
                signs.add(net > 0 ? 1 : -1);
                if (signs.size() > 6) signs.remove(0);
                int n = signs.size();
                if (n >= 4) {
                    boolean alternates = true;
                    for (int i = n - 3; i < n; i++) if (signs.get(i) == signs.get(i - 1)) { alternates = false; break; }
                    if (alternates) flags.add(Signal.MANIPULATION);
                }
            }
        }
        if (capHit) {
            st.capProbeWindows++;
            if (st.capProbeWindows >= cfg.capProbeWindowsToFlag()) flags.add(Signal.VOLUME_PLAUSIBILITY);
        } else st.capProbeWindows = 0;

        boolean wasQuarantined = st.quarantined;
        applyScore(st, flags, cfg);
        return new Outcome(List.copyOf(new java.util.LinkedHashSet<>(flags)), false,
                !wasQuarantined && st.quarantined, false);
    }

    /** One consistency window: does the curve, fed this net, predict the member's new price? Returns true when the sustained-bad counter trips. */
    private boolean badWindow(Map<String, Integer> counters, String item, BookSnap prev, BookSnap now,
                              double shadowDelta, Config cfg) {
        double newQty = Math.max(1, prev.stock() + shadowDelta);
        double predicted = PriceMath.mimicPrice(prev.price(), prev.stock(), newQty, prev.elasticity());
        double relErr = predicted <= 0 ? 0 : Math.abs(now.price() - predicted) / predicted;
        if (relErr > cfg.consistencyTolerance()) return bump(counters, item) >= cfg.consistencyWindowsToFlag();
        counters.put(item, 0);
        return false;
    }

    private int bump(Map<String, Integer> counters, String item) {
        int v = counters.getOrDefault(item, 0) + 1;
        counters.put(item, v);
        return v;
    }

    private void applyScore(MemberState st, List<Signal> flags, Config cfg) {
        st.lastFlags = flags.isEmpty() ? EnumSet.noneOf(Signal.class) : EnumSet.copyOf(flags);
        if (flags.isEmpty()) {
            st.score = Math.min(100, st.score + cfg.restorePerCleanWindow());
        } else {
            st.score = Math.max(0, st.score - cfg.flagCost() * new java.util.HashSet<>(flags).size());
        }
        updateQuarantine(st, cfg);
    }

    private boolean becameQuarantined(MemberState st, Config cfg) {
        boolean before = st.quarantined;
        updateQuarantine(st, cfg);
        return !before && st.quarantined;
    }

    private void updateQuarantine(MemberState st, Config cfg) {
        if (!st.quarantined && st.score < cfg.quarantineThreshold()) {
            st.quarantined = true;
            st.quarantineWindows = 0;
        }
    }
}
