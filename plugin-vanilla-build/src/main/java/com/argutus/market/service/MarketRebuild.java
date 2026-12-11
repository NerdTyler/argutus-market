package com.argutus.market.service;

import com.argutus.market.event.EventChain;
import com.argutus.market.event.EventData;
import com.argutus.market.event.MarketEvent;
import com.argutus.market.store.SharedMarketStore;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * The rebuild tool (SPEC §M9) — the event log's ONLY reader.
 *
 * THE LOG AUTHORIZES NOTHING: spend and quote paths never read
 * it. This tool replays the stream into a FRESH candidate store
 * and reports how the candidate compares to the live books; it
 * never overwrites live state. Promoting a candidate is a
 * separate explicit act (RebuildManager) — and even that only
 * replaces the books with a replay of committed history.
 *
 * Every event type carries its resulting state (the §M9 schema),
 * so replay is application, not re-derivation: the same numbers
 * land in the candidate that the live store committed.
 */
public final class MarketRebuild {
    private MarketRebuild() {}

    public record Report(int eventsApplied, EventChain.Verdict chain, List<String> differences, SharedMarketStore candidate) {}

    /**
     * Replay the stream (already in replay order) into a fresh
     * candidate store rooted at candidateDir. The reference basis
     * is host config, not history — it is injected, not replayed.
     */
    public static Report rebuild(List<MarketEvent> stream, File candidateDir,
                                 Map<String, Double> referenceTable, double defaultReferencePrice,
                                 int snapshotRetentionDays) {
        SharedMarketStore candidate = new SharedMarketStore(candidateDir);
        candidate.setReferenceBasis(referenceTable, defaultReferencePrice);
        int applied = 0;
        for (MarketEvent e : stream) {
            applyEvent(candidate, e, snapshotRetentionDays);
            applied++;
        }
        candidate.save();
        EventChain.Verdict chain = EventChain.verify(stream);
        return new Report(applied, chain, List.of(), candidate);
    }

