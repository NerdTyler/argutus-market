package com.argutus.market.store;

import com.argutus.market.logic.BackupMarketMath;
import com.argutus.market.logic.ItemKeys;
import com.argutus.market.logic.PriceMath;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The shared market store (SPEC §M3–§M5, §M7, §M8) — ONE book,
 * TWO doors.
 *
 * Tyler's cross-server ruling (2026-12-06): "make the economy
 * cross server like divinity." Divinity's balances are one
 * shared book across both servers; so is this store. Everything
 * economic lives in ONE shared directory both server instances
 * read and write (config: shared-store.path — the fleet's
 * unitary-book pattern, the way Companies keeps one market.yml
 * and Factions keeps shared shards):
 *
 *   market-book.yml — the market-wide book: the §50 price
 *       snapshots + shadow, the §51.7 reference book, the trade
 *       log, the outage period state, the outage clock, and the
 *       GLOBAL promotion state (§M7). Instances reload it when
 *       its mtime moves, so a trade, snapshot or promotion made
 *       through one instance is visible to the other on its next
 *       read.
 *   players/<uuid>.yml — one shard per player: their balance-
 *       book value (the §M7 balance snapshot), their outage
 *       ledger balance, their settled-period flags, their daily
 *       sell-credit, and their promoted live balance. Shards are
 *       written the moment they change and carry an `updated`
 *       stamp; merging is latest-timestamp-wins per shard, so
 *       the two instances never fight over one file. SETTLE
 *       FLAGS LIVE IN THE SHARD: settle-once is global, not
 *       per-server — a settlement one instance pays is a
 *       settlement the other can see before it would pay.
 *
 * The book half (snapshots / shadow / reference / ledger rules /
 * settlement arithmetic) is a faithful port of ArgutusNPCs'
 * com.argutus.npcs.store.PriceBackupStore (SPEC §50/§51/§51.7) —
 * same numbers, same curves — re-homed onto this shared layout.
 *
 * Absent-safe throughout: missing files load as the empty book.
 */
public final class SharedMarketStore {

    /** One material's snapshotted market state. */
    public record PricePoint(double price, double quantity, double elasticity) {}

    /** One day's whole market table. */
    public record Snapshot(long day, Map<String, PricePoint> entries) {}

    /**
     * One player trade, as written to the persisted trade log.
     * {@code tax} (§M24) is the faction purchase fee collected
     * on top of the price — {@code delta} already includes it,
     * so the log still reconciles against balance movement.
     */
    public record TradeLogEntry(long day, String player, String playerId, String item,
                                int qty, double unitPrice, double delta, double balanceAfter,
                                double tax, String taxFactionId, String taxFactionName) {
        public TradeLogEntry(long day, String player, String playerId, String item,
                             int qty, double unitPrice, double delta, double balanceAfter) {
            this(day, player, playerId, item, qty, unitPrice, delta, balanceAfter, 0, null, null);
        }
    }

    /**
     * §M26 (0.4.6): purchase tax owed from a backup-credit buy —
     * judged at the uniform rate during an outage, recorded
     * against the buyer, collected from their REAL balance when
     * real money returns (settlement / next real transaction)
     * and paid to the collector faction. Never minted from IOU
     * credit, never burned: it sits here until it lands.
     */
    public record TaxOwed(String factionId, String factionName, String governmentId,
                          double amount, double percent, long day) {}

    /** The trade log is evidence, not an archive: the newest entries are kept. */
    public static final int TRADE_LOG_KEEP = 500;

    /** A reference item's shadow seeds here — its quote at the seed IS its basis price, exactly like a snapshot anchor (§51.7). */
    public static final double REFERENCE_SEED_QTY = 100.0;

    /** The elasticity reference items ride (no Divinity row exists to read one from; the curve's shape is the market's own). */
    public static final double REFERENCE_ELASTICITY = 0.5;

    /** One player's shard — everything about one player, in one file, so instances never contend over shared player state. */
    static final class PlayerShard {
        double balance;                 // §M7 balance book: last known real (Divinity) balance
        long balanceStamp;              // when that value was swept / folded
        double ledger;                  // §51 outage ledger balance (never negative)
        final Set<Long> settledPeriods = new HashSet<>(); // outage periods settled for this player — the global settle-once flag
        long soldDay = -1;
        double soldToday;
        double live;                    // §M7 promoted live balance
        boolean liveAccount;
        final List<TaxOwed> taxOwed = new ArrayList<>(); // §M26 outage purchase-tax debts
        long updated;                   // epoch millis of the last write — latest wins

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("balance", balance);
            m.put("balance-stamp", balanceStamp);
            m.put("ledger", ledger);
            List<Object> sp = new ArrayList<>();
            settledPeriods.stream().sorted().forEach(sp::add);
            m.put("settled-periods", sp);
            m.put("sold-day", soldDay);
            m.put("sold-today", soldToday);
            m.put("live", live);
            m.put("live-account", liveAccount);
            List<Object> owed = new ArrayList<>();
            for (TaxOwed t : taxOwed) {
                Map<String, Object> tm = new LinkedHashMap<>();
                tm.put("faction", t.factionId());
                tm.put("faction-name", t.factionName());
                tm.put("government", t.governmentId());
                tm.put("amount", t.amount());
                tm.put("percent", t.percent());
                tm.put("day", t.day());
                owed.add(tm);
            }
            m.put("tax-owed", owed);
            m.put("updated", updated);
            return m;
        }

