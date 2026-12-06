package com.argutus.market.service;

import com.argutus.market.event.EventData;
import com.argutus.market.logic.BehaviorMonitor;
import com.argutus.market.logic.TrendMath;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Federation state (§M11) — one market, by choice.
 *
 * JOINING IS THE APPROVAL (Tyler's ruling, 2026-12-06): a
 * fresh install mints its market identity and sends a signed
 * join DM to its upstream. A well-formed, validly-signed join
 * REGISTERS the sender in the hub's federation registry
 * (npub, name, first seen, last report) — there is no manual
 * whitelist and no approval step. What makes open joining
 * safe is not a gate but the fences, which bind every member
 * however it joined: the per-window influence cap, the
 * per-reporter volume cap, and the behavior check
 * (BehaviorMonitor). The operator's control is the DENYLIST:
 * revoking a member (config or admin command) makes its
 * reports count for nothing and its joins refused until the
 * operator un-revokes it.
 *
 * Modes: SEED (one-time signed book import, then the book is
 * the operator's own — no trends, ever), OWN (no upstream;
 * the market may still BE a hub for others), FOLLOW (one
 * shared demand pool with the federation: prices from the
 * combined trade volume, trend reports by NIP-17 DM, bounded
 * influence both ways). Money never moves between servers;
 * only demand signals do.
 */
public final class FederationService implements MarketService.TrendSource {

    public enum Mode { OWN, SEED, FOLLOW }

    /** Federation happenings the host logs and writes to the event log. */
    public interface Events {
        default void joined(String pubkeyHex, String name) {}
        default void revoked(String pubkeyHex, String reason) {}
        default void behavior(String pubkeyHex, List<BehaviorMonitor.Signal> flags, double score, String action) {}
        default void alert(String message) {}
    }

    public static final class Member {
        public final String pubkeyHex;
        public volatile String name;
        public final long firstSeenMillis;
        public volatile long lastReportMillis;
        public final BehaviorMonitor.MemberState behavior = new BehaviorMonitor.MemberState();
        Member(String pubkeyHex, String name, long now) {
            this.pubkeyHex = pubkeyHex;
            this.name = name;
            this.firstSeenMillis = now;
            this.lastReportMillis = 0;
        }
    }

    public record MemberView(String pubkeyHex, String name, double score, double weight,
                             boolean quarantined, boolean denied, Set<BehaviorMonitor.Signal> flags) {}

    private final Mode mode;
    private final String upstreamPubkeyHex; // null when none configured
    private final double perReporterCap;
    private final long windowMillis;
    private final BehaviorMonitor monitor = new BehaviorMonitor();
    private final BehaviorMonitor.Config behaviorCfg;
    private volatile Events events = new Events() {};

    private final Map<String, Member> registry = new ConcurrentHashMap<>();
    private final Set<String> denylist = ConcurrentHashMap.newKeySet();
    // local window volume: item -> [buyVol, sellVol]
    private final Map<String, double[]> localVolume = new ConcurrentHashMap<>();
    private long windowStartMillis;
    // accepted remote trends: reporter pubkey -> (item -> clamped net), current window
    private final Map<String, Map<String, Double>> followerReports = new ConcurrentHashMap<>();
    // members' last published books (for the behavior check's consistency signals)
    private final Map<String, Map<String, BehaviorMonitor.BookSnap>> prevBooks = new ConcurrentHashMap<>();
    // the aggregate our upstream sent back down (follower side): item -> net
    private volatile Map<String, Double> upstreamAggregate = Map.of();
    private volatile long lastSyncMillis = 0;

    public FederationService(Mode mode, String upstreamPubkeyHex, Set<String> denylistSeed,
                             double perReporterCap, long windowMillis, long nowMillis,
                             BehaviorMonitor.Config behaviorCfg) {
        this.mode = mode;
        this.upstreamPubkeyHex = upstreamPubkeyHex;
        this.perReporterCap = perReporterCap;
        this.windowMillis = windowMillis;
        this.windowStartMillis = nowMillis;
        this.behaviorCfg = behaviorCfg == null ? BehaviorMonitor.Config.defaults() : behaviorCfg;
        if (denylistSeed != null) denylist.addAll(denylistSeed);
    }

    public void setEvents(Events events) { this.events = events == null ? new Events() {} : events; }

    public Mode mode() { return mode; }

    public String upstreamPubkeyHex() { return upstreamPubkeyHex; }

    public boolean trendsActive() { return mode == Mode.FOLLOW; }

    /**
     * Whether accepted remote trends steer this market's prices:
     * always in FOLLOW; in OWN once this market is acting as a
     * hub (it has registered members — their trends move the
     * hub's prices too, §M11); never in SEED (a seeded book
     * diverges freely, by design).
     */
    public boolean pricingActive() {
        return mode == Mode.FOLLOW || (mode == Mode.OWN && !registry.isEmpty());
    }

    // ------------------------------------------------------------ registry + denylist

    public boolean isRegistered(String pubkeyHex) { return registry.containsKey(pubkeyHex); }

    public boolean isDenied(String pubkeyHex) { return denylist.contains(pubkeyHex); }

    public int federationSize() { return registry.size(); }

    public long lastSyncMillis() { return lastSyncMillis; }

    public List<MemberView> membersView() {
        List<MemberView> out = new ArrayList<>();
        for (Member m : registry.values()) {
            out.add(new MemberView(m.pubkeyHex, m.name, m.behavior.score,
                    isDenied(m.pubkeyHex) ? 0 : m.behavior.weight(behaviorCfg),
                    m.behavior.quarantined, isDenied(m.pubkeyHex), m.behavior.lastFlags()));
        }
        return out;
    }

    /** Operator act: revoke a member into the denylist. Its reports count for nothing; its joins are refused. */
    public void revoke(String pubkeyHex, String reason) {
        denylist.add(pubkeyHex);
        followerReports.remove(pubkeyHex);
        events.revoked(pubkeyHex, reason);
        events.alert("Federation: member " + shortPub(pubkeyHex) + " revoked (" + reason + ").");
    }

    /** Operator act: un-revoke + reinstate on probation (score 60, counters fresh). */
    public void reinstate(String pubkeyHex) {
        denylist.remove(pubkeyHex);
        Member m = registry.get(pubkeyHex);
        if (m != null) {
            m.behavior.score = 60;
            m.behavior.quarantined = false;
            m.behavior.quarantineWindows = 0;
            m.behavior.weightOverride = null;
        }
    }

    /** Operator act: force a member's influence weight (null clears the override). */
    public void forceWeight(String pubkeyHex, Double weight) {
        Member m = registry.get(pubkeyHex);
        if (m != null) m.behavior.weightOverride = weight;
    }

    /** Operator act: lift a quarantine (score floored just above the quarantine line). */
    public void liftQuarantine(String pubkeyHex) {
        Member m = registry.get(pubkeyHex);
        if (m != null) {
            m.behavior.quarantined = false;
            m.behavior.quarantineWindows = 0;
            m.behavior.score = Math.max(m.behavior.score, behaviorCfg.quarantineThreshold() + 1);
        }
    }

    /** The aggregate audience: every registered, non-denied member except our upstream. */
    public Set<String> audiencePubs() {
        Set<String> out = new java.util.LinkedHashSet<>();
        for (String pub : registry.keySet()) {
            if (!pub.equals(upstreamPubkeyHex) && !isDenied(pub)) out.add(pub);
        }
        return out;
    }

    // ------------------------------------------------------------ local volume + pricing input

    @Override
    public void recordTrade(String itemKey, int qty, boolean buy) {
        if (mode == Mode.SEED || qty <= 0) return;
        localVolume.compute(itemKey, (k, v) -> {
            double[] vols = v == null ? new double[2] : v;
            vols[buy ? 0 : 1] += qty;
            return vols;
        });
    }

    /**
     * The accepted remote net shadow delta for one item: our
     * upstream's aggregate (follow mode) plus every registered,
     * non-denied follower's clamped report, scaled by the
     * member's current behavior weight. Zero in seed mode.
     */
    @Override
    public double netRemoteVolume(String itemKey) {
        if (mode == Mode.SEED) return 0;
        double net = upstreamAggregate.getOrDefault(itemKey, 0.0);
        for (var e : followerReports.entrySet()) {
            Member m = registry.get(e.getKey());
            if (m == null || isDenied(e.getKey())) continue;
            net += e.getValue().getOrDefault(itemKey, 0.0) * m.behavior.weight(behaviorCfg);
        }
        return net;
    }

    /** The aggregate WE send (upstream → followers, and our own report upstream): local nets + accepted remote nets (weighted). */
    public Map<String, Double> aggregateNet() {
        Map<String, Double> out = new LinkedHashMap<>();
        localVolume.forEach((k, v) -> out.merge(k, v[1] - v[0], Double::sum));
        upstreamAggregate.forEach((k, v) -> out.merge(k, v, Double::sum));
        for (var e : followerReports.entrySet()) {
            Member m = registry.get(e.getKey());
            if (m == null || isDenied(e.getKey())) continue;
            double w = m.behavior.weight(behaviorCfg);
            e.getValue().forEach((k, v) -> out.merge(k, v * w, Double::sum));
        }
        return out;
    }

    /** Remote influence share for status: weighted remote volume as a share of all volume in the current window. */
    public double remoteInfluenceShare() {
        double local = 0, remote = 0;
        for (double[] v : localVolume.values()) local += v[0] + v[1];
        for (var e : followerReports.entrySet()) {
            Member m = registry.get(e.getKey());
            if (m == null || isDenied(e.getKey())) continue;
            double w = m.behavior.weight(behaviorCfg);
            for (double n : e.getValue().values()) remote += Math.abs(n) * w;
        }
        for (double n : upstreamAggregate.values()) remote += Math.abs(n);
        double total = local + remote;
        return total <= 0 ? 0 : remote / total;
    }

    // ------------------------------------------------------------ reports out / in

    /** Encode a trend report payload (the DM content): window bounds + per-item volumes, or an aggregate's nets. */
    public String buildReport(long windowEndMillis, boolean aggregate) {
        Map<String, double[]> vols = new LinkedHashMap<>();
        if (aggregate) {
            aggregateNet().forEach((k, net) -> vols.put(k, new double[]{Math.max(0, -net), Math.max(0, net)}));
        } else {
            localVolume.forEach((k, v) -> vols.put(k, new double[]{v[0], v[1]}));
        }
        Map<String, String> data = new LinkedHashMap<>();
        data.put("app", "argutus-market");
        data.put("type", "trend-report");
        data.put("window-start", String.valueOf(windowStartMillis));
        data.put("window-end", String.valueOf(windowEndMillis));
        data.put("items", encodeVolumes(vols));
        return encodePayload(data);
    }

    /** The join message: market npub (the sender), display name, relay endpoints. A valid signed join IS the approval. */
    public static String buildJoinRequest(String name, String relaysCsv) {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("app", "argutus-market");
        data.put("type", "join-request");
        data.put("name", name == null ? "" : name);
        data.put("relays", relaysCsv == null ? "" : relaysCsv);
        return encodePayload(data);
    }

    /**
     * Handle one inbound DM payload from a sender whose seal
     * signature ALREADY verified (the NIP-17 unwrap guarantees
     * the author). Returns what happened: "joined",
     * "join-refused", "report", "rejected" (replayed window),
     * "quarantined", or null (ignored: malformed, denied,
     * unregistered reporter). The book fetcher supplies the
     * sender's current published book for the behavior check
     * (only consulted for member reports; may return empty).
     */
    public String handleInbound(String senderPubkeyHex, String payload,
                                  Supplier<Map<String, BehaviorMonitor.BookSnap>> memberBook, long hubNow) {
        Map<String, String> data = decodePayload(payload);
        if (data == null || !"argutus-market".equals(data.get("app"))) {
            Member m = registry.get(senderPubkeyHex);
            if (m != null) monitor.noteMalformed(m.behavior, behaviorCfg);
            return null;
        }
        switch (data.getOrDefault("type", "")) {
            case "join-request" -> {
                if (isDenied(senderPubkeyHex)) return "join-refused";
                Member m = registry.computeIfAbsent(senderPubkeyHex,
                        k -> new Member(k, data.getOrDefault("name", ""), hubNow));
                if (!data.getOrDefault("name", "").isBlank()) m.name = data.get("name");
                events.joined(senderPubkeyHex, m.name);
                return "joined";
            }
            case "trend-report" -> {
                if (senderPubkeyHex.equals(upstreamPubkeyHex)) {
                    upstreamAggregate = clampedNets(data);
                    lastSyncMillis = hubNow;
                    return "report";
                }
                Member m = registry.get(senderPubkeyHex);
                if (m == null || isDenied(senderPubkeyHex)) return null; // unregistered or revoked: changes nothing
                if (m.behavior.quarantined) {
                    if (monitor.noteQuarantinedWindow(m.behavior, behaviorCfg)) {
                        revoke(senderPubkeyHex, "sustained quarantine under the behavior check");
                    }
                    return "quarantined";
                }
                Map<String, Double> nets = clampedNets(data);
                Map<String, BehaviorMonitor.BookSnap> bookNow = memberBook == null ? Map.of() : memberBook.get();
                Map<String, BehaviorMonitor.BookSnap> bookPrev = prevBooks.getOrDefault(senderPubkeyHex, Map.of());
                if (!bookNow.isEmpty()) prevBooks.put(senderPubkeyHex, bookNow);
                BehaviorMonitor.WindowInput in = new BehaviorMonitor.WindowInput(
                        decodeVolumes(data.getOrDefault("items", "")), bookPrev, bookNow,
                        combinedWith(nets), peerTotals(senderPubkeyHex), peerCount(senderPubkeyHex),
                        perReporterCap, parseLong(data.get("window-start")), parseLong(data.get("window-end")), hubNow);
                BehaviorMonitor.Outcome outcome = monitor.evaluate(m.behavior, in, behaviorCfg);
                if (!outcome.flags().isEmpty() || outcome.becameQuarantined()) {
                    events.behavior(senderPubkeyHex, outcome.flags(), m.behavior.score,
                            outcome.becameQuarantined() ? "quarantined" : "flagged");
                    if (outcome.becameQuarantined()) {
                        events.alert("Federation: member " + shortPub(senderPubkeyHex)
                                + " quarantined by the behavior check (score " + Math.round(m.behavior.score) + "). Its reports are ignored.");
                    }
                }
                if (outcome.rejectReport()) return "rejected";
                followerReports.put(senderPubkeyHex, nets);
                m.lastReportMillis = hubNow;
                lastSyncMillis = hubNow;
                return "report";
            }
            default -> { return null; }
        }
    }

    private Map<String, Double> clampedNets(Map<String, String> data) {
        Map<String, Double> nets = new LinkedHashMap<>();
        decodeVolumes(data.getOrDefault("items", "")).forEach((k, v) ->
                nets.put(k, TrendMath.clampReporterNet(v[1] - v[0], perReporterCap)));
        return nets;
    }

    private Map<String, Double> combinedWith(Map<String, Double> extra) {
        Map<String, Double> out = aggregateNet();
        extra.forEach((k, v) -> out.merge(k, v, Double::sum));
        return out;
    }

    private Map<String, Double> peerTotals(String excludePub) {
        Map<String, Double> out = new LinkedHashMap<>();
        for (var e : followerReports.entrySet()) {
            if (e.getKey().equals(excludePub)) continue;
            e.getValue().forEach((k, v) -> out.merge(k, Math.abs(v), Double::sum));
        }
        return out;
    }

    private int peerCount(String excludePub) {
        int n = 0;
        for (String k : followerReports.keySet()) if (!k.equals(excludePub)) n++;
        return n;
    }

    /** Close the current window after a sync: local volume resets; remote reports persist until replaced. */
    public void rollWindow(long nowMillis) {
        localVolume.clear();
        windowStartMillis = nowMillis;
        lastSyncMillis = nowMillis;
    }

    public boolean windowElapsed(long nowMillis) {
        return nowMillis - windowStartMillis >= windowMillis;
    }

    // ------------------------------------------------------------ persistence (registry + denylist + scores)

    /** Save the registry, denylist, and trust scores. Behavior counters are working state and restart fresh — documented in SPEC. */
    public void saveState(File file) {
        List<String> lines = new ArrayList<>();
        for (String d : denylist) lines.add("deny " + d);
        for (Member m : registry.values()) {
            String name64 = Base64.getUrlEncoder().withoutPadding().encodeToString(m.name.getBytes(StandardCharsets.UTF_8));
            lines.add("member " + m.pubkeyHex + " " + (name64.isEmpty() ? "-" : name64) + " "
                    + m.firstSeenMillis + " " + m.lastReportMillis + " "
                    + EventData.num(m.behavior.score) + " " + (m.behavior.quarantined ? 1 : 0) + " "
                    + m.behavior.lastWindowStart);
        }
        try {
            File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
            Files.writeString(tmp.toPath(), String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
            try { Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE); }
            catch (java.nio.file.AtomicMoveNotSupportedException ex) {
                Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {}
    }

    public void loadState(File file) {
        if (file == null || !file.exists()) return;
        try {
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                String[] p = line.trim().split(" ");
                if (p.length == 2 && p[0].equals("deny")) denylist.add(p[1]);
                else if (p.length == 8 && p[0].equals("member")) {
                    Member m = new Member(p[1], p[2].equals("-") ? "" :
                            new String(Base64.getUrlDecoder().decode(p[2]), StandardCharsets.UTF_8),
                            parseLong(p[3]));
                    m.lastReportMillis = parseLong(p[4]);
                    m.behavior.score = Double.parseDouble(p[5]);
                    m.behavior.quarantined = p[6].equals("1");
                    m.behavior.lastWindowStart = parseLong(p[7]);
                    registry.put(p[1], m);
                }
            }
        } catch (IOException | RuntimeException ignored) {}
    }

    // ------------------------------------------------------------ payload codec (flat, §M9-style)

    static String encodeVolumes(Map<String, double[]> vols) {
        StringBuilder sb = new StringBuilder();
        vols.forEach((k, v) -> {
            if (sb.length() > 0) sb.append(';');
            sb.append(k).append('=').append(EventData.num(v[0])).append(',').append(EventData.num(v[1]));
        });
        return sb.toString();
    }

    static Map<String, double[]> decodeVolumes(String encoded) {
        Map<String, double[]> out = new LinkedHashMap<>();
        if (encoded == null || encoded.isBlank()) return out;
        for (String part : encoded.split(";")) {
            int eq = part.indexOf('=');
            if (eq < 0) continue;
            String[] nums = part.substring(eq + 1).split(",");
            if (nums.length != 2) continue;
            try {
                out.put(part.substring(0, eq), new double[]{Double.parseDouble(nums[0]), Double.parseDouble(nums[1])});
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s); } catch (RuntimeException ex) { return 0; }
    }

    private static String shortPub(String pubkeyHex) {
        return pubkeyHex == null || pubkeyHex.length() <= 12 ? pubkeyHex : pubkeyHex.substring(0, 12) + "…";
    }

    private static String encodePayload(Map<String, String> data) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (var e : data.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(com.argutus.market.event.Json.writeString(e.getKey())).append(':')
                    .append(com.argutus.market.event.Json.writeString(e.getValue()));
        }
        return sb.append('}').toString();
    }

    private static Map<String, String> decodePayload(String payload) {
        try { return com.argutus.market.event.Json.parseObject(payload); }
        catch (RuntimeException ex) { return null; }
    }
}