    /**
     * Apply ONE committed event to a store. Public since 0.3.0:
     * the relay sync engine (§M16) applies remote instances'
     * events through this same code the rebuild tool uses — one
     * application semantics for replay and replication alike.
     * Every apply writes ABSOLUTE resulting state (the §M9
     * schema), so applying an event twice lands identically:
     * replication is idempotent by construction.
     */
    public static void applyEvent(SharedMarketStore c, MarketEvent e, int retentionDays) {
        Map<String, String> d = e.data();
        switch (e.type()) {
            case MarketEvent.PRICE_SNAPSHOT -> {
                long day = Long.parseLong(d.getOrDefault("day", "0"));
                Map<String, SharedMarketStore.PricePoint> pts = new LinkedHashMap<>();
                EventData.decodePrices(d.getOrDefault("entries", "")).forEach((k, v) ->
                        pts.put(k, new SharedMarketStore.PricePoint(v[0], v[1], v[2])));
                c.recordSnapshot(day, pts, retentionDays);
            }
            case MarketEvent.BALANCE_SNAPSHOT -> {
                long stamp = Long.parseLong(d.getOrDefault("stamp", "0"));
                c.snapshotBalances(EventData.decodeBalances(d.getOrDefault("balances", "")), stamp);
            }
            case MarketEvent.TRADE_BUY, MarketEvent.TRADE_SELL -> {
                UUID player = UUID.fromString(d.get("player"));
                String item = d.get("item");
                int qty = Integer.parseInt(d.getOrDefault("qty", "0"));
                double unit = Double.parseDouble(d.getOrDefault("unit", "0"));
                double total = Double.parseDouble(d.getOrDefault("total", "0"));
                boolean real = "1".equals(d.getOrDefault("real", "0"));
                long day = Long.parseLong(d.getOrDefault("day", "0"));
                double balanceAfter = Double.parseDouble(d.getOrDefault("balance-after", "0"));
                if (!real) c.beginOutageIfNeeded(day); // the live store's gate opened the period before the trade
                c.applyShadow(item, Double.parseDouble(d.getOrDefault("shadow-after", "0")));
                // §M25: the reserve after-value replays exactly; old
                // receipts carry no reserve fields and leave it at 0.
                if (d.containsKey("reserve-after"))
                    c.applyReserve(!"backup".equals(d.get("reserve-leg")),
                            Double.parseDouble(d.get("reserve-after")));
                if (real) {
                    c.applyKnownBalance(player, balanceAfter, e.timestampMillis());
                    if (c.promoted()) c.setLiveBalance(player, balanceAfter);
                } else {
                    c.applyLedger(player, balanceAfter);
                }
                if (MarketEvent.TRADE_SELL.equals(e.type()) && d.containsKey("sold-today-after")) {
                    c.applySoldToday(player, Long.parseLong(d.getOrDefault("sold-day", "0")),
                            Double.parseDouble(d.get("sold-today-after")));
                }
                // §M24: a taxed buy's balance moved by price + fee;
                // the replayed log entry carries both, exactly as
                // the live execute wrote it. Old receipts have no
                // tax fields and replay as before.
                double tax = MarketEvent.TRADE_BUY.equals(e.type())
                        ? Double.parseDouble(d.getOrDefault("tax", "0")) : 0;
                double delta = MarketEvent.TRADE_BUY.equals(e.type()) ? -(total + tax) : total;
                c.logTrade(new SharedMarketStore.TradeLogEntry(day, d.getOrDefault("name", "?"),
                        player.toString(), item, qty, unit, delta, balanceAfter,
                        tax, d.get("tax-faction"), d.get("tax-faction-name")));
            }
            case MarketEvent.SETTLE -> {
                UUID player = UUID.fromString(d.get("player"));
                long period = Long.parseLong(d.getOrDefault("period", "0"));
                double amount = Double.parseDouble(d.getOrDefault("amount", "0"));
                double balanceAfter = Double.parseDouble(d.getOrDefault("balance-after", "0"));
                c.applySettlement(player, period, balanceAfter);
                c.logTrade(new SharedMarketStore.TradeLogEntry(
                        Long.parseLong(d.getOrDefault("day", "0")), d.getOrDefault("name", "?"),
                        player.toString(), "SETTLEMENT", 0, 0, -amount, 0));
                c.endOutageIfSettled();
            }
            case MarketEvent.PROMOTION -> {
                c.seedPromotion();
                c.setPromotedFlag(true, e.timestampMillis());
                c.setOutageSinceMillis(0);
            }
            case MarketEvent.HANDBACK -> {
                c.applyHandback(EventData.decodeBalances(d.getOrDefault("balances", "")), e.timestampMillis());
                c.setPromotedFlag(false, 0);
            }
            case MarketEvent.REBUILD_PROMOTED -> { /* a previous rebuild promotion: the books it installed ARE the stream's product; nothing to apply */ }
            case MarketEvent.TRANSFER -> {
                UUID from = UUID.fromString(d.get("player"));
                UUID to = UUID.fromString(d.get("to"));
                boolean real = "1".equals(d.getOrDefault("real", "0"));
                double fromAfter = Double.parseDouble(d.getOrDefault("from-balance-after", "0"));
                double toAfter = Double.parseDouble(d.getOrDefault("to-balance-after", "0"));
                if (real) {
                    c.applyKnownBalance(from, fromAfter, e.timestampMillis());
                    c.applyKnownBalance(to, toAfter, e.timestampMillis());
                    if (c.promoted()) { c.setLiveBalance(from, fromAfter); c.setLiveBalance(to, toAfter); }
                } else {
                    c.applyLedger(from, fromAfter);
                    c.applyLedger(to, toAfter);
                }
            }
            case MarketEvent.ADMIN_BALANCE -> {
                UUID player = UUID.fromString(d.get("player"));
                double after = Double.parseDouble(d.getOrDefault("balance-after", "0"));
                switch (d.getOrDefault("mode", "ledger")) {
                    case "live" -> c.setLiveBalance(player, after);
                    case "balance" -> c.applyKnownBalance(player, after, e.timestampMillis());
                    default -> c.applyLedger(player, after);
                }
            }
            case MarketEvent.PRICE_OVERRIDE -> c.setPriceOverride(d.get("item"), Double.parseDouble(d.getOrDefault("price", "0")));
            case MarketEvent.STOCK_SET -> c.applyShadow(d.get("item"), Double.parseDouble(d.getOrDefault("qty", "0")));
            case MarketEvent.BAN_SET -> c.setBanned(d.get("item"), "1".equals(d.getOrDefault("banned", "0")));
            case MarketEvent.MODDED_SCAN -> {
                // §M21: the registry scan's seeds replay as they
                // landed — putIfAbsent in the store, so a replay
                // (or the sister instance's own scan of the same
                // registry) can never overwrite a price.
                Map<String, Double> seed = new LinkedHashMap<>();
                EventData.decodePrices(d.getOrDefault("entries", "")).forEach((k, v) -> { if (v[0] > 0) seed.put(k, v[0]); });
                c.addScannedEntries(seed);
            }
            case MarketEvent.DIVINITY_IMPORT -> {
                // §M16: the import replays as it ran — snapshot,
                // imported basis, balance book, and (standalone)
                // live accounts seeded from the imported balances.
                long day = Long.parseLong(d.getOrDefault("day", "0"));
                Map<String, SharedMarketStore.PricePoint> pts = new LinkedHashMap<>();
                EventData.decodePrices(d.getOrDefault("prices", "")).forEach((k, v) ->
                        pts.put(k, new SharedMarketStore.PricePoint(v[0], v[1], v[2])));
                if (!pts.isEmpty()) c.recordSnapshot(day, pts, retentionDays);
                Map<String, Double> basis = new LinkedHashMap<>();
                EventData.decodePrices(d.getOrDefault("enchants", "")).forEach((k, v) -> { if (v[0] > 0) basis.put(k, v[0]); });
                if (!basis.isEmpty()) c.setImportedBasis(basis);
                Map<UUID, Double> balances = EventData.decodeBalances(d.getOrDefault("balances", ""));
                if (!balances.isEmpty()) {
                    c.snapshotBalances(balances, e.timestampMillis());
                    if ("1".equals(d.getOrDefault("standalone", "0"))) {
                        balances.forEach(c::setLiveBalance);
                    }
                }
                c.markDivinityImported(e.timestampMillis());
            }
            case MarketEvent.STANDALONE_START -> {
                // §M16: the boot seeding, replayed as the live
                // balances it produced.
                EventData.decodeBalances(d.getOrDefault("balances", "")).forEach(c::setLiveBalance);
            }
            default -> { /* unknown types are ignored by the tool, never by the chain verifier */ }
        }
    }