        static PlayerShard fromMap(Map<String, Object> m) {
            PlayerShard s = new PlayerShard();
            if (m == null) return s;
            s.balance = dnum(m.get("balance"));
            s.balanceStamp = m.get("balance-stamp") instanceof Number n ? n.longValue() : 0;
            s.ledger = dnum(m.get("ledger"));
            if (m.get("settled-periods") instanceof List<?> l) {
                for (Object o : l) if (o instanceof Number n) s.settledPeriods.add(n.longValue());
            }
            s.soldDay = m.get("sold-day") instanceof Number n ? n.longValue() : -1;
            s.soldToday = dnum(m.get("sold-today"));
            s.live = dnum(m.get("live"));
            s.liveAccount = Boolean.TRUE.equals(m.get("live-account"));
            if (m.get("tax-owed") instanceof List<?> l) {
                for (Object o : l) {
                    if (o instanceof Map<?, ?> tm && tm.get("faction") instanceof String fid) {
                        double amt = dnum(tm.get("amount"));
                        if (amt > 0) s.taxOwed.add(new TaxOwed(fid,
                                tm.get("faction-name") instanceof String fn ? fn : fid,
                                tm.get("government") instanceof String g ? g : null,
                                amt, dnum(tm.get("percent")),
                                tm.get("day") instanceof Number dn ? dn.longValue() : -1));
                    }
                }
            }
            s.updated = m.get("updated") instanceof Number n ? n.longValue() : 0;
            return s;
        }
    }

    private final File bookFile;
    private final File playersDir;
    // market-wide book state
    private final List<Snapshot> snapshots = new ArrayList<>();
    private long shadowSeedDay = -1;
    private final Map<String, Double> shadow = new LinkedHashMap<>();
    private long outagePeriod = 0;
    private boolean outageActive = false;
    private final List<TradeLogEntry> tradeLog = new ArrayList<>();
    private final Map<String, Double> referencePrices = new LinkedHashMap<>();
    private double defaultReferencePrice = 1.0;
    private final Map<String, Double> referenceShadow = new LinkedHashMap<>();
    private long outageSinceMillis = 0;
    private boolean promoted = false;
    private long promotedStamp = 0;
    private long bookMtime = -1;
    /** §M20 (0.4.0): admin-banned keys (items and enchant: keys) — Divinity's /banitem + /banenchant ALLOWED toggle. A banned key does not trade. */
    private final Set<String> bannedKeys = new LinkedHashSet<>();
    /**
     * §M25 (0.4.5) the market-maker RESERVE — no burned money
     * (Tyler 2026-12-11). The system shop's buy sink and sell mint
     * are a deliberate pair; the reserve names their counterparty:
     * every buy's price leg CREDITS the reserve, every sell's
     * payment DEBITS it, so player money + reserve is conserved
     * exactly and no coin disappears or appears unnamed. Two
     * signed balances, one per money leg (real / backup credit —
     * IOU credit never mixes with real coin). FLOOR: none. The
     * reserve starts at 0 and may go negative; a negative reserve
     * is exactly the net coin the market maker has issued
     * (sell-first is legitimate — a zero floor would block the
     * first sell ever or retune settlement, both refused). Prices,
     * curve, shadow and settlement math are untouched: the reserve
     * is accounting, not a gate.
     */
    private double reserveReal;
    private double reserveBackup;
    /** §M21 (0.4.1): the scanned basis — book entries the modded-item registry scan seeded (registry key → seed price). A book fact, persisted like the imported basis; the scan adds, nothing here ever overwrites. */
    private final Map<String, Double> scannedBasis = new LinkedHashMap<>();
    // per-player shards (cache; disk is the shared truth)
    private final Map<UUID, PlayerShard> shards = new HashMap<>();

    public SharedMarketStore(File sharedDir) {
        this.bookFile = new File(sharedDir, "market-book.yml");
        this.playersDir = new File(sharedDir, "players");
    }

    // ------------------------------------------------------------ snapshots

    public synchronized Snapshot latest() {
        return snapshots.isEmpty() ? null : snapshots.get(snapshots.size() - 1);
    }

    public synchronized List<Snapshot> snapshots() { return List.copyOf(snapshots); }

    /** Record a day's snapshot (same-day replaces) and reseed the shadow from the newest — the resync rule. */
    public synchronized void recordSnapshot(long day, Map<String, PricePoint> entries, int retentionDays) {
        snapshots.removeIf(s -> s.day() == day);
        snapshots.add(new Snapshot(day, new LinkedHashMap<>(entries)));
        snapshots.sort(Comparator.comparingLong(Snapshot::day));
        int keep = Math.max(1, retentionDays);
        while (snapshots.size() > keep) snapshots.remove(0);
        reseedShadow();
    }

    /** Shadow := the newest snapshot's quantities. Live prices win on recovery; the next snapshot calls this. */
    public synchronized void reseedShadow() {
        shadow.clear();
        Snapshot s = latest();
        shadowSeedDay = s == null ? -1 : s.day();
        if (s != null) s.entries().forEach((k, v) -> shadow.put(k, v.quantity()));
    }

    private void ensureShadowSeeded() {
        Snapshot s = latest();
        if (s != null && shadowSeedDay != s.day()) reseedShadow();
    }

    // ------------------------------------------------------------ shadow pricing (§50 fallback + §51 quotes)

    /** Whether the book knows this item at all. Modded keys (§51.7) always have the reference book. */
    public boolean hasEntry(String itemKey) {
        if (ItemKeys.isModdedKey(itemKey)) return true;
        Snapshot s = latest();
        return s != null && s.entries().containsKey(itemKey);
    }

    /** The mimic price for one item key, or null when the book knows no price for it (flat basis is the caller's last resort). Modded keys price from the reference book. */
    public synchronized Double mimicPrice(String itemKey) {
        if (ItemKeys.isModdedKey(itemKey)) return referencePrice(itemKey);
        Snapshot s = latest();
        if (s == null) return null;
        PricePoint p = s.entries().get(itemKey);
        if (p == null) return null;
        ensureShadowSeeded();
        double q = shadow.getOrDefault(itemKey, p.quantity());
        Double override = priceOverrides.get(itemKey);
        if (override != null) {
            // /setvalue re-anchored this item: the same curve, over the same shadow, from the override anchor.
            return PriceMath.mimicPrice(override, p.quantity(), q, p.elasticity());
        }
        return PriceMath.mimicPrice(p.price(), p.quantity(), q, p.elasticity());
    }

    /**
     * The mimic price evaluated at a SUPPLIED shadow quantity —
     * the federation seam (§M11): follow mode prices from the
     * combined demand pool by evaluating this same curve on
     * (local volume + accepted remote volume) instead of the
     * local shadow alone. Same anchors, same overrides.
     */
    public synchronized Double mimicPriceWithQty(String itemKey, double qty) {
        if (ItemKeys.isModdedKey(itemKey)) {
            Double basis = referenceBasis(itemKey);
            if (basis == null) return null;
            return PriceMath.mimicPrice(basis, REFERENCE_SEED_QTY, qty, REFERENCE_ELASTICITY);
        }
        Snapshot s = latest();
        if (s == null) return null;
        PricePoint p = s.entries().get(itemKey);
        if (p == null) return null;
        Double override = priceOverrides.get(itemKey);
        double anchor = override != null ? override : p.price();
        return PriceMath.mimicPrice(anchor, p.quantity(), qty, p.elasticity());
    }

    /** The anchored curve one key trades on: anchor price, anchor quantity, elasticity, and the CURRENT shadow quantity. */
    public record Curve(double anchorPrice, double anchorQty, double elasticity, double shadowQty) {}

    /**
     * The curve parameters {@link #mimicPrice} evaluates for one
     * key — the identical anchor selection (an admin override
     * re-anchors the snapshot entry; modded keys ride their
     * reference basis at the reference seed/elasticity) — exposed
     * so settlement can integrate the very curve a quote came
     * from (§M23, 0.4.3). Null exactly when mimicPrice is null.
     */
    public synchronized Curve curve(String itemKey) {
        if (ItemKeys.isModdedKey(itemKey)) {
            Double basis = referenceBasis(itemKey);
            if (basis == null) return null;
            return new Curve(basis, REFERENCE_SEED_QTY, REFERENCE_ELASTICITY,
                    referenceShadow.getOrDefault(itemKey, REFERENCE_SEED_QTY));
        }
        Snapshot s = latest();
        if (s == null) return null;
        PricePoint p = s.entries().get(itemKey);
        if (p == null) return null;
        ensureShadowSeeded();
        Double override = priceOverrides.get(itemKey);
        double anchor = override != null ? override : p.price();
        return new Curve(anchor, p.quantity(), p.elasticity(), shadow.getOrDefault(itemKey, p.quantity()));
    }

    /** Shadow stock on hand for one item key (0 when unknown) — buys are bounded by it. Modded keys read the reference shadow (seeded until traded). */
    public synchronized double shadowQty(String itemKey) {
        if (ItemKeys.isModdedKey(itemKey)) {
            return referenceShadow.getOrDefault(itemKey, REFERENCE_SEED_QTY);
        }
        Snapshot s = latest();
        if (s == null || !s.entries().containsKey(itemKey)) return 0;
        ensureShadowSeeded();
        return shadow.getOrDefault(itemKey, s.entries().get(itemKey).quantity());
    }

    /** An import (or a player buy) of qty units draws the shadow supply down. */
    public void shadowImport(String itemKey, int qty) { adjustShadow(itemKey, qty, true); }

    /** An export (or a player sell) of qty units adds to the shadow supply. */
    public void shadowExport(String itemKey, int qty) { adjustShadow(itemKey, qty, false); }

    private synchronized void adjustShadow(String itemKey, int qty, boolean draw) {
        if (ItemKeys.isModdedKey(itemKey)) {
            if (qty <= 0) return;
            double cur = referenceShadow.getOrDefault(itemKey, REFERENCE_SEED_QTY);
            referenceShadow.put(itemKey, draw
                    ? PriceMath.shadowAfterImport(cur, qty)
                    : PriceMath.shadowAfterExport(cur, qty));
            return;
        }
        Snapshot s = latest();
        if (s == null || qty <= 0 || !s.entries().containsKey(itemKey)) return;
        ensureShadowSeeded();
        double cur = shadow.getOrDefault(itemKey, s.entries().get(itemKey).quantity());
        shadow.put(itemKey, draw
                ? PriceMath.shadowAfterImport(cur, qty)
                : PriceMath.shadowAfterExport(cur, qty));
    }

    // ------------------------------------------------------------ the reference book (§51.7)

    /**
     * Inject the config basis: the reference table (registry key →
     * price) and the flat scrap default for unlisted modded items.
     * Keys normalize through ItemKeys; only modded keys are kept.
     * Non-positive prices are dropped.
     */
    public void setReferenceBasis(Map<String, Double> table, double defaultPrice) {
        referencePrices.clear();
        if (table != null) table.forEach((k, v) -> {
            String key = ItemKeys.keyOf(k);
            if (ItemKeys.isModdedKey(key) && v != null && v > 0) referencePrices.put(key, v);
        });
        defaultReferencePrice = Math.max(0, defaultPrice);
    }

    /** Whether this book can price a modded item at all (a listed table or a positive scrap default). */
    public boolean hasReferenceBasis() {
        return defaultReferencePrice > 0 || !referencePrices.isEmpty();
    }

    /** The basis price of one modded key: an admin price override first, then the imported Divinity basis (§M16), then its table price, then the scanned basis (§M21 — a real book entry the registry scan seeded), or the scrap default when unlisted. Null for vanilla keys. */
    public Double referenceBasis(String key) {
        if (!ItemKeys.isModdedKey(key)) return null;
        Double override = priceOverrides.get(key);
        if (override != null) return override;
        Double imported = importedBasis.get(key);
        if (imported != null) return imported;
        Double listed = referencePrices.get(key);
        if (listed != null) return listed;
        Double scanned = scannedBasis.get(key);
        if (scanned != null) return scanned;
        return defaultReferencePrice;
    }

    // ------------------------------------------------------------ admin price overrides + stock (Divinity parity: setvalue / setstock)

    private final Map<String, Double> priceOverrides = new LinkedHashMap<>();

    /** Set (or clear, with a non-positive price) the standing price override for one key — the /setvalue act, persisted in the book. */
    public void setPriceOverride(String key, double price) {
        if (price > 0) priceOverrides.put(key, price);
        else priceOverrides.remove(key);
    }

    /** The standing override for one key, or null. */
    public Double priceOverride(String key) {
        return priceOverrides.get(key);
    }

    // ------------------------------------------------------------ admin bans (§M20: /banitem, /banenchant)

    /** Ban or unban one key (an item key or an enchant: key) — Divinity's ALLOWED toggle as an operator act, persisted in the book. */
    public void setBanned(String key, boolean banned) {
        if (key == null || key.isEmpty()) return;
        if (banned) bannedKeys.add(key);
        else bannedKeys.remove(key);
    }

    /** Whether one key is admin-banned right now: a banned key has no quote and does not trade. */
    public boolean isBanned(String key) {
        return key != null && bannedKeys.contains(key);
    }

    /** Every banned key, in ban order. */
    public Set<String> bannedKeys() { return Set.copyOf(bannedKeys); }

    /** Set one item's shadow stock to an exact value — the /setstock act (modded keys live in the reference shadow). */
    public void setShadowQty(String itemKey, double qty) {
        applyShadow(itemKey, Math.max(0, qty));
    }

    /**
     * The reference quote for one modded key: its basis through the
     * anchored mimic curve over its own shadow — at the seed the
     * quote IS the basis; buys draw the shadow down (price rises),
     * sells add to it (price falls), exactly as snapshot items move.
     * Null for vanilla keys (their tiers are live → snapshot).
     */
    public Double referencePrice(String key) {
        Double basis = referenceBasis(key);
        if (basis == null) return null;
        double q = referenceShadow.getOrDefault(key, REFERENCE_SEED_QTY);
        return PriceMath.mimicPrice(basis, REFERENCE_SEED_QTY, q, REFERENCE_ELASTICITY);
    }

    /** Every key the market can quote: the snapshot's canonical names plus the reference table's registry keys plus the imported basis keys (§M16) plus the scanned basis keys (§M21). */
    public synchronized List<String> tradeableKeys() {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        Snapshot s = latest();
        if (s != null) out.addAll(s.entries().keySet());
        out.addAll(referencePrices.keySet());
        out.addAll(importedBasis.keySet());
        out.addAll(scannedBasis.keySet());
        return List.copyOf(out);
    }

    // ------------------------------------------------------------ §M21 the scanned basis (registry scan seeds)

    /**
     * Add scan-seeded entries (§M21): each lands ONLY where the
     * scanned basis holds no entry yet — putIfAbsent, so a seed
     * can never overwrite a price the book already carries (the
     * service's ModScanMath pass already excluded every priced,
     * banned, and token-duplicate key; this is the store-side
     * half of the same never-overwrite rule, and it is what the
     * rebuild's MODDED_SCAN replay applies). Keys canonicalise
     * through ItemKeys; only modded keys with a positive price
     * land. Returns the keys that actually landed, in input
     * order — the caller event-logs exactly those.
     */
    public List<String> addScannedEntries(Map<String, Double> entries) {
        List<String> landed = new ArrayList<>();
        if (entries == null) return landed;
        entries.forEach((k, v) -> {
            String key = ItemKeys.keyOf(k);
            if (!ItemKeys.isModdedKey(key) || v == null || v <= 0) return;
            if (scannedBasis.putIfAbsent(key, v) == null) landed.add(key);
        });
        return landed;
    }

    /** Every scan-seeded entry (registry key → seed price), in seed order. */
    public Map<String, Double> scannedBasis() { return Map.copyOf(scannedBasis); }

    // ------------------------------------------------------------ §M16 the imported basis (one-time Divinity import)

    private final Map<String, Double> importedBasis = new LinkedHashMap<>();
    private long divinityImportStamp = 0;

    /** Replace the imported basis (the one-time import's enchant/modded table): modded keys only, positive prices only. Persisted in the book — an import is a book fact, not host config. */
    public void setImportedBasis(Map<String, Double> table) {
        importedBasis.clear();
        if (table != null) table.forEach((k, v) -> {
            String key = ItemKeys.keyOf(k);
            if (ItemKeys.isModdedKey(key) && v != null && v > 0) importedBasis.put(key, v);
        });
    }

    public Map<String, Double> importedBasis() { return Map.copyOf(importedBasis); }

    public void markDivinityImported(long stampMillis) { divinityImportStamp = stampMillis; }

    public long divinityImportStamp() { return divinityImportStamp; }

    /**
     * STANDALONE BOOT SEEDING (§M16): players the balance book
     * knows (an import, or the mirroring era's sweeps) who hold
     * no live account get one — live := balance book + any
     * outage-ledger remainder, the ledger folding in exactly as
     * a promotion seed folds it. Returns how many accounts were
     * seeded. Idempotent: seeded players hold live accounts, so
     * a second boot seeds nobody new.
     */
    public int seedStandaloneAccounts() {
        int seeded = 0;
        for (UUID id : allPlayerIds()) {
            PlayerShard s = shard(id);
            if (s.liveAccount) continue;
            if (s.balanceStamp <= 0 && s.ledger <= 0) continue;
            s.live = s.balance + s.ledger;
            s.liveAccount = true;
            s.ledger = 0.0;
            s.settledPeriods.clear();
            saveShard(id, s);
            seeded++;
        }
        return seeded;
    }

    // ------------------------------------------------------------ §51 outage state (market-wide)

    public boolean outageActive() { return outageActive; }

    public long outagePeriod() { return outagePeriod; }

    /**
     * Open a new outage period if none is running (a period with
     * unsettled balances still counts as running — new trades
     * merge into it rather than orphaning unsettled credit).
     */
    public long beginOutageIfNeeded(long day) {
        if (outageActive) return outagePeriod;
        outageActive = true;
        outagePeriod++;
        return outagePeriod;
    }

    /** Close the outage once every positive balance is settled (judged over all shards). */
    public void endOutageIfSettled() {
        if (outageActive && unsettledBalances().isEmpty()) outageActive = false;
    }

    public void logTrade(TradeLogEntry e) {
        tradeLog.add(e);
        while (tradeLog.size() > TRADE_LOG_KEEP) tradeLog.remove(0);
    }

    public List<TradeLogEntry> tradeLog() { return List.copyOf(tradeLog); }

    // ------------------------------------------------------------ player shards: the §51 ledger

    public double ledgerBalance(UUID player) {
        return shard(player).ledger;
    }

    public void ledgerCredit(UUID player, double amount) {
        PlayerShard s = shard(player);
        s.ledger = BackupMarketMath.afterCredit(s.ledger, amount);
        saveShard(player, s);
    }

    /** Debit if covered (BackupMarketMath's never-negative rule); false = refused, balance untouched. */
    public boolean ledgerDebit(UUID player, double cost) {
        PlayerShard s = shard(player);
        if (!BackupMarketMath.canDebit(s.ledger, cost)) return false;
        s.ledger = BackupMarketMath.afterDebit(s.ledger, cost);
        saveShard(player, s);
        return true;
    }

    // ------------------------------------------------------------ player shards: §M26 tax owed

    /** Record (merging same-collector debts) purchase tax owed from a backup-credit buy. */
    public void addTaxOwed(UUID player, TaxOwed owed) {
        if (owed == null || owed.amount() <= 0) return;
        PlayerShard s = shard(player);
        for (int i = 0; i < s.taxOwed.size(); i++) {
            TaxOwed t = s.taxOwed.get(i);
            if (t.factionId().equals(owed.factionId())) {
                s.taxOwed.set(i, new TaxOwed(t.factionId(), owed.factionName(), owed.governmentId(),
                        Math.round((t.amount() + owed.amount()) * 100.0) / 100.0, owed.percent(), owed.day()));
                saveShard(player, s);
                return;
            }
        }
        s.taxOwed.add(owed);
        saveShard(player, s);
    }

    /** Outstanding §M26 tax debts for a player (copy). */
    public List<TaxOwed> taxOwed(UUID player) {
        return List.copyOf(shard(player).taxOwed);
    }

    /** Replace a player's tax debts with the remainder after a collection pass (empty = cleared). */
    public void setTaxOwed(UUID player, List<TaxOwed> remaining) {
        PlayerShard s = shard(player);
        s.taxOwed.clear();
        if (remaining != null) remaining.stream().filter(t -> t.amount() > 0).forEach(s.taxOwed::add);
        saveShard(player, s);
    }

    /** Every player with outstanding tax owed (the settlement sweep's second work list). */
    public List<UUID> playersWithTaxOwed() {
        List<UUID> out = new ArrayList<>();
        for (UUID id : allPlayerIds()) if (!shard(id).taxOwed.isEmpty()) out.add(id);
        return out;
    }

    /** Sell-credit already used by a player on a day (a new day reads as 0). */
    public double soldToday(UUID player, long day) {
        PlayerShard s = shard(player);
        return s.soldDay == day ? s.soldToday : 0.0;
    }

    public void addSoldToday(UUID player, long day, double amount) {
        PlayerShard s = shard(player);
        if (s.soldDay != day) { s.soldToday = 0; s.soldDay = day; }
        s.soldToday += Math.max(0, amount);
        saveShard(player, s);
    }

    // ------------------------------------------------------------ player shards: settlement (global settle-once)

    public boolean isSettled(UUID player) {
        return shard(player).settledPeriods.contains(outagePeriod);
    }

    /** All periods this player has settled (the rebuild differ and tests read the raw set). */
    public Set<Long> settledPeriods(UUID player) {
        return Set.copyOf(shard(player).settledPeriods);
    }

    /** The day this player's sell-credit counter belongs to (-1 = none). */
    public long soldDayOf(UUID player) {
        return shard(player).soldDay;
    }

    /** Drop every cached shard (after an external rewrite of the shard files — candidate promotion — so the next read comes from disk). */
    public void invalidateShardCache() {
        shards.clear();
    }

    /** Positive, not-yet-settled ledger balances of the current period, over ALL shards — the settlement sweep's work list. */
    public Map<UUID, Double> unsettledBalances() {
        Map<UUID, Double> out = new LinkedHashMap<>();
        for (UUID id : allPlayerIds()) {
            PlayerShard s = shard(id);
            if (s.ledger > 0 && !s.settledPeriods.contains(outagePeriod)) out.put(id, s.ledger);
        }
        return out;
    }

    /**
     * Re-read one player's shard from disk before acting on it.
     * Settlement calls this immediately before paying: the settled
     * flag another instance just wrote is seen, and the payment is
     * never made twice.
     */
    public void refreshShard(UUID player) {
        PlayerShard disk = readShardFile(player);
        if (disk == null) return;
        PlayerShard cached = shards.get(player);
        if (cached == null || disk.updated >= cached.updated) shards.put(player, disk);
    }

    /**
     * Mark one player settled for this period and zero their ledger
     * line. Call ONLY after the real deposit succeeded. The flag
     * lands in the player's shard on disk in the same call — the
     * other instance sees it on its next read. The settled amount
     * folds into the balance book in the same write (the deposit is
     * a known real balance change).
     */
    public void markSettled(UUID player, double settledAmount, long nowMillis) {
        PlayerShard s = shard(player);
        s.settledPeriods.add(outagePeriod);
        s.ledger = 0.0;
        if (settledAmount != 0) s.balance += settledAmount;
        s.balanceStamp = Math.max(s.balanceStamp, nowMillis);
        saveShard(player, s, nowMillis);
    }

    // ------------------------------------------------------------ player shards: the §M7 balance book

    /**
     * Fold a balance sweep into the shards: each swept player's
     * book value is replaced and stamped. A shard is only rewritten
     * when its value actually changed — both instances sweep the
     * same underlying book, so equal values must not churn files.
     */
    public void snapshotBalances(Map<UUID, Double> balances, long stampMillis) {
        if (balances == null) return;
        balances.forEach((id, v) -> {
            if (id == null || v == null) return;
            PlayerShard s = shard(id);
            if (Double.compare(s.balance, v) != 0 || s.balanceStamp == 0) {
                s.balance = v;
                s.balanceStamp = stampMillis;
                saveShard(id, s, stampMillis);
            }
        });
    }

    /** The last known real balance of one player from the book (0 when the book has never seen them). */
    public double knownBalance(UUID player) {
        return shard(player).balance;
    }

    public long balanceBookStamp(UUID player) {
        return shard(player).balanceStamp;
    }

    public boolean hasBalanceBook() {
        for (UUID id : allPlayerIds()) if (shard(id).balanceStamp > 0) return true;
        return false;
    }

    /** Fold one settlement into the player's book value: the deposit landed in their real balance, so the last-known value rises by the same amount. */
    public void foldSettlement(UUID player, double amount, long stampMillis) {
        PlayerShard s = shard(player);
        if (amount != 0) s.balance += amount;
        s.balanceStamp = Math.max(s.balanceStamp, stampMillis);
        saveShard(player, s, stampMillis);
    }

    /** Refresh one player's known balance from a live read (after a real-money trade moved it). */
    public void refreshKnownBalance(UUID player, double balance, long stampMillis) {
        PlayerShard s = shard(player);
        s.balance = balance;
        s.balanceStamp = Math.max(s.balanceStamp, stampMillis);
        saveShard(player, s, stampMillis);
    }

    // ------------------------------------------------------------ §M7 promotion state (global, in the market book)

    /** When the current continuous Divinity absence began (0 = not absent). In the shared book: both instances run the same promotion clock. */
    public long outageSinceMillis() { return outageSinceMillis; }

    public void setOutageSinceMillis(long millis) { outageSinceMillis = Math.max(0, millis); }

    public boolean promoted() { return promoted; }

    public long promotedStamp() { return promotedStamp; }

    /** The promoted (forever-mode) live balance of one player — served from their shard, so both instances' economy providers read one book. */
    public double liveBalance(UUID player) {
        return shard(player).live;
    }

    public boolean hasLiveAccount(UUID player) {
        return shard(player).liveAccount;
    }

    public void setLiveBalance(UUID player, double balance) {
        PlayerShard s = shard(player);
        s.live = balance;
        s.liveAccount = true;
        saveShard(player, s);
    }

    public Map<UUID, Double> liveBalances() {
        Map<UUID, Double> out = new LinkedHashMap<>();
        for (UUID id : allPlayerIds()) {
            PlayerShard s = shard(id);
            if (s.liveAccount) out.put(id, s.live);
        }
        return out;
    }

    /**
     * PROMOTION (§M7), the seeding step: every player's live
     * balance becomes (balance book) + (their outage ledger
     * delta), written into their shard; the ledger closes by
     * FOLDING (its deltas are inside the live balances now), and
     * settled flags clear with the period they belonged to. The
     * global promoted flag itself is set by setPromotedFlag —
     * the service flips it once the seeding is on disk.
     */
    public void seedPromotion() {
        for (UUID id : allPlayerIds()) {
            PlayerShard s = shard(id);
            s.live = s.balance + s.ledger;
            s.liveAccount = true;
            s.ledger = 0.0;
            s.settledPeriods.clear();
            saveShard(id, s);
        }
        outageActive = false;
    }

    public void setPromotedFlag(boolean on, long stampMillis) {
        promoted = on;
        promotedStamp = on ? stampMillis : 0;
    }

    /** Handback, per shard, after that player's difference transfer landed: the book value becomes the live value and the live account closes. */
    public void applyHandbackShard(UUID player, long stampMillis) {
        PlayerShard s = shard(player);
        s.balance = s.live;
        s.balanceStamp = stampMillis;
        s.live = 0.0;
        s.liveAccount = false;
        saveShard(player, s, stampMillis);
    }

    /** Handback abort, per already-transferred shard: restore the live balance from the (already-updated) book value so the promoted book stays whole. */
    public void restoreLiveShard(UUID player) {
        PlayerShard s = shard(player);
        s.live = s.balance;
        s.liveAccount = true;
        saveShard(player, s);
    }

    /** Anything Divinity-derived on file: a price snapshot, any balance-book entry, or an open outage. With none of these the market cannot open and cannot promote — it has nothing to stand on. */
    public boolean hasBooks() {
        return latest() != null || hasBalanceBook() || outageActive;
    }

    /**
     * MONEY history on file: a balance-book entry or an open
     * outage. Startup promotion (§M7) requires this — a price
     * book alone (e.g. a federated seed, §M11) is not a basis to
     * become an economy on: it says nothing about anyone's money.
     */
    public boolean hasMoneyBooks() {
        return hasBalanceBook() || outageActive;
    }

    // ------------------------------------------------------------ §M25 reserve fund

    /** The reserve balance for a money leg (real = every state but OUTAGE; backup = OUTAGE ledger credit). Signed; negative = net issued. */
    public synchronized double reserveBalance(boolean real) { return real ? reserveReal : reserveBackup; }

    /** Move the reserve by a signed delta (buy price leg +, sell payment -); returns the new balance. Caller saves the book. */
    public synchronized double adjustReserve(boolean real, double delta) {
        if (real) reserveReal += delta; else reserveBackup += delta;
        return reserveBalance(real);
    }

    /** Rebuild application (§M9): set a leg's reserve to its recorded after-value. */
    public synchronized void applyReserve(boolean real, double value) {
        if (real) reserveReal = value; else reserveBackup = value;
    }

    // ------------------------------------------------------------ federation (§M11): the seed marker

    private boolean bookSeeded;

    /** Whether an upstream book seed (§M11) has already been imported — a seed lands once, then the book is the operator's own. */
    public synchronized boolean bookSeeded() { return bookSeeded; }

    public synchronized void markBookSeeded() { bookSeeded = true; }

    // ------------------------------------------------------------ §M9 rebuild application (ONLY the admin rebuild tool calls these)

    /** Set one item's shadow stock to a recorded value (the branch mirrors adjustShadow's: modded keys live in the reference shadow). */
    public void applyShadow(String itemKey, double qty) {
        if (ItemKeys.isModdedKey(itemKey)) { referenceShadow.put(itemKey, qty); return; }
        shadow.put(itemKey, qty);
    }

    /** Set one player's ledger balance to a recorded value. */
    public void applyLedger(UUID player, double balance) {
        PlayerShard s = shard(player);
        s.ledger = balance;
        saveShard(player, s);
    }

    /** Set one player's daily sell-credit to a recorded value. */
    public void applySoldToday(UUID player, long day, double amount) {
        PlayerShard s = shard(player);
        s.soldDay = day;
        s.soldToday = amount;
        saveShard(player, s);
    }

    /** Set one player's balance-book value to a recorded value, stamped. */
    public void applyKnownBalance(UUID player, double balance, long stampMillis) {
        PlayerShard s = shard(player);
        s.balance = balance;
        s.balanceStamp = Math.max(s.balanceStamp, stampMillis);
        saveShard(player, s, stampMillis);
    }

    /** Apply a recorded settlement: the period's flag set, the ledger zeroed, the book value set to its recorded after-value. */
    public void applySettlement(UUID player, long period, double balanceAfter) {
        PlayerShard s = shard(player);
        s.settledPeriods.add(period);
        s.ledger = 0.0;
        s.balance = balanceAfter;
        saveShard(player, s);
    }

    /** Apply a recorded handback: every listed player's book value becomes the recorded value and their live account closes. */
    public void applyHandback(Map<UUID, Double> resultingBalances, long stampMillis) {
        if (resultingBalances != null) resultingBalances.forEach((id, v) -> {
            if (id == null || v == null) return;
            PlayerShard s = shard(id);
            s.balance = v;
            s.balanceStamp = stampMillis;
            s.live = 0.0;
            s.liveAccount = false;
            saveShard(id, s, stampMillis);
        });
        outageActive = false;
    }

    // ------------------------------------------------------------ shard plumbing

    /** Every player id with a shard on disk or in cache. */
    public Set<UUID> allPlayerIds() {
        Set<UUID> out = new HashSet<>(shards.keySet());
        File[] files = playersDir.listFiles((d, n) -> n.endsWith(".yml"));
        if (files != null) {
            for (File f : files) {
                String name = f.getName().substring(0, f.getName().length() - 4);
                try { out.add(UUID.fromString(name)); } catch (IllegalArgumentException ignored) {}
            }
        }
        return out;
    }

    private PlayerShard shard(UUID player) {
        PlayerShard cached = shards.get(player);
        if (cached != null) return cached;
        PlayerShard disk = readShardFile(player);
        PlayerShard s = disk != null ? disk : new PlayerShard();
        shards.put(player, s);
        return s;
    }

    private File shardFile(UUID player) {
        return new File(playersDir, player + ".yml");
    }

    private PlayerShard readShardFile(UUID player) {
        File f = shardFile(player);
        if (!f.isFile()) return null;
        try {
            YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
            Map<String, Object> m = new LinkedHashMap<>();
            for (String k : y.getKeys(false)) m.put(k, y.get(k));
            return PlayerShard.fromMap(m);
        } catch (RuntimeException ignored) {
            return null; // a torn shard reads as absent; the cache copy (if any) stands
        }
    }

    private void saveShard(UUID player, PlayerShard s) {
        saveShard(player, s, System.currentTimeMillis());
    }

    private void saveShard(UUID player, PlayerShard s, long stampMillis) {
        s.updated = Math.max(stampMillis, s.updated + 1); // stamps only move forward, even within one millisecond
        try {
            YamlConfiguration y = new YamlConfiguration();
            s.toMap().forEach(y::set);
            AtomicFiles.saveYaml(y, shardFile(player));
        } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------ market book persistence

    public Map<String, Object> bookToMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Object> snaps = new ArrayList<>();
        for (Snapshot s : snapshots) {
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("day", s.day());
            Map<String, Object> es = new LinkedHashMap<>();
            s.entries().forEach((k, v) -> {
                Map<String, Object> em = new LinkedHashMap<>();
                em.put("price", v.price());
                em.put("quantity", v.quantity());
                em.put("elasticity", v.elasticity());
                es.put(k, em);
            });
            sm.put("entries", es);
            snaps.add(sm);
        }
        m.put("snapshots", snaps);
        m.put("shadow-seed-day", shadowSeedDay);
        m.put("shadow", new LinkedHashMap<>(shadow));
        m.put("outage-period", outagePeriod);
        m.put("outage-active", outageActive);
        List<Object> log = new ArrayList<>();
        for (TradeLogEntry e : tradeLog) {
            Map<String, Object> em = new LinkedHashMap<>();
            em.put("day", e.day());
            em.put("player", e.player());
            em.put("player-id", e.playerId());
            em.put("item", e.item());
            em.put("qty", e.qty());
            em.put("unit", e.unitPrice());
            em.put("delta", e.delta());
            em.put("balance", e.balanceAfter());
            if (e.tax() > 0) {
                em.put("tax", e.tax());
                em.put("tax-faction", e.taxFactionId());
                em.put("tax-faction-name", e.taxFactionName());
            }
            log.add(em);
        }
        m.put("trade-log", log);
        m.put("reference-prices", new LinkedHashMap<>(referencePrices));
        m.put("imported-basis", new LinkedHashMap<>(importedBasis));
        m.put("scanned-basis", new LinkedHashMap<>(scannedBasis));
        m.put("divinity-import-stamp", divinityImportStamp);
        m.put("price-overrides", new LinkedHashMap<>(priceOverrides));
        m.put("banned-keys", new ArrayList<>(bannedKeys));
        m.put("book-seeded", bookSeeded);
        m.put("default-reference-price", defaultReferencePrice);
        m.put("reference-shadow", new LinkedHashMap<>(referenceShadow));
        m.put("outage-since", outageSinceMillis);
        m.put("promoted", promoted);
        m.put("promoted-stamp", promotedStamp);
        m.put("reserve-real", reserveReal);
        m.put("reserve-backup", reserveBackup);
        return m;
    }

    @SuppressWarnings("unchecked")
    public void bookFromMap(Map<String, Object> m) {
        snapshots.clear();
        shadow.clear();
        tradeLog.clear();
        referencePrices.clear();
        importedBasis.clear();
        scannedBasis.clear();
        divinityImportStamp = 0;
        priceOverrides.clear();
        bannedKeys.clear();
        bookSeeded = false;
        referenceShadow.clear();
        defaultReferencePrice = 1.0;
        outageSinceMillis = 0;
        promoted = false;
        promotedStamp = 0;
        reserveReal = 0;
        reserveBackup = 0;
        if (m == null) return;
        if (m.get("snapshots") instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> sm)) continue;
                long day = sm.get("day") instanceof Number n ? n.longValue() : -1;
                Map<String, PricePoint> es = new LinkedHashMap<>();
                if (sm.get("entries") instanceof Map<?, ?> em) {
                    em.forEach((k, v) -> {
                        if (k instanceof String ks && v instanceof Map<?, ?> vm) {
                            es.put(ks, new PricePoint(dnum(vm.get("price")), dnum(vm.get("quantity")), dnum(vm.get("elasticity"))));
                        }
                    });
                }
                if (day >= 0) snapshots.add(new Snapshot(day, es));
            }
            snapshots.sort(Comparator.comparingLong(Snapshot::day));
        }
        shadowSeedDay = m.get("shadow-seed-day") instanceof Number n ? n.longValue() : -1;
        if (m.get("shadow") instanceof Map<?, ?> sm) {
            sm.forEach((k, v) -> { if (k instanceof String ks && v instanceof Number vn) shadow.put(ks, vn.doubleValue()); });
        }
        outagePeriod = m.get("outage-period") instanceof Number n ? n.longValue() : 0;
        outageActive = Boolean.TRUE.equals(m.get("outage-active"));
        if (m.get("trade-log") instanceof List<?> tl) {
            for (Object o : tl) {
                if (!(o instanceof Map<?, ?> em)) continue;
                tradeLog.add(new TradeLogEntry(
                        em.get("day") instanceof Number n ? n.longValue() : -1,
                        String.valueOf(em.get("player")),
                        String.valueOf(em.get("player-id")),
                        String.valueOf(em.get("item")),
                        em.get("qty") instanceof Number n ? n.intValue() : 0,
                        dnum(em.get("unit")), dnum(em.get("delta")), dnum(em.get("balance")),
                        dnum(em.get("tax")),
                        em.get("tax-faction") instanceof String s ? s : null,
                        em.get("tax-faction-name") instanceof String s ? s : null));
            }
            while (tradeLog.size() > TRADE_LOG_KEEP) tradeLog.remove(0);
        }
        if (m.get("reference-prices") instanceof Map<?, ?> rm) {
            rm.forEach((k, v) -> { if (k instanceof String ks && v instanceof Number vn) referencePrices.put(ks, vn.doubleValue()); });
        }
        if (m.get("imported-basis") instanceof Map<?, ?> im) {
            im.forEach((k, v) -> { if (k instanceof String ks && v instanceof Number vn) importedBasis.put(ks, vn.doubleValue()); });
        }
        if (m.get("scanned-basis") instanceof Map<?, ?> sm2) {
            sm2.forEach((k, v) -> { if (k instanceof String ks && v instanceof Number vn) scannedBasis.put(ks, vn.doubleValue()); });
        }
        divinityImportStamp = m.get("divinity-import-stamp") instanceof Number n ? n.longValue() : 0;
        if (m.get("price-overrides") instanceof Map<?, ?> om) {
            om.forEach((k, v) -> { if (k instanceof String ks && v instanceof Number vn) priceOverrides.put(ks, vn.doubleValue()); });
        }
        if (m.get("banned-keys") instanceof List<?> bk) {
            for (Object o : bk) if (o instanceof String ks && !ks.isEmpty()) bannedKeys.add(ks);
        }
        bookSeeded = Boolean.TRUE.equals(m.get("book-seeded"));
        defaultReferencePrice = m.get("default-reference-price") instanceof Number n ? Math.max(0, n.doubleValue()) : 1.0;
        if (m.get("reference-shadow") instanceof Map<?, ?> rsm) {
            rsm.forEach((k, v) -> { if (k instanceof String ks && v instanceof Number vn) referenceShadow.put(ks, vn.doubleValue()); });
        }
        outageSinceMillis = m.get("outage-since") instanceof Number n ? n.longValue() : 0;
        promoted = Boolean.TRUE.equals(m.get("promoted"));
        promotedStamp = m.get("promoted-stamp") instanceof Number n ? n.longValue() : 0;
        reserveReal = dnum(m.get("reserve-real"));
        reserveBackup = dnum(m.get("reserve-backup"));
    }

    private static double dnum(Object v) { return v instanceof Number n ? n.doubleValue() : 0; }

    /** Load the market book (shards load lazily, per player). */
    public synchronized void load() {
        if (!bookFile.isFile()) { bookMtime = -1; return; }
        try {
            YamlConfiguration y = YamlConfiguration.loadConfiguration(bookFile);
            bookFromMap(toPlainMap(y));
            bookMtime = bookFile.lastModified();
        } catch (RuntimeException ignored) {
            // A torn or foreign file loads as the empty book — the next snapshot rebuilds it.
        }
    }

    /**
     * Convert a YAML section tree into plain nested Maps/Lists —
     * Bukkit's own accessors hand back MemorySections (or, with
     * getValues(true), a flattened dot-path map), neither of which
     * the book encoding reads. List elements already arrive as
     * Maps from SnakeYAML; sections are converted recursively.
     */
    public static Map<String, Object> toPlainMap(org.bukkit.configuration.ConfigurationSection section) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : section.getKeys(false)) {
            if (section.isConfigurationSection(k)) {
                out.put(k, toPlainMap(section.getConfigurationSection(k)));
            } else if (section.isList(k)) {
                List<Object> list = new ArrayList<>();
                for (Object o : section.getList(k)) {
                    list.add(o instanceof org.bukkit.configuration.ConfigurationSection cs ? toPlainMap(cs) : o);
                }
                out.put(k, list);
            } else {
                out.put(k, section.get(k));
            }
        }
        return out;
    }

    /**
     * The cross-server read discipline: if the other instance has
     * written the market book since this instance loaded it (mtime
     * moved), reload before reading or mutating — one book, two
     * doors, each door seeing the other's work on its next read.
     */
    public synchronized void reloadBookIfChanged() {
        if (!bookFile.isFile()) return;
        long mt = bookFile.lastModified();
        if (mt != bookMtime) load();
    }

    /** Save the market book (shards save themselves at mutation time). */
    public synchronized void save() {
        try {
            YamlConfiguration y = new YamlConfiguration();
            bookToMap().forEach(y::set);
            AtomicFiles.saveYaml(y, bookFile);
            bookMtime = bookFile.lastModified();
        } catch (Exception ignored) {}
    }
}
