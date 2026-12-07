package com.argutus.market.sync;

import com.argutus.market.event.Json;
import com.argutus.market.event.MarketEvent;
import com.argutus.market.event.nostr.NostrEventLog;
import com.argutus.market.event.nostr.NostrEvents;
import com.argutus.market.event.nostr.NostrSigner;
import com.argutus.market.event.nostr.NostrTransport;
import com.argutus.market.service.MarketRebuild;
import com.argutus.market.store.SharedMarketStore;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * The relay sync engine (SPEC §M16, 0.3.0): cross-server state
 * travels as the market's own signed receipt stream (kind
 * 30078) over the operator's sync relays — the shared
 * filesystem store is demoted to a per-instance cache/fallback
 * (and remains the transport only in sync-transport: shared).
 *
 * The payload classes ride the existing §M9 stream, extended,
 * never paralleled:
 *   price-book updates/deltas — PRICE_SNAPSHOT / PRICE_OVERRIDE
 *     / STOCK_SET / TRADE_* events (each carries its resulting
 *     shadow state);
 *   balance/ledger replication — BALANCE_SNAPSHOT / SETTLE /
 *     TRANSFER / ADMIN_BALANCE / TRADE_* events. These exist
 *     ONLY on this stream: the receipt relays are the
 *     operator's private relays, and the public price feed is a
 *     different stream with different content rules (§M10) —
 *     balances never touch it;
 *   market state announcements — a replaceable kind-30078
 *     event per instance (d = sync-state-<instance>) carrying
 *     state, chain head, book day, promotion flag;
 *   rebuild/replay — the stream itself is the replay source
 *     (§M9's drill, now also the cold-start backfill).
 *
 * TRUST: an event is applied only when its signature verifies,
 * its hash-chain id recomputes, and its author is a KNOWN
 * market identity — this market's own key, a registered
 * federation member, or an operator-trusted pubkey. Anything
 * else is rejected and counted, never half-applied.
 *
 * DELIVERY: the local file log is the durable outbox. Each
 * tick, own-chain events the relays cannot show are
 * (re)published in order — a relay outage queues sync and
 * never blocks trading or the server thread (the host runs
 * ticks on its async scheduler; this class does no threading
 * of its own). On reconnect, the apply pass requests events
 * since the cursor (with a clock-skew overlap) and applies
 * them idempotently: every apply writes absolute resulting
 * state, and the cursor's applied-id set skips known events.
 *
 * Mail/directory events (MAIL_*, DIRECTORY_UPDATE) are routed
 * to the host's extra applier — they are market state too, but
 * their books live in the mail store, not this one.
 */
public final class RelaySyncEngine {

    /** Event types whose books live outside the market store (the mail store, §M17). */
    public static boolean isMailRouted(String type) {
        return type != null && (type.startsWith("MAIL_") || MarketEvent.DIRECTORY_UPDATE.equals(type));
    }

    public record PeerState(String instanceId, String state, String headEventId,
                            long bookDay, boolean promoted, long seenAtMillis) {}

    public record TickResult(int published, int applied, int rejected, boolean announced) {}

    private final NostrSigner signer;
    private final String ownPubkey;
    private final NostrTransport transport;
    private final SharedMarketStore store;
    private final Supplier<List<MarketEvent>> localEvents;
    private final String instanceId;
    private final Supplier<Set<String>> trustedAuthors;
    private final SyncCursor cursor;
    private final File cursorFile;
    private final int snapshotRetentionDays;
    private final Logger logger;
    private Consumer<MarketEvent> extraApplier = e -> {};
    private Supplier<String> stateName = () -> "";
    private final Map<String, PeerState> peers = new LinkedHashMap<>();
    private String lastAnnouncement = "";

    public RelaySyncEngine(NostrSigner signer, NostrTransport transport, SharedMarketStore store,
                           Supplier<List<MarketEvent>> localEvents, String instanceId,
                           Supplier<Set<String>> trustedAuthors, SyncCursor cursor, File cursorFile,
                           int snapshotRetentionDays, Logger logger) {
        this.signer = signer;
        this.ownPubkey = signer.pubkeyHex();
        this.transport = transport;
        this.store = store;
        this.localEvents = localEvents;
        this.instanceId = instanceId;
        this.trustedAuthors = trustedAuthors;
        this.cursor = cursor;
        this.cursorFile = cursorFile;
        this.snapshotRetentionDays = snapshotRetentionDays;
        this.logger = logger;
    }

    /** Route mail/directory events to their own books (the host's mail service). */
    public void setExtraApplier(Consumer<MarketEvent> applier) {
        this.extraApplier = applier == null ? e -> {} : applier;
    }

    /** The market state name announcements carry (the host's service state). */
    public void setStateName(Supplier<String> stateName) {
        this.stateName = stateName == null ? () -> "" : stateName;
    }

    public Map<String, PeerState> peerStates() { return Map.copyOf(peers); }

    public SyncCursor cursor() { return cursor; }

    /** One sync cycle: flush the outbox, apply what the relays hold, announce state. Blocking transport I/O — the host runs this OFF the server thread. Never throws. */
    public synchronized TickResult tick(long nowMillis) {
        int published = 0, applied = 0, rejected = 0;
        boolean announced = false;
        try { published = flushOutbox(); } catch (RuntimeException ex) { fine("outbox flush", ex); }
        try {
            int[] r = pollAndApply(nowMillis);
            applied = r[0];
            rejected = r[1];
        } catch (RuntimeException ex) { fine("apply pass", ex); }
        try { announced = maybeAnnounce(nowMillis); } catch (RuntimeException ex) { fine("announce", ex); }
        if (cursorFile != null) cursor.save(cursorFile);
        return new TickResult(published, applied, rejected, announced);
    }

    // ------------------------------------------------------------ outbox: the file log is durable, relays are best-effort

    /**
     * Publish every own-chain event the relays cannot already
     * show, in chain order, and advance the confirmed watermark
     * over the contiguous confirmed prefix. Events the relays
     * already hold (the receipt log's own immediate publish, or
     * a previous flush) are skipped by id.
     */
    public int flushOutbox() {
        List<MarketEvent> mine = new ArrayList<>();
        for (MarketEvent e : localEvents.get()) {
            if (e.instanceId().equals(instanceId)) mine.add(e);
        }
        mine.sort(java.util.Comparator.comparingLong(MarketEvent::seq));
        if (mine.isEmpty()) return 0;
        java.util.Set<String> onRelay = new java.util.HashSet<>();
        for (String json : transport.fetch(NostrEvents.KIND_APP_DATA, List.of(ownPubkey), 10_000)) {
            NostrEvents.SignedEvent se = NostrEvents.parse(json);
            if (se == null) continue;
            try {
                MarketEvent me = MarketEvent.fromJson(se.content());
                if (me.instanceId().equals(instanceId)) onRelay.add(me.id());
            } catch (RuntimeException ignored) {}
        }
        int published = 0;
        java.util.Set<String> confirmed = new java.util.HashSet<>(onRelay);
        for (MarketEvent e : mine) {
            if (e.seq() <= cursor.publishedSeq() || confirmed.contains(e.id())) continue;
            if (NostrEventLog.publishEvent(signer, transport, e)) {
                confirmed.add(e.id());
                published++;
            }
        }
        long watermark = cursor.publishedSeq();
        for (MarketEvent e : mine) {
            if (e.seq() == watermark + 1 && confirmed.contains(e.id())) watermark++;
            else if (e.seq() > watermark + 1) break;
        }
        cursor.setPublishedSeq(watermark);
        return published;
    }

    // ------------------------------------------------------------ apply: verify, trust, then apply absolute state

    private int[] pollAndApply(long nowMillis) {
        Set<String> trusted = trustedAuthors.get();
        List<String> authors = new ArrayList<>(trusted);
        if (!authors.contains(ownPubkey)) authors.add(ownPubkey);
        long since = Math.max(0, cursor.lastAppliedCreatedAtSeconds() - 120); // overlap: clock skew + same-second edges
        List<String> raw = transport.fetchSince(NostrEvents.KIND_APP_DATA, authors, since, 10_000);
        List<MarketEvent> events = new ArrayList<>();
        int rejected = 0;
        long maxCreated = cursor.lastAppliedCreatedAtSeconds();
        for (String json : raw) {
            NostrEvents.SignedEvent se = NostrEvents.parse(json);
            if (se == null || se.kind() != NostrEvents.KIND_APP_DATA) continue;
            maxCreated = Math.max(maxCreated, se.createdAt());
            if (!NostrEvents.verify(se)) { rejected++; continue; }          // forged or torn
            if (!trusted.contains(se.pubkey()) && !se.pubkey().equals(ownPubkey)) { rejected++; continue; } // unknown market
            String content = se.content();
            if (content != null && content.startsWith("{\"sync\"")) {
                noteAnnouncement(se.pubkey(), content, nowMillis);
                continue;
            }
            MarketEvent me;
            try { me = MarketEvent.fromJson(content); } catch (RuntimeException bad) { rejected++; continue; }
            if (!me.idValid()) { rejected++; continue; }                    // chain id must recompute
            events.add(me);
        }
        int applied = 0;
        for (MarketEvent me : com.argutus.market.event.EventChain.replayOrder(events)) {
            if (me.instanceId().equals(instanceId)) continue;               // own acts are already local fact
            if (cursor.isApplied(me.id())) continue;                        // idempotent replay
            if (isMailRouted(me.type())) extraApplier.accept(me);
            else MarketRebuild.applyEvent(store, me, snapshotRetentionDays);
            cursor.markApplied(me.id());
            applied++;
        }
        if (applied > 0) store.save();
        cursor.setLastAppliedCreatedAtSeconds(maxCreated);
        return new int[]{applied, rejected};
    }

    // ------------------------------------------------------------ state announcements

    private void noteAnnouncement(String authorPubkey, String content, long nowMillis) {
        try {
            Map<String, String> m = Json.parseObject(content);
            String instance = m.getOrDefault("instance", "");
            if (instance.isBlank() || instance.equals(instanceId)) return;
            peers.put(instance, new PeerState(instance,
                    m.getOrDefault("state", ""),
                    m.getOrDefault("head", ""),
                    Long.parseLong(m.getOrDefault("day", "0")),
                    "1".equals(m.getOrDefault("promoted", "0")),
                    nowMillis));
        } catch (RuntimeException ignored) {}
    }

    /** Publish this instance's state announcement when it changed (state, chain head, book day, promotion). */
    public boolean maybeAnnounce(long nowMillis) {
        String head = "";
        long bestSeq = -1;
        for (MarketEvent e : localEvents.get()) {
            if (e.instanceId().equals(instanceId) && e.seq() > bestSeq) { bestSeq = e.seq(); head = e.id(); }
        }
        var latest = store.latest();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sync", "state");
        m.put("instance", instanceId);
        m.put("state", stateName.get());
        m.put("head", head);
        m.put("day", latest == null ? 0 : latest.day());
        m.put("promoted", store.promoted() ? "1" : "0");
        String content = Json.writeObject(m);
        if (content.equals(lastAnnouncement)) return false;
        List<List<String>> tags = List.of(
                List.of("d", "sync-state-" + instanceId),
                List.of("t", "argutus-market"));
        NostrEvents.SignedEvent signed = signer.signEvent(nowMillis / 1000, NostrEvents.KIND_APP_DATA, tags, content);
        boolean ok = transport.publish(signed.toJson());
        if (ok) lastAnnouncement = content;
        return ok;
    }

    private void fine(String what, RuntimeException ex) {
        logger.fine("ArgutusMarket sync: " + what + " failed (" + ex.getMessage() + ") — sync retries next tick; trading is unaffected.");
    }
}