    // ------------------------------------------------------------ diff

    private static final double EPS = 1e-6;

    /** Compare a candidate against the live books; an empty result means the rebuild is faithful. */
    public static List<String> diff(SharedMarketStore live, SharedMarketStore candidate) {
        List<String> diffs = new ArrayList<>();
        compareMaps("book", live.bookToMap(), candidate.bookToMap(), diffs);
        Set<UUID> players = new TreeSet<>(ComparatorUuid.INSTANCE);
        players.addAll(live.allPlayerIds());
        players.addAll(candidate.allPlayerIds());
        for (UUID p : players) {
            String who = "player " + p;
            num(diffs, who + " balance-book", live.knownBalance(p), candidate.knownBalance(p));
            num(diffs, who + " ledger", live.ledgerBalance(p), candidate.ledgerBalance(p));
            num(diffs, who + " live-balance", live.liveBalance(p), candidate.liveBalance(p));
            if (live.hasLiveAccount(p) != candidate.hasLiveAccount(p)) {
                diffs.add(who + " live-account: live=" + live.hasLiveAccount(p) + " candidate=" + candidate.hasLiveAccount(p));
            }
            if (!live.settledPeriods(p).equals(candidate.settledPeriods(p))) {
                diffs.add(who + " settled-periods: live=" + live.settledPeriods(p) + " candidate=" + candidate.settledPeriods(p));
            }
            long day = Math.max(live.soldDayOf(p), candidate.soldDayOf(p));
            num(diffs, who + " sold-today", live.soldToday(p, day), candidate.soldToday(p, day));
        }
        if (live.promoted() != candidate.promoted()) {
            diffs.add("promotion flag: live=" + live.promoted() + " candidate=" + candidate.promoted());
        }
        return diffs;
    }

    private static final class ComparatorUuid {
        static final java.util.Comparator<UUID> INSTANCE = java.util.Comparator.comparing(UUID::toString);
    }

    private static void num(List<String> diffs, String label, double live, double candidate) {
        if (Math.abs(live - candidate) > EPS) diffs.add(label + ": live=" + live + " candidate=" + candidate);
    }

    /** Wall-clock / operator-local state that is deliberately NOT event-sourced (the §M9 schema carries committed acts, not the outage clock or the federation seed marker). */
    private static final Set<String> DIFF_EXCLUSIONS = Set.of("book.outage-since", "book.book-seeded");

    @SuppressWarnings("unchecked")
    private static void compareMaps(String path, Object live, Object candidate, List<String> diffs) {
        if (DIFF_EXCLUSIONS.contains(path)) return;
        if (live instanceof Map<?, ?> lm && candidate instanceof Map<?, ?> cm) {
            Set<String> keys = new TreeSet<>();
            lm.keySet().forEach(k -> keys.add(String.valueOf(k)));
            cm.keySet().forEach(k -> keys.add(String.valueOf(k)));
            for (String k : keys) {
                Object lv = lm.get(k), cv = cm.get(k);
                if (lv == null || cv == null) {
                    if (lv != cv) diffs.add(path + "." + k + ": live=" + (lv == null ? "<absent>" : "present") + " candidate=" + (cv == null ? "<absent>" : "present"));
                    continue;
                }
                compareMaps(path + "." + k, lv, cv, diffs);
            }
        } else if (live instanceof List<?> ll && candidate instanceof List<?> cl) {
            if (ll.size() != cl.size()) {
                diffs.add(path + ": list sizes live=" + ll.size() + " candidate=" + cl.size());
                return;
            }
            for (int i = 0; i < ll.size(); i++) compareMaps(path + "[" + i + "]", ll.get(i), cl.get(i), diffs);
        } else if (live instanceof Number ln && candidate instanceof Number cn) {
            if (Math.abs(ln.doubleValue() - cn.doubleValue()) > EPS) diffs.add(path + ": live=" + ln + " candidate=" + cn);
        } else if (!String.valueOf(live).equals(String.valueOf(candidate))) {
            diffs.add(path + ": live=" + live + " candidate=" + candidate);
        }
    }
}
