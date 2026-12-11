package com.argutus.market.service;

import com.argutus.market.economy.EconomyPort;
import com.argutus.market.event.EventData;
import com.argutus.market.event.EventLogPort;
import com.argutus.market.event.MarketEvent;
import com.argutus.market.event.NoOpEventLog;
import com.argutus.market.logic.BackupMarketMath;
import com.argutus.market.logic.ItemKeys;
import com.argutus.market.logic.MarketTaxMath;
import com.argutus.market.logic.PriceMath;
import com.argutus.market.store.SharedMarketStore;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * The market's internal service layer (SPEC §M4–§M7): every
 * /market subcommand is a thin skin over this class, and all
 * money movement in the plugin flows through it. Bukkit-free —
 * the host supplies the day index, the clock, player names and
 * the gathered balance sweeps; item delivery stays with the
 * command layer, exactly as the NPCs original split it.
 *
 * THE LIFECYCLE (§M7). The market is based on DivinityEconomy
 * and mirrors it while it lives; it must also be able to outlive
 * it forever (Tyler's survival requirement, 2026-12-06):
 *
 *   MIRRORING — Divinity live. Prices are Divinity's (live →
 *     the book's snapshot cache), money is Divinity money, the
 *     shadow books (prices + balances) keep refreshing.
 *   OUTAGE — Divinity down. The §51 ledger market runs against
 *     the price book, indefinitely. No expiry.
 *   PROMOTED — forever mode. Divinity absent at startup, or
 *     absent continuously past the promotion threshold: the
 *     shadow books become the live books — prices serve from
 *     the price book and this plugin IS the Vault economy,
 *     seeded from the balance book + ledger deltas. STICKY:
 *     Divinity returning changes nothing; only an admin
 *     handback (§M7) leaves this state.
 *   CLOSED — Divinity absent and no Divinity-derived books
 *     exist (a fresh server it never ran on). The market cannot
 *     invent prices or balances, so it does not open.
 *
 * If Divinity returns during OUTAGE (before promotion), the
 * ledger settles into real balances exactly once per player —
 * globally, across both server instances, because the settled
 * flags live in the shared per-player shards (§M8).
 */
public final class MarketService {

    public enum State { MIRRORING, OUTAGE, PROMOTED, CLOSED }

    /**
     * Host-tunable numbers (config-backed; the defaults are the
     * §50/§51/§M7 values, not inventions).
     */
    public record Settings(double dailySellCap, int maxQty, int snapshotRetentionDays,
                           long promotionThresholdMillis, long balanceSnapshotIntervalMillis) {
        public static Settings defaults() {
            return new Settings(400, 640, 7, 24L * 3_600_000L, 5L * 60_000L);
        }
    }

    /** The host's hands for the two transitions that touch the server: registering/unregistering this plugin as the Vault economy. */
    public interface LifecycleHook {
        void onPromoted();
        void onHandback();
    }

    /**
     * A judged trade: the numbers a confirm prompt shows and an
     * execution re-derives. {@code tax} is the §M24 faction
     * purchase fee judged ON TOP of {@code total} (0 on every
     * non-buy judgement and whenever no faction collects);
     * {@code total} itself never includes it, so settlement math
     * and historical totals are untouched.
     */
    public record Judgement(boolean ok, String refusal, int qty, double unitPrice, double total, boolean realMoney,
                            double tax, String taxFactionName, double taxOwed) {
        public Judgement(boolean ok, String refusal, int qty, double unitPrice, double total, boolean realMoney,
                         double tax, String taxFactionName) {
            this(ok, refusal, qty, unitPrice, total, realMoney, tax, taxFactionName, 0);
        }
        public Judgement(boolean ok, String refusal, int qty, double unitPrice, double total, boolean realMoney) {
            this(ok, refusal, qty, unitPrice, total, realMoney, 0, null, 0);
        }
        static Judgement refuse(String why) { return new Judgement(false, why, 0, 0, 0, false); }
        /** What the buyer actually pays: price + purchase tax. */
        public double grandTotal() { return total + tax; }
    }

    /**
     * An executed trade's outcome; the command layer renders it
     * and moves the physical items. {@code tax} is the §M24 fee
     * actually COLLECTED into the faction treasury (0 when none
     * applied, and 0 when collection failed and the fee was
     * refunded — {@code taxRefunded} says which).
     */
    public record TradeOutcome(boolean ok, String refusal, int qty, double unitPrice, double total, double balanceAfter, boolean realMoney,
                               double tax, String taxFactionName, boolean taxRefunded, double taxOwed) {
        public TradeOutcome(boolean ok, String refusal, int qty, double unitPrice, double total, double balanceAfter, boolean realMoney,
                            double tax, String taxFactionName, boolean taxRefunded) {
            this(ok, refusal, qty, unitPrice, total, balanceAfter, realMoney, tax, taxFactionName, taxRefunded, 0);
        }
        public TradeOutcome(boolean ok, String refusal, int qty, double unitPrice, double total, double balanceAfter, boolean realMoney) {
            this(ok, refusal, qty, unitPrice, total, balanceAfter, realMoney, 0, null, false, 0);
        }
        static TradeOutcome refuse(String why) { return new TradeOutcome(false, why, 0, 0, 0, 0, false); }
    }

    /**
     * The §M24 purchase-tax context for one buy, resolved by the
     * HOST from the buyer's location (this layer is Bukkit-free):
     * the claim-owning faction where the buyer stands and the
     * percent its government collects. Null context = wilderness,
     * no Factions, or a zero rate — no fee, exactly the pre-0.4.4
     * trade.
     */
    public record PurchaseTax(UUID factionId, String factionName, String governmentId, double percent) {}

    /** The host's hand for paying a collected fee into the faction treasury; true only when it landed. */
    public interface TaxCollector {
        boolean collect(PurchaseTax tax, double fee);
    }

    public record HandbackResult(boolean ok, String message, int playersTransferred) {}

    private final SharedMarketStore store;
    private final EconomyPort economy;
    private final Settings settings;
    private final Logger logger;
    private final LifecycleHook hook;
    private final EventLogPort events;
    private State state = State.CLOSED;
    private boolean tradingEnabled = true;
    private long lastSweepMillis = 0;

    public MarketService(SharedMarketStore store, EconomyPort economy, Settings settings, Logger logger, LifecycleHook hook) {
        this(store, economy, settings, logger, hook, new NoOpEventLog());
    }

    public MarketService(SharedMarketStore store, EconomyPort economy, Settings settings, Logger logger,
                         LifecycleHook hook, EventLogPort events) {
        this.store = store;
        this.economy = economy;
        this.settings = settings;
        this.logger = logger;
        this.hook = hook;
        this.events = events;
    }

    public EventLogPort events() { return events; }

    /**
     * Remember a committed act (§M9). Emission happens AFTER the
     * store commit and can never fail it — the log authorizes
     * nothing and the store's word stands on its own.
     */
    /** Federation happenings (§M11) are committed acts too: the host writes them into the same event log. */
    public void noteExternalEvent(String type, Map<String, String> data) {
        emit(type, data, System.currentTimeMillis());
    }

    private void emit(String type, Map<String, String> data, long nowMillis) {
        try { events.append(type, data, nowMillis); }
        catch (RuntimeException ignored) {}
    }

    private static Map<String, String> data(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    public State state() { return state; }

    // ------------------------------------------------------------ the master trading gate (mirror deployments)

    /** The refusal every trade path returns while the trading gate is off — plain, and the same at every door. */
    public static final String TRADING_OFF_REFUSAL =
            "Argutus Market is mirroring — trading still runs through the live market for now.";

    /**
     * The master trading gate (config {@code market.trading-enabled},
     * default TRUE — a fresh install trades out of the box). A
     * MIRROR deployment turns it off: mirroring, the balance
     * sweeps, the price feed, federation and promotion evaluation
     * all keep running (the mirror stays warm, and if Divinity
     * dies the promotion still fires — status then reports
     * promoted-but-gated), but every trade execution choke point
     * in this class refuses BEFORE any state is touched. A
     * refusal is not an economic act: no balance, ledger, book,
     * or event-log entry moves. Without this gate a mirror
     * deployment would trade modded items in real money alongside
     * the live market — two modded markets, two books.
     */
    public void setTradingEnabled(boolean enabled) { this.tradingEnabled = enabled; }

    public boolean tradingEnabled() { return tradingEnabled; }

    /** The gate refusal, or null when trading is on. Checked FIRST in every judge/execute/transfer core below. A provider conflict (§M16) outranks the mirror gate: its message names the actual problem. */
    private String tradingRefusal() {
        if (providerBlockRefusal != null) return providerBlockRefusal;
        return tradingEnabled ? null : TRADING_OFF_REFUSAL;
    }

    // ------------------------------------------------------------ standalone mode + the provider conflict (§M16)

    private boolean standaloneMode;
    private String providerBlockRefusal;

    /**
     * STANDALONE MODE (config market.economy-mode, 0.3.0): the
     * market IS the economy from boot — no Divinity liveness, no
     * mirroring passes, no outage clock, no promotion threshold.
     * The state pins to PROMOTED (the live book is the economy's
     * book; the Vault face serves it) and the host registers the
     * provider through the lifecycle hook at startup. Divinity
     * survives only as the one-time import's source.
     */
    public void setStandaloneMode(boolean standalone) { this.standaloneMode = standalone; }

    public boolean standaloneMode() { return standaloneMode; }

    /**
     * The provider conflict (§M16): standalone mode with another
     * Vault economy registered and no take-over ordered. The
     * market stays read-only — every trade refuses with this
     * text — rather than hijacking the registration or (worse)
     * trading against a book that isn't the economy's.
     */
    public void setProviderBlocked(String refusal) { this.providerBlockRefusal = refusal; }

    public boolean providerBlocked() { return providerBlockRefusal != null; }

    public boolean economyLive() { return economy.marketLive(); }

    public SharedMarketStore store() { return store; }

    public EconomyPort economy() { return economy; }

    // ------------------------------------------------------------ lifecycle (§M7)

    /** Decide the opening state once, at enable. */
    public void onStartup(long nowMillis) {
        store.reloadBookIfChanged();
        if (standaloneMode) {
            // §M16: the market is the economy from boot. Known
            // balances (the import, or the mirroring era's books)
            // become live accounts; the provider registration is
            // the host's side of the hook (subject to its
            // conflict decision — a blocked market still opens
            // read-only rather than not at all).
            int seeded = store.seedStandaloneAccounts();
            state = State.PROMOTED;
            hook.onPromoted();
            if (seeded > 0) {
                emit(MarketEvent.STANDALONE_START, data(
                        "seeded", String.valueOf(seeded),
                        "balances", EventData.encodeBalances(store.liveBalances())), nowMillis);
            }
            logger.warning("ArgutusMarket: STANDALONE mode — this plugin is the economy ("
                    + store.liveBalances().size() + " live accounts"
                    + (seeded > 0 ? ", " + seeded + " seeded from the balance book" : "")
                    + "). DivinityEconomy is not consulted; it survives only as the one-time import's source.");
            return;
        }
        if (store.promoted()) {
            // Sticky across restarts: a promoted market re-promotes on
            // enable even if Divinity is standing right there.
            state = State.PROMOTED;
            hook.onPromoted();
            logger.warning("ArgutusMarket: FOREVER MODE resumed — this plugin is the economy (promoted "
                    + new java.util.Date(store.promotedStamp()) + "). DivinityEconomy's return changes nothing; only /market handback hands back.");
            return;
        }
        if (economy.marketLive()) {
            state = State.MIRRORING;
            return;
        }
        if (store.hasMoneyBooks()) {
            promote(nowMillis, "DivinityEconomy is absent at startup and Divinity-derived books exist");
            return;
        }
        state = State.CLOSED;
        logger.info("ArgutusMarket: no DivinityEconomy and no price/balance books yet — the market stays closed until DivinityEconomy has run (its prices and balances are the only basis this market has).");
    }

    /** The per-tick transition pass. Cross-instance first: the shared book's promoted flag binds both doors. */
    public void evaluate(long nowMillis) {
        store.reloadBookIfChanged();
        if (standaloneMode) return; // §M16: no lifecycle to evaluate — the market is the economy, permanently
        if (store.promoted() && state != State.PROMOTED) {
            state = State.PROMOTED;
            hook.onPromoted();
            logger.warning("ArgutusMarket: FOREVER MODE — the shared book was promoted (by this or the sister instance); this plugin is the economy now.");
            return;
        }
        if (!store.promoted() && state == State.PROMOTED) {
            // A handback landed on the sister instance: follow it.
            hook.onHandback();
            state = economy.marketLive() ? State.MIRRORING : State.OUTAGE;
            if (state == State.OUTAGE && store.outageSinceMillis() == 0) store.setOutageSinceMillis(nowMillis);
            store.save();
            return;
        }
        switch (state) {
            case MIRRORING -> {
                if (!economy.marketLive()) {
                    state = State.OUTAGE;
                    if (store.outageSinceMillis() == 0) {
                        store.setOutageSinceMillis(nowMillis);
                        store.save();
                    }
                    logger.warning("ArgutusMarket: DivinityEconomy is down — OUTAGE mode: the backup market runs on the price book + ledger until Divinity returns or the promotion threshold passes.");
                }
            }
            case OUTAGE -> {
                if (economy.marketLive()) {
                    state = State.MIRRORING;
                    store.setOutageSinceMillis(0);
                    store.save();
                    logger.info("ArgutusMarket: DivinityEconomy is back — MIRRORING; the outage ledger settles exactly once.");
                } else if (store.outageSinceMillis() > 0
                        && nowMillis - store.outageSinceMillis() >= settings.promotionThresholdMillis()) {
                    promote(nowMillis, "DivinityEconomy has been absent past the promotion threshold");
                }
            }
            case CLOSED -> {
                if (economy.marketLive()) state = State.MIRRORING;
            }
            case PROMOTED -> { /* sticky: nothing automatic leaves forever mode */ }
        }
    }

    private void promote(long nowMillis, String why) {
        store.seedPromotion();
        store.setPromotedFlag(true, nowMillis);
        store.setOutageSinceMillis(0);
        store.save();
        state = State.PROMOTED;
        hook.onPromoted();
        emit(MarketEvent.PROMOTION, data("live-accounts", String.valueOf(store.liveBalances().size())), nowMillis);
        logger.warning("ArgutusMarket: FOREVER MODE — PROMOTED. " + why + ". Prices serve from the price book; player balances are the balance book + outage ledger, now live. This is sticky: only an admin /market handback returns the economy to DivinityEconomy.");
    }

    /**
     * HANDBACK (§M7): the one road out of forever mode, and it is
     * manual on purpose. Divinity must be live. This plugin first
     * unregisters as the Vault economy (so Vault resolves to
     * Divinity again), then transfers, per player, the difference
     * between their live balance and the balance book's last
     * Divinity-known value; each landed transfer folds into the
     * book at once, so an aborted handback retries only the
     * remainder. Any failure re-registers this plugin and stays
     * PROMOTED — no split-brain money, ever.
     */
    public HandbackResult handback(long nowMillis) {
        if (standaloneMode) return new HandbackResult(false, "Standalone mode: there is no DivinityEconomy to hand the economy back to — this market IS the economy by configuration. Handback exists only in legacy-mirror mode.", 0);
        if (state != State.PROMOTED) return new HandbackResult(false, "The market is not in forever mode — nothing to hand back.", 0);
        if (!economy.marketLive()) return new HandbackResult(false, "DivinityEconomy is not live — there is nothing to hand the economy back to. Handback refused; forever mode continues.", 0);
        hook.onHandback(); // Vault resolves to Divinity from here
        java.util.List<UUID> transferred = new java.util.ArrayList<>();
        Map<UUID, Double> resulting = new LinkedHashMap<>();
        for (UUID id : store.allPlayerIds()) {
            if (!store.hasLiveAccount(id)) continue;
            double live = store.liveBalance(id);
            double diff = live - store.knownBalance(id);
            boolean landed = Math.abs(diff) < 1e-9
                    || (diff > 0 ? economy.deposit(id, diff) : economy.withdraw(id, -diff));
            if (!landed) {
                for (UUID done : transferred) store.restoreLiveShard(done);
                hook.onPromoted(); // resume forever mode; the promoted book is whole again
                return new HandbackResult(false, "Handback aborted: a balance transfer into DivinityEconomy failed; forever mode resumes with every balance intact. Fix the economy and run handback again — only the untransferred remainder will move.", transferred.size());
            }
            store.applyHandbackShard(id, nowMillis);
            transferred.add(id);
            resulting.put(id, live);
        }
        store.setPromotedFlag(false, 0);
        store.save();
        state = State.MIRRORING;
        emit(MarketEvent.HANDBACK, data("balances", EventData.encodeBalances(resulting)), nowMillis);
        logger.warning("ArgutusMarket: HANDBACK complete — " + transferred.size() + " player balances transferred into DivinityEconomy; MIRRORING resumed.");
        return new HandbackResult(true, "Handback complete: " + transferred.size() + " player balances now stand in DivinityEconomy, and the market mirrors it again.", transferred.size());
    }

    // ------------------------------------------------------------ the one-time Divinity import (§M16)

    public record ImportResult(boolean ok, String refusal, int priceEntries, int enchantEntries,
                               int balances, boolean balancesRead) {
        static ImportResult refuse(String why) { return new ImportResult(false, why, 0, 0, 0, false); }
    }

    /**
     * `/market import divinity` (§M16): the ONLY Divinity read
     * left in standalone mode, and a deliberate admin act — never
     * a tick, never a sweep. It reads Divinity's tables and
     * userdata ONCE through the source seam and seeds the
     * Argutus books from them:
     *
     *   materials → a price snapshot for today (the book's
     *     vanilla basis — at seed, book quotes EQUAL Divinity's
     *     table quotes, the import-fidelity rule);
     *   enchants → the persisted imported basis (the reference
     *     class's Divinity leg);
     *   userdata balances → the balance book, to the cent; in
     *     standalone mode they also become live accounts at
     *     once (Argutus owns the money from the import on).
     *
     * IDEMPOTENCE: an import over a book that already holds
     * player money (a balance book or live accounts) refuses —
     * re-running must never silently overwrite balances that
     * trading may have moved since. `force` is the operator's
     * explicit override; a forced import re-seeds from Divinity
     * wholesale. The import is event-logged with its full
     * payload, so the rebuild tool replays it exactly.
     */
    public ImportResult importDivinity(com.argutus.market.economy.DivinityDataSource source,
                                       boolean force, long day, long nowMillis) {
        if (!force && (store.hasBalanceBook() || !store.liveBalances().isEmpty())) {
            return ImportResult.refuse("The books already hold player balances (an earlier import, live accounts, or the mirroring era's sweeps) — re-running the import would overwrite money that may have moved since. Run /market import divinity force if overwriting from Divinity is really intended.");
        }
        Map<String, EconomyPort.LiveEntry> materials;
        Map<String, EconomyPort.LiveEntry> enchants;
        Map<UUID, Double> balances;
        boolean balancesRead;
        try {
            materials = new LinkedHashMap<>(source.materials());
            // §M20: Divinity's variant tables fold into the same
            // snapshot — potion tokens (AWKWARD_POTION…) and
            // spawner tokens (BOGGED_SPAWNER…) are book keys in
            // their own right, priced exactly as Divinity priced
            // them; the materials table never carries their keys,
            // so the fold cannot collide.
            source.potions().forEach(materials::putIfAbsent);
            source.entities().forEach(materials::putIfAbsent);
            enchants = source.enchants();
            balances = source.balances();
            balancesRead = source.balancesReadable();
        } catch (RuntimeException unreadable) {
            return ImportResult.refuse("DivinityEconomy's data could not be read (" + unreadable.getMessage() + ") — nothing was imported.");
        }
        if (materials.isEmpty() && enchants.isEmpty() && balances.isEmpty()) {
            return ImportResult.refuse("Nothing readable was found in DivinityEconomy's data (no priced materials, no priced enchants, no readable userdata balances) — nothing was imported.");
        }
        if (!materials.isEmpty()) {
            Map<String, SharedMarketStore.PricePoint> pts = new LinkedHashMap<>();
            materials.forEach((k, v) -> pts.put(k, new SharedMarketStore.PricePoint(v.price(), v.quantity(), v.elasticity())));
            store.recordSnapshot(day, pts, settings.snapshotRetentionDays());
        }
        if (!enchants.isEmpty()) {
            Map<String, Double> basis = new LinkedHashMap<>();
            enchants.forEach((k, v) -> { if (v.price() > 0) basis.put(k, v.price()); });
            store.setImportedBasis(basis);
        }
        if (!balances.isEmpty()) {
            store.snapshotBalances(balances, nowMillis);
            if (standaloneMode) {
                // Argutus owns the money from the import on: the
                // imported balances ARE the live balances.
                balances.forEach((id, v) -> { if (id != null && v != null) store.setLiveBalance(id, v); });
            }
        }
        store.markDivinityImported(nowMillis);
        store.save();
        Map<String, double[]> encPrices = new LinkedHashMap<>();
        materials.forEach((k, v) -> encPrices.put(k, new double[]{v.price(), v.quantity(), v.elasticity()}));
        Map<String, double[]> encEnchants = new LinkedHashMap<>();
        enchants.forEach((k, v) -> encEnchants.put(k, new double[]{v.price(), v.quantity(), v.elasticity()}));
        emit(MarketEvent.DIVINITY_IMPORT, data(
                "day", String.valueOf(day),
                "prices", EventData.encodePrices(encPrices),
                "enchants", EventData.encodePrices(encEnchants),
                "balances", EventData.encodeBalances(balances),
                "balances-read", balancesRead ? "1" : "0",
                "standalone", standaloneMode ? "1" : "0",
                "forced", force ? "1" : "0"), nowMillis);
        logger.warning("ArgutusMarket: Divinity import complete — " + materials.size() + " item prices, "
                + enchants.size() + " enchant prices, " + balances.size() + " player balances"
                + (balancesRead ? "" : " (userdata balances were NOT readable — prices only)")
                + (force ? " [forced]" : "") + ". DivinityEconomy is not read again unless an admin imports again.");
        return new ImportResult(true, null, materials.size(), enchants.size(), balances.size(), balancesRead);
    }

    // ------------------------------------------------------------ doors and quotes

    /**
     * The door check (NPCs §51 gateError, re-stated for the
     * lifecycle): the refusal text, or null when the door is open.
     * Opening during an OUTAGE starts the outage bookkeeping.
     */
    public String gateError(long day) {
        store.reloadBookIfChanged();
        switch (state) {
            case MIRRORING, PROMOTED -> { return null; }
            case OUTAGE -> {
                if (store.latest() == null && !store.hasReferenceBasis())
                    return "§cNo price backup exists yet — the backup market has no snapshot to trade against.";
                store.beginOutageIfNeeded(day);
                store.save();
                return null;
            }
            default -> {
                return "§cThe market is closed — it is based on DivinityEconomy, and no Divinity prices or balances exist on this server yet.";
            }
        }
    }

    /** The per-item refusal when this item class may not trade right now, or null when it may. */
    public String itemGateError(String key) {
        if (store.isBanned(key)) return "§c" + key + " is banned from the market by an admin — it does not trade.";
        boolean modded = ItemKeys.isModdedKey(key);
        if (BackupMarketMath.accessOpen(state == State.MIRRORING, modded)) return null;
        return "§eDivinityEconomy is live — §f" + key + "§e trades at §f/backupmarket§e (Divinity's own). This market takes modded items (which Divinity never prices) at any time.";
    }

    public boolean tradeableNow(String key) {
        return BackupMarketMath.accessOpen(state == State.MIRRORING, ItemKeys.isModdedKey(key));
    }

    /** Money moves in real balances in every state but OUTAGE (in PROMOTED the real balances are this plugin's own Vault book). */
    public boolean realMoneyLeg() {
        return state != State.OUTAGE;
    }

    /**
     * §M22: the daily sell cap's remaining headroom for one
     * player — the ONE rule every sell judge consults, so the
     * sites cannot drift. The cap is the §51 OUTAGE brake: it
     * bounds the backup-credit (IOU) a player can earn selling
     * into the backup per day. A sale that settles in real money
     * (every state but OUTAGE) is outside its scope entirely —
     * unbounded headroom here, and the executes never feed the
     * sold-today counter for real-money sales, so a real-money
     * /sellall cannot burn the outage brake (the 2026-12-07
     * live incident: a standalone /sellall filled the counter
     * and the next /sell refused at "Daily sell cap reached").
     */
    private double dailySellCapHeadroom(UUID player, long day) {
        return realMoneyLeg() ? Double.POSITIVE_INFINITY
                : BackupMarketMath.sellCreditHeadroom(store.soldToday(player, day), settings.dailySellCap());
    }

    /** The §50 resolution for one item: live Divinity price (while mirroring) → snapshot shadow → reference quote → null (the caller's flat basis is the last resort). */
    public Double quote(String key) {
        Double live = state == State.MIRRORING ? economy.livePrice(key) : null;
        return PriceMath.selectReference(live, store.mimicPrice(key), store.referencePrice(key));
    }

    /** The book quote player trades execute at (NPCs §51: trades price off the shadow book, scales applied). In follow mode (§M11) the quote is the mimic curve on the federation's combined demand pool, bounded. A banned key (§M20) has no quote at all — Divinity's ALLOWED=false removes the item from its market the same way. */
    public Double bookQuote(String key) {
        if (store.isBanned(key)) return null;
        Double local = store.mimicPrice(key);
        if (local == null || trendSource == null) return local;
        double remoteNet = trendSource.netRemoteVolume(key);
        if (remoteNet == 0) return local;
        double combinedQty = com.argutus.market.logic.TrendMath.combinedQty(store.shadowQty(key), remoteNet);
        Double combined = store.mimicPriceWithQty(key, combinedQty);
        if (combined == null) return local;
        return com.argutus.market.logic.TrendMath.boundedPrice(local, combined, trendInfluenceCap);
    }

    /** Federation trend input (§M11): set by the host when federation is configured; null = no federation pricing. */
    public interface TrendSource {
        double netRemoteVolume(String itemKey);
        void recordTrade(String itemKey, int qty, boolean buy);
    }

    private TrendSource trendSource;
    private double trendInfluenceCap = 0.05;

    public void setTrendSource(TrendSource source, double influenceCapFraction) {
        this.trendSource = source;
        this.trendInfluenceCap = Math.max(0, influenceCapFraction);
    }

    private void recordTrend(String key, int qty, boolean buy) {
        if (trendSource != null) trendSource.recordTrade(key, qty, buy);
    }

    // ------------------------------------------------------------ §M24 faction purchase tax (0.4.4)

    private TaxCollector taxCollector;

    /** Host wiring for the §M24 fee's treasury leg; unset = a judged fee can never collect, so it refunds (never destroys). */
    public void setTaxCollector(TaxCollector collector) {
        this.taxCollector = collector;
    }

    /**
     * The fee a buy judgement carries at the uniform rate
     * (§M26). On the real-money leg it is charged on top now.
     * On the backup-credit leg it is NOT charged from IOU credit
     * (paying a treasury real coin out of IOU would mint) — it
     * is judged as tax OWED, shown in the confirm, recorded
     * against the buyer at execution, and collected from their
     * real balance when real money returns. Never minted,
     * never burned, never quietly waived.
     */
    private static double purchaseFee(PurchaseTax tax, double total) {
        if (tax == null) return 0;
        return MarketTaxMath.fee(total, tax.percent());
    }

    /**
     * Collect a player's outstanding §M26 tax debts from their
     * REAL balance, paying each collector faction. Partial
     * collection is honest: what the balance covers lands, the
     * remainder stays owed. A collector leg that fails refunds
     * the withdrawal and the debt stands. Returns the total
     * collected. Real-money states only — in OUTAGE there is no
     * real balance to collect from.
     */
    public double collectOwedTax(UUID player, String playerName, long day, long nowMillis) {
        if (!realMoneyLeg()) return 0;
        var owed = store.taxOwed(player);
        if (owed.isEmpty()) return 0;
        double collectedTotal = 0;
        var remaining = new java.util.ArrayList<SharedMarketStore.TaxOwed>();
        for (var debt : owed) {
            double pay = Math.min(debt.amount(), Math.max(0, Math.floor(economy.balance(player) * 100.0) / 100.0));
            boolean landed = false;
            if (pay > 0 && economy.withdraw(player, pay)) {
                PurchaseTax ctx = null;
                try {
                    ctx = new PurchaseTax(UUID.fromString(debt.factionId()), debt.factionName(),
                            debt.governmentId(), debt.percent());
                } catch (IllegalArgumentException bad) { /* unparseable collector: refund below, debt stands */ }
                landed = ctx != null && taxCollector != null && taxCollector.collect(ctx, pay);
                if (!landed) {
                    if (!economy.deposit(player, pay)) {
                        logger.severe("ArgutusMarket: owed purchase tax of " + fmt(pay) + " to "
                                + debt.factionName() + " could neither collect nor refund to " + playerName
                                + " - operator action needed.");
                    }
                    pay = 0;
                }
            } else {
                pay = 0;
            }
            if (pay > 0) {
                collectedTotal += pay;
                logger.info("ArgutusMarket: collected owed purchase tax " + fmt(pay) + " from " + playerName
                        + " to " + debt.factionName() + " (outage debt, §M26).");
                emit(MarketEvent.TRADE_BUY, data(
                        "player", player.toString(), "name", playerName, "item", "TAX_OWED_COLLECTED",
                        "qty", "0", "unit", "0", "total", "0", "real", "1", "day", String.valueOf(day),
                        "tax", EventData.num(pay), "tax-faction", debt.factionId(),
                        "tax-faction-name", debt.factionName(), "tax-percent", EventData.num(debt.percent()),
                        "balance-after", EventData.num(economy.balance(player))), nowMillis);
            }
            double left = Math.round((debt.amount() - pay) * 100.0) / 100.0;
            if (left > 0) remaining.add(new SharedMarketStore.TaxOwed(debt.factionId(), debt.factionName(),
                    debt.governmentId(), left, debt.percent(), debt.day()));
        }
        store.setTaxOwed(player, remaining);
        if (collectedTotal > 0) store.refreshKnownBalance(player, economy.balance(player), nowMillis);
        return collectedTotal;
    }

    public Double buyUnit(String key) {
        Double q = bookQuote(key);
        return q == null ? null : BackupMarketMath.playerBuyUnit(q, economy.buyScale());
    }

    public Double sellUnit(String key) {
        Double q = bookQuote(key);
        return q == null ? null : BackupMarketMath.playerSellUnit(q, economy.sellScale());
    }

    // ------------------------------------------------------------ §M23 curve-integrated settlement (0.4.3)

    /**
     * The §M23 settlement total for trading {@code qty} units of
     * {@code key} BEFORE the economy port's scale: the integral
     * of the item's own anchored curve over the shadow travel
     * the trade causes — a sell adds the full quantity to the
     * shadow, a buy draws it down by the full traded quantity
     * (the curve below the book's display floor is real scarcity
     * pricing; the shadow itself still lands on the floor in the
     * store exactly as before — only settlement reads deeper).
     * Each successive unit settles at the price the units before
     * it pushed the curve to, so a round trip over the same
     * shadow interval costs exactly what it pays: the pre-0.4.3
     * flat settlement (whole quantity at the pre-trade quote,
     * shadow moving only after payment) minted the difference,
     * repeatably (audit B1). Null exactly when the book cannot
     * price the key — the same condition bookQuote answers null
     * for, the federation trend overlay aside (follow mode's
     * bounded display adjustment is not integrated; federation
     * pricing is inert in the shipped configuration).
     */
    private Double curveTotal(String key, int qty, boolean buy) {
        if (qty <= 0) return 0.0;
        SharedMarketStore.Curve c = store.curve(key);
        if (c == null) return null;
        double to = buy ? c.shadowQty() - qty : c.shadowQty() + qty;
        return PriceMath.integratedTotal(c.anchorPrice(), c.anchorQty(), c.shadowQty(), to, c.elasticity());
    }

    /** A buy's settlement total with the port's buy scale applied — the curve total, or the flat quote total where the book has no curve (defensive; a non-null quote implies a curve). */
    private double buySettlementTotal(String key, int qty, double quote) {
        Double settled = curveTotal(key, qty, true);
        return settled != null ? settled * economy.buyScale()
                : qty * BackupMarketMath.playerBuyUnit(quote, economy.buyScale());
    }

    /** A sell's settlement total with the port's sell scale applied — the curve total, or the flat quote total where the book has no curve (defensive; a non-null quote implies a curve). */
    private double sellSettlementTotal(String key, int qty, double quote) {
        Double settled = curveTotal(key, qty, false);
        return settled != null ? settled * economy.sellScale()
                : qty * BackupMarketMath.playerSellUnit(quote, economy.sellScale());
    }

    /**
     * The §M23 ratio between the curve-integrated average unit
     * and the flat pre-trade quote for a sell of {@code qty}:
     * durability-valued (priced) sells scale their caller's
     * total by it, so the per-unit durability proportions the
     * caller valued survive untouched while the quantity impact
     * is priced in. The port's sell scale cancels in the ratio
     * (it multiplies both totals). 1.0 when the book cannot
     * price the key or the quote is not positive.
     */
    private double sellCurveRatio(String key, int qty, double quote) {
        if (qty <= 0 || quote <= 0) return 1.0;
        Double settled = curveTotal(key, qty, false);
        if (settled == null) return 1.0;
        return settled / (qty * quote);
    }

    /** The balance the /market balance door reports, per state. */
    public double displayedBalance(UUID player) {
        return switch (state) {
            case OUTAGE -> store.ledgerBalance(player);
            case PROMOTED -> store.liveBalance(player);
            default -> economy.balance(player);
        };
    }

    public double ledgerBalance(UUID player) {
        return store.ledgerBalance(player);
    }

    /** §M25: the market-maker reserve for a money leg — buys credit it, sells debit it; signed, no floor (negative = net issued). */
    public double reserveBalance(boolean real) { return store.reserveBalance(real); }

    // ------------------------------------------------------------ trades (money cores; the command layer moves items)

    public Judgement judgeBuy(UUID player, String key, int wantQty) {
        return judgeBuy(player, key, wantQty, null);
    }

    /**
     * Judge an item buy with its §M24 purchase-tax context: the
     * fee rides on top of the settlement total, the balance
     * fence judges price + fee together, and the confirm prompt
     * shows both. A null context is the pre-0.4.4 trade exactly.
     */
    public Judgement judgeBuy(UUID player, String key, int wantQty, PurchaseTax tax) {
        String gate = tradingRefusal();
        if (gate != null) return Judgement.refuse(gate);
        Double quote = bookQuote(key);
        if (quote == null) return Judgement.refuse(key + " is not traded here (no snapshot entry, no reference basis).");
        int qty = BackupMarketMath.buyQtyBounded(Math.min(wantQty, settings.maxQty()), store.shadowQty(key));
        if (qty <= 0) return Judgement.refuse("The book holds no " + key + " stock right now.");
        double total = buySettlementTotal(key, qty, quote); // §M23: the quantity's own price impact is priced in
        double unit = total / qty; // the settled average unit (the marginal quote is buyUnit's display)
        boolean real = realMoneyLeg();
        double judgedFee = purchaseFee(tax, total);
        double fee = real ? judgedFee : 0;          // charged now (real leg)
        double owed = real ? 0 : judgedFee;          // §M26: recorded, collected post-outage
        double grand = total + fee;
        double balance = real ? economy.balance(player) : store.ledgerBalance(player);
        if (real ? balance + 1e-9 < grand : !BackupMarketMath.canDebit(balance, grand)) {
            return Judgement.refuse("Not enough " + (real ? "money" : "backup credit") + ": " + qty + "× " + key + " costs "
                    + fmt(total) + (fee > 0 ? " + " + fmt(fee) + " market tax to " + tax.factionName() : "")
                    + (owed > 0 ? " (+ " + fmt(owed) + " market tax owed to " + tax.factionName()
                            + ", collected when real money returns)" : "")
                    + ", balance is " + fmt(balance) + " (short " + fmt(BackupMarketMath.shortfall(balance, grand)) + ")."
                    + (real ? "" : " Sell into the backup to earn credit."));
        }
        return new Judgement(true, null, qty, unit, total, real,
                fee, (fee > 0 || owed > 0) ? tax.factionName() : null, owed);
    }

    /**
     * Execute a judged buy's money + book side. Item delivery is
     * the caller's next step and cannot fail the trade (overflow
     * drops at the player's feet, as in the NPCs original).
     */
    public TradeOutcome executeBuy(UUID player, String playerName, String key, int wantQty, long day, long nowMillis) {
        return executeBuy(player, playerName, key, wantQty, day, nowMillis, null);
    }

    /**
     * Execute a buy with its §M24 purchase tax. Money order is
     * the conservation law: ONE withdrawal of price + fee (the
     * buyer is charged exactly once, for exactly the judged
     * grand total), then the fee leg into the faction treasury.
     * If that leg fails — no collector wired, Factions gone
     * mid-trade, treasury refused — the fee refunds to the
     * buyer and the purchase stands at the bare price: the
     * trade is never blocked after the money moved, and no
     * coin is ever destroyed. Item delivery stays the caller's
     * next step, as before.
     */
    public TradeOutcome executeBuy(UUID player, String playerName, String key, int wantQty, long day, long nowMillis,
                                   PurchaseTax tax) {
        if (realMoneyLeg()) collectOwedTax(player, playerName, day, nowMillis); // §M26: next real transaction settles outage tax debts first
        Judgement j = judgeBuy(player, key, wantQty, tax);
        if (!j.ok()) return TradeOutcome.refuse(j.refusal());
        if (j.realMoney()) {
            if (!economy.withdraw(player, j.grandTotal())) {
                return TradeOutcome.refuse("The withdrawal failed — no money moved, no trade made.");
            }
        } else if (!store.ledgerDebit(player, j.grandTotal())) {
            return TradeOutcome.refuse("Not enough backup credit (short "
                    + fmt(BackupMarketMath.shortfall(store.ledgerBalance(player), j.grandTotal())) + "). Sell into the backup to earn credit.");
        }
        double collected = 0;
        boolean refunded = false;
        double owedRecorded = 0;
        if (j.taxOwed() > 0 && tax != null) {
            // §M26: backup-credit buy — the fee is a recorded debt
            // against the buyer, not IOU coin into a treasury.
            store.addTaxOwed(player, new SharedMarketStore.TaxOwed(tax.factionId().toString(),
                    tax.factionName(), tax.governmentId(), j.taxOwed(), tax.percent(), day));
            owedRecorded = j.taxOwed();
        }
        if (j.tax() > 0) {
            boolean landed = taxCollector != null && taxCollector.collect(tax, j.tax());
            if (landed) {
                collected = j.tax();
            } else {
                // The fee leg failed: hand it straight back. The
                // refund itself failing would strand the fee —
                // log it loud; there is no third place for it to go.
                boolean back = economy.deposit(player, j.tax());
                refunded = back;
                if (back) {
                    logger.warning("ArgutusMarket: purchase tax of " + fmt(j.tax()) + " to "
                            + j.taxFactionName() + " could not be collected - refunded to " + playerName
                            + "; the purchase stands at the bare price.");
                } else {
                    logger.severe("ArgutusMarket: purchase tax of " + fmt(j.tax()) + " to "
                            + j.taxFactionName() + " could neither collect nor refund to " + playerName
                            + " - the fee is stranded in the withdrawal; operator action needed.");
                }
            }
        }
        // §M25: the price leg credits the reserve (the §M24 tax leg
        // already went to its faction; it is not reserve money).
        double reserveAfter = store.adjustReserve(j.realMoney(), j.total());
        store.shadowImport(key, j.qty());
        recordTrend(key, j.qty(), true);
        double balanceAfter = j.realMoney() ? economy.balance(player) : store.ledgerBalance(player);
        if (j.realMoney()) store.refreshKnownBalance(player, balanceAfter, nowMillis);
        store.logTrade(new SharedMarketStore.TradeLogEntry(day, playerName, player.toString(), key, j.qty(), j.unitPrice(),
                -(j.total() + collected), balanceAfter, collected,
                collected > 0 ? tax.factionId().toString() : null,
                collected > 0 ? j.taxFactionName() : null));
        store.save();
        Map<String, String> receipt = data(
                "player", player.toString(), "name", playerName, "item", key,
                "qty", String.valueOf(j.qty()), "unit", EventData.num(j.unitPrice()), "total", EventData.num(j.total()),
                "real", j.realMoney() ? "1" : "0", "day", String.valueOf(day),
                "shadow-after", EventData.num(store.shadowQty(key)),
                "balance-after", EventData.num(balanceAfter),
                "reserve-after", EventData.num(reserveAfter),
                "reserve-leg", j.realMoney() ? "real" : "backup");
        if (collected > 0) {
            // §M24 additive receipt fields: old readers ignore
            // them; balance-after already reflects price + fee.
            receipt.put("tax", EventData.num(collected));
            receipt.put("tax-faction", tax.factionId().toString());
            receipt.put("tax-faction-name", j.taxFactionName());
            receipt.put("tax-percent", EventData.num(tax.percent()));
        }
        if (owedRecorded > 0) {
            // §M26 additive: tax judged, owed, not yet collected.
            receipt.put("tax-owed", EventData.num(owedRecorded));
            receipt.put("tax-faction", tax.factionId().toString());
            receipt.put("tax-faction-name", j.taxFactionName());
            receipt.put("tax-percent", EventData.num(tax.percent()));
        }
        emit(MarketEvent.TRADE_BUY, receipt, nowMillis);
        return new TradeOutcome(true, null, j.qty(), j.unitPrice(), j.total(), balanceAfter, j.realMoney(),
                collected, (collected > 0 || owedRecorded > 0) ? j.taxFactionName() : null, refunded, owedRecorded);
    }

    public Judgement judgeSell(UUID player, String key, int wantQty, int heldQty, long day) {
        String gate = tradingRefusal();
        if (gate != null) return Judgement.refuse(gate);
        Double quote = bookQuote(key);
        if (quote == null) return Judgement.refuse(key + " is not traded here (no snapshot entry, no reference basis).");
        int qty = Math.min(Math.min(wantQty, heldQty), settings.maxQty());
        if (qty <= 0) return Judgement.refuse("You hold no " + key + ".");
        double unit = BackupMarketMath.playerSellUnit(quote, economy.sellScale());
        qty = BackupMarketMath.sellQtyUnderCap(qty, unit, dailySellCapHeadroom(player, day));
        if (qty <= 0) return Judgement.refuse("Daily sell cap reached (" + fmt(settings.dailySellCap()) + " credit/day). Try again tomorrow.");
        double total = sellSettlementTotal(key, qty, quote); // §M23: cap slicing above is unchanged; the settled total walks the curve
        return new Judgement(true, null, qty, total / qty, total, realMoneyLeg());
    }

    /**
     * Judge a sell whose units carry INDIVIDUAL prices (§M20 —
     * the damage-scaled / variant-valued path): the caller has
     * valued exactly {@code qty} held units at {@code total}
     * in all (per-unit durability fractions already applied),
     * and this judge applies the same fences as judgeSell —
     * the trading gate, the book quote, the per-trade cap, and
     * the daily sell cap (backup-credit sales only, §M22),
     * which slices proportionally at the
     * caller's average unit value. The judgement's total is
     * the quote the confirm shows; the execute re-values the
     * exact units consumed and credits THAT total, so the
     * money that lands is always the consumed items' value.
     */
    public Judgement judgeSellPriced(UUID player, String key, int qty, double total, long day) {
        String gate = tradingRefusal();
        if (gate != null) return Judgement.refuse(gate);
        Double quote = bookQuote(key);
        if (quote == null) return Judgement.refuse(key + " is not traded here (no snapshot entry, no reference basis).");
        if (qty <= 0) return Judgement.refuse("You hold no " + key + ".");
        qty = Math.min(qty, settings.maxQty());
        double avg = total / qty;
        if (avg <= 0) return Judgement.refuse("Those are too damaged to sell — the market pays nothing for them.");
        int capped = BackupMarketMath.sellQtyUnderCap(qty, avg, dailySellCapHeadroom(player, day));
        if (capped <= 0) return Judgement.refuse("Daily sell cap reached (" + fmt(settings.dailySellCap()) + " credit/day). Try again tomorrow.");
        double ratio = sellCurveRatio(key, capped, quote); // §M23: durability proportions kept, quantity impact priced in
        return new Judgement(true, null, capped, avg * ratio, capped * avg * ratio, realMoneyLeg());
    }

    /**
     * Execute a priced sell's money + book side for exactly
     * {@code qty} units valued at {@code total} in all — the
     * caller consumes the items first and hands them straight
     * back when this returns a refusal (the NPCs order).
     */
    public TradeOutcome executeSellPriced(UUID player, String playerName, String key, int qty, double total, long day, long nowMillis) {
        String gate = tradingRefusal();
        if (gate != null) return TradeOutcome.refuse(gate);
        Double quote = bookQuote(key);
        if (quote == null) return TradeOutcome.refuse(key + " is not traded here.");
        if (qty <= 0 || total < 0) return TradeOutcome.refuse("Nothing to sell.");
        double credit = total * sellCurveRatio(key, qty, quote); // §M23: the one scaling point every priced/flat sell settles through
        double unit = qty > 0 ? credit / qty : 0;
        boolean real = realMoneyLeg();
        if (real) {
            if (!economy.deposit(player, credit)) {
                return TradeOutcome.refuse("The payment failed — sale cancelled, items returned.");
            }
        } else {
            store.ledgerCredit(player, credit);
        }
        if (!real) store.addSoldToday(player, day, credit); // §M22: only backup-credit earnings feed the daily cap counter
        if (real) collectOwedTax(player, playerName, day, nowMillis); // §M26: a real sell is a next real transaction
        double reserveAfter = store.adjustReserve(real, -credit); // §M25: the sell payment debits the reserve
        store.shadowExport(key, qty);
        recordTrend(key, qty, false);
        double balanceAfter = real ? economy.balance(player) : store.ledgerBalance(player);
        if (real) store.refreshKnownBalance(player, balanceAfter, nowMillis);
        store.logTrade(new SharedMarketStore.TradeLogEntry(day, playerName, player.toString(), key, qty, unit, credit, balanceAfter));
        store.save();
        emit(MarketEvent.TRADE_SELL, data(
                "player", player.toString(), "name", playerName, "item", key,
                "qty", String.valueOf(qty), "unit", EventData.num(unit), "total", EventData.num(credit),
                "real", real ? "1" : "0", "day", String.valueOf(day),
                "shadow-after", EventData.num(store.shadowQty(key)),
                "balance-after", EventData.num(balanceAfter),
                "reserve-after", EventData.num(reserveAfter),
                "reserve-leg", real ? "real" : "backup",
                "sold-day", String.valueOf(day), "sold-today-after", EventData.num(store.soldToday(player, day))), nowMillis);
        return new TradeOutcome(true, null, qty, unit, credit, balanceAfter, real);
    }

    /**
     * Execute a flat sell's money + book side for exactly
     * {@code qty} units at the book's flat sell unit — the
     * priced core (§M20) with the total derived from the
     * quote, so flat and valued sells share one money path,
     * one trade log shape, one event shape. The flat total
     * handed to the core is pre-impact: the core's §M23 curve
     * ratio scales it to the integrated settlement, so this
     * path and the valued path settle identically per unit.
     */
    public TradeOutcome executeSellMoney(UUID player, String playerName, String key, int qty, long day, long nowMillis) {
        String gate = tradingRefusal();
        if (gate != null) return TradeOutcome.refuse(gate);
        Double quote = bookQuote(key);
        if (quote == null) return TradeOutcome.refuse(key + " is not traded here.");
        double unit = BackupMarketMath.playerSellUnit(quote, economy.sellScale());
        return executeSellPriced(player, playerName, key, qty, qty * unit, day, nowMillis);
    }

    // ------------------------------------------------------------ mirroring passes

    /**
     * Why recent snapshot passes recorded nothing — the diagnostic
     * state (0.1.2). The pass logs ONLY on entering a state (and on
     * recovery to OK): the same condition persisting across a
     * thousand ticks is one line, not a thousand. UNREACHABLE and
     * EMPTY_TABLE are different facts and read differently: a
     * server whose Divinity is up but carries a priceless price
     * file (Divinity-on-Mohist behaviour — its materials.yml holds
     * ALLOWED+QUANTITY and no PRICE) must never be reported as
     * "unreachable".
     */
    private enum SnapshotDiag { NONE, OK, UNREACHABLE, EMPTY_TABLE }
    private SnapshotDiag snapshotDiag = SnapshotDiag.NONE;

    /** The daily price snapshot (§50): day-guarded; a down day keeps the previous snapshot. Mirroring only. */
    public boolean snapshotPass(long day, long nowMillis) {
        if (state != State.MIRRORING) return false;
        // The SHARED book is the truth (§M8): the sister instance may
        // already hold today's snapshot even when this server's own
        // Divinity has nothing to give — see it before judging.
        store.reloadBookIfChanged();
        var latest = store.latest();
        if (latest != null && latest.day() == day) return false; // today's snapshot stands (ours or the sister's): mirroring is satisfied, silently
        if (!economy.marketLive()) {
            if (snapshotDiag != SnapshotDiag.UNREACHABLE) {
                snapshotDiag = SnapshotDiag.UNREACHABLE;
                logger.info("ArgutusMarket price book: DivinityEconomy unreachable this cycle — keeping the previous snapshot"
                        + (latest == null ? " (none exists yet)" : " (day " + latest.day() + ")") + ".");
            }
            return false;
        }
        var live = economy.liveEntries();
        if (live.isEmpty()) {
            if (snapshotDiag != SnapshotDiag.EMPTY_TABLE) {
                snapshotDiag = SnapshotDiag.EMPTY_TABLE;
                logger.info("ArgutusMarket price book: DivinityEconomy is up but its price file carries no priced entries on this server"
                        + " — nothing to snapshot; the shared book stands"
                        + (latest == null ? " (no snapshot exists yet)" : " (latest snapshot: day " + latest.day() + ")") + ".");
            }
            return false;
        }
        Map<String, SharedMarketStore.PricePoint> pts = new LinkedHashMap<>();
        Map<String, double[]> encoded = new LinkedHashMap<>();
        live.forEach((k, v) -> {
            pts.put(k, new SharedMarketStore.PricePoint(v.price(), v.quantity(), v.elasticity()));
            encoded.put(k, new double[]{v.price(), v.quantity(), v.elasticity()});
        });
        store.recordSnapshot(day, pts, settings.snapshotRetentionDays());
        store.save();
        emit(MarketEvent.PRICE_SNAPSHOT, data("day", String.valueOf(day), "entries", EventData.encodePrices(encoded)), nowMillis);
        if (snapshotDiag == SnapshotDiag.UNREACHABLE || snapshotDiag == SnapshotDiag.EMPTY_TABLE) {
            logger.info("ArgutusMarket price book: DivinityEconomy prices are being recorded again — snapshots resumed.");
        }
        snapshotDiag = SnapshotDiag.OK;
        logger.info("ArgutusMarket price book: snapshotted " + pts.size() + " DivinityEconomy prices for day " + day + " (shadow reseeded).");
        return true;
    }

    /** The balance sweep (§M7), on its interval: fold the host-gathered real balances into the shards. Mirroring only. */
    public void balanceSweepTick(Supplier<Map<UUID, Double>> gather, long nowMillis) {
        if (state != State.MIRRORING) return;
        if (nowMillis - lastSweepMillis < settings.balanceSnapshotIntervalMillis()) return;
        lastSweepMillis = nowMillis;
        Map<UUID, Double> swept = gather.get();
        store.snapshotBalances(swept, nowMillis);
        emit(MarketEvent.BALANCE_SNAPSHOT, data("stamp", String.valueOf(nowMillis), "balances", EventData.encodeBalances(swept)), nowMillis);
    }

    /** A forced balance sweep (shutdown): the last snapshot lands on plugin disable too. */
    public void balanceSweepNow(Supplier<Map<UUID, Double>> gather, long nowMillis) {
        if (state != State.MIRRORING) return;
        lastSweepMillis = nowMillis;
        Map<UUID, Double> swept = gather.get();
        store.snapshotBalances(swept, nowMillis);
        emit(MarketEvent.BALANCE_SNAPSHOT, data("stamp", String.valueOf(nowMillis), "balances", EventData.encodeBalances(swept)), nowMillis);
    }

    // ------------------------------------------------------------ settlement (§51, global settle-once)

    /**
     * Settle the outage ledger into real balances — only while
     * MIRRORING (Divinity back, pre-promotion). Each player's
     * shard is re-read from disk immediately before paying: the
     * settled flag a sister instance just wrote is seen, and no
     * balance is ever paid twice, on either server. A failed
     * deposit stays unsettled and retries on the next sweep.
     */
    public int settleSweep(long day, long nowMillis, Function<UUID, String> names) {
        if (state != State.MIRRORING) return 0;
        if (!store.outageActive()) {
            // §M26: ledger settled but tax debts may remain (partial
            // collection) — keep collecting on the sweep cadence.
            for (UUID id : store.playersWithTaxOwed()) {
                String name = names == null ? null : names.apply(id);
                collectOwedTax(id, name == null ? id.toString() : name, day, nowMillis);
            }
            return 0;
        }
        int settled = 0;
        for (UUID id : store.unsettledBalances().keySet()) {
            store.refreshShard(id);
            if (store.isSettled(id)) continue;
            double due = BackupMarketMath.settlementDue(store.ledgerBalance(id), store.isSettled(id));
            if (due <= 0) continue;
            if (!economy.deposit(id, due)) continue;
            store.markSettled(id, due, nowMillis);
            String name = names == null ? null : names.apply(id);
            logger.info("ArgutusMarket backup settlement: " + (name == null ? id : name)
                    + " +" + fmt(due) + " deposited to their real balance (outage period " + store.outagePeriod() + ").");
            store.logTrade(new SharedMarketStore.TradeLogEntry(day, name == null ? "?" : name,
                    id.toString(), "SETTLEMENT", 0, 0, -due, 0));
            emit(MarketEvent.SETTLE, data(
                    "player", id.toString(), "name", name == null ? "?" : name, "day", String.valueOf(day),
                    "amount", EventData.num(due),
                    "period", String.valueOf(store.outagePeriod()),
                    "balance-after", EventData.num(store.knownBalance(id))), nowMillis);
            settled++;
        }
        // §M26: real money is back — outage purchase-tax debts
        // collect from real balances now (settlement deposits
        // above may be exactly what covers them), including
        // debtors whose ledger was already settled/zero.
        for (UUID id : store.playersWithTaxOwed()) {
            String name = names == null ? null : names.apply(id);
            collectOwedTax(id, name == null ? id.toString() : name, day, nowMillis);
        }
        if (settled > 0) {
            store.endOutageIfSettled();
            store.save();
        }
        return settled;
    }

    static String fmt(double v) { return String.valueOf(Math.round(v * 100.0) / 100.0); }

    // ------------------------------------------------------------ payments + admin (Divinity parity, §M5)

    public record TransferResult(boolean ok, String refusal, double fromAfter, double toAfter) {}

    /**
     * /sendcash: a payment between players through the economy
     * port. In real-money states the port moves it (in PROMOTED
     * the port's Vault calls resolve to this plugin's own book);
     * in OUTAGE the ledger carries it — debit never-negative,
     * credit on the other side. A failed second leg refunds the
     * first: a payment lands whole or not at all.
     */
    public TransferResult transfer(UUID from, String fromName, UUID to, String toName, double amount, long day, long nowMillis) {
        String gate = tradingRefusal();
        if (gate != null) return new TransferResult(false, gate, 0, 0);
        if (amount <= 0) return new TransferResult(false, "Amount must be positive.", 0, 0);
        if (from.equals(to)) return new TransferResult(false, "You cannot pay yourself.", 0, 0);
        boolean real = realMoneyLeg();
        if (real) {
            if (economy.balance(from) + 1e-9 < amount) {
                return new TransferResult(false, "Not enough money: balance is " + fmt(economy.balance(from)) + ".", 0, 0);
            }
            if (!economy.withdraw(from, amount)) return new TransferResult(false, "The withdrawal failed — no money moved.", 0, 0);
            if (!economy.deposit(to, amount)) {
                economy.deposit(from, amount); // compensate: the payment lands whole or not at all
                return new TransferResult(false, "The payment could not be delivered — your money was returned.", 0, 0);
            }
            double fromAfter = economy.balance(from), toAfter = economy.balance(to);
            store.refreshKnownBalance(from, fromAfter, nowMillis);
            store.refreshKnownBalance(to, toAfter, nowMillis);
            emit(MarketEvent.TRANSFER, data(
                    "player", from.toString(), "name", fromName, "to", to.toString(), "to-name", toName,
                    "amount", EventData.num(amount), "real", "1", "day", String.valueOf(day),
                    "from-balance-after", EventData.num(fromAfter), "to-balance-after", EventData.num(toAfter)), nowMillis);
            return new TransferResult(true, null, fromAfter, toAfter);
        }
        if (!store.ledgerDebit(from, amount)) {
            return new TransferResult(false, "Not enough backup credit: balance is " + fmt(store.ledgerBalance(from)) + ".", 0, 0);
        }
        store.ledgerCredit(to, amount);
        double fromAfter = store.ledgerBalance(from), toAfter = store.ledgerBalance(to);
        emit(MarketEvent.TRANSFER, data(
                "player", from.toString(), "name", fromName, "to", to.toString(), "to-name", toName,
                "amount", EventData.num(amount), "real", "0", "day", String.valueOf(day),
                "from-balance-after", EventData.num(fromAfter), "to-balance-after", EventData.num(toAfter)), nowMillis);
        return new TransferResult(true, null, fromAfter, toAfter);
    }

    /** Which book an admin balance act writes in this state: "live" (PROMOTED), "ledger" (OUTAGE), or null (MIRRORING — Divinity owns balances; refused). */
    public String adminBalanceMode() {
        return switch (state) {
            case PROMOTED -> "live";
            case OUTAGE -> "ledger";
            default -> null;
        };
    }

    /** The balance an admin act reads/writes for one player in the active book. */
    public double adminBalance(UUID player) {
        return switch (adminBalanceMode()) {
            case "live" -> store.liveBalance(player);
            case "ledger" -> store.ledgerBalance(player);
            default -> economy.balance(player);
        };
    }

    /** /setbal, /editbal, /clearbal share this core: set the active book's balance to an absolute value, as a committed (event-logged) act. */
    public boolean adminSetBalance(UUID player, double newBalance, long nowMillis) {
        String mode = adminBalanceMode();
        if (mode == null || newBalance < 0) return false;
        switch (mode) {
            case "live" -> store.setLiveBalance(player, newBalance);
            case "ledger" -> store.applyLedger(player, newBalance);
            default -> { return false; }
        }
        emit(MarketEvent.ADMIN_BALANCE, data(
                "player", player.toString(), "mode", mode,
                "balance-after", EventData.num(newBalance)), nowMillis);
        return true;
    }

    /** /setvalue: re-anchor one item's book price (the override stands until cleared with a non-positive price). */
    public void adminSetValue(String key, double price, long nowMillis) {
        store.setPriceOverride(key, price);
        store.save();
        emit(MarketEvent.PRICE_OVERRIDE, data("item", key, "price", EventData.num(price)), nowMillis);
    }

    /** /setstock: set one item's book stock exactly. */
    public void adminSetStock(String key, double qty, long nowMillis) {
        store.setShadowQty(key, qty);
        store.save();
        emit(MarketEvent.STOCK_SET, data("item", key, "qty", EventData.num(store.shadowQty(key))), nowMillis);
    }

    /** /banitem + /banenchant (§M20): Divinity's ALLOWED toggle as an operator act — a banned key keeps its book line but has no quote and does not trade, until unbanned. A committed (event-logged) act, like every admin book act. */
    public void adminSetBanned(String key, boolean banned, long nowMillis) {
        store.setBanned(key, banned);
        store.save();
        emit(MarketEvent.BAN_SET, data("item", key, "banned", banned ? "1" : "0"), nowMillis);
    }

    /** Whether one key is admin-banned (§M20). */
    public boolean banned(String key) { return store.isBanned(key); }

    /** The per-trade quantity cap (backup-market.max-qty) — the buy-max resolutions (§M20) bound themselves by it, as every judge does. */
    public int maxQtyPerTrade() { return settings.maxQty(); }

    /** /save (§M20): flush the books to disk on an admin's order (the store also saves on every act; this is the explicit Divinity-shaped door). */
    public void saveBook() { store.save(); }

    /** /reload (§M20): re-read the book from disk — the other instance's (or an operator's) writes become this instance's truth. */
    public void reloadBook() { store.load(); }

    // ------------------------------------------------------------ the modded-item registry scan (§M21)

    /** One scan run's outcome: how many entries landed, exactly which keys, and the seed price they landed at. */
    public record ScanResult(int added, java.util.List<String> addedKeys, double seedPrice) {}

    /**
     * THE MODDED-ITEM REGISTRY SCAN (§M21, 0.4.1 — Tyler's
     * order): the book was seeded from DivinityEconomy's
     * vanilla tables, so modded items (the hybrid server's
     * whole mod list) start with no book entry. The host walks
     * the server's item registry and hands the keys here; the
     * pure seam (ModScanMath) decides which are missing —
     * non-vanilla, not already priced, not banned, not a
     * variant-token duplicate — and each missing key is seeded
     * into the book's scanned basis at {@code seedPrice}
     * (config market.modded-seed-price, the §51.7 scrap
     * precedent), carrying the reference book's standard seed
     * stock (100) and elasticity (0.5), so from the seed on the
     * entry trades and drifts exactly like a reference entry.
     *
     * NEVER OVERWRITES: a key with any existing price — table,
     * import, earlier scan, an admin's override — is not in
     * the seam's output, and the store's putIfAbsent is the
     * second lock on the same door. IDEMPOTENT: a second run
     * finds every key already in the book and adds nothing.
     *
     * A run that adds entries is a committed act: the store
     * saves and ONE hash-chained MODDED_SCAN event is written
     * (actor, added count, seed price, and the entries table
     * the rebuild replays). A run that adds nothing commits
     * nothing and writes no event — the log remembers acts,
     * not no-ops. A non-positive seed price falls back to 1.0:
     * a scan must never seed a worthless entry.
     */
    public ScanResult scanModdedItems(String actor, java.util.Collection<String> registryKeys, double seedPrice, long nowMillis) {
        store.reloadBookIfChanged();
        double seed = seedPrice > 0 ? seedPrice : 1.0;
        java.util.List<String> toAdd = com.argutus.market.logic.ModScanMath.keysToAdd(
                registryKeys, new java.util.HashSet<>(store.tradeableKeys()), store.bannedKeys());
        if (toAdd.isEmpty()) return new ScanResult(0, java.util.List.of(), seed);
        Map<String, Double> entries = new LinkedHashMap<>();
        toAdd.forEach(k -> entries.put(k, seed));
        java.util.List<String> landed = store.addScannedEntries(entries);
        if (landed.isEmpty()) return new ScanResult(0, java.util.List.of(), seed);
        store.save();
        Map<String, double[]> enc = new LinkedHashMap<>();
        landed.forEach(k -> enc.put(k, new double[]{seed,
                SharedMarketStore.REFERENCE_SEED_QTY, SharedMarketStore.REFERENCE_ELASTICITY}));
        emit(MarketEvent.MODDED_SCAN, data(
                "actor", actor == null ? "" : actor,
                "added", String.valueOf(landed.size()),
                "seed", EventData.num(seed),
                "entries", EventData.encodePrices(enc)), nowMillis);
        logger.info("ArgutusMarket: modded-item scan by " + (actor == null ? "?" : actor)
                + " — " + landed.size() + " new item(s) seeded into the book at " + seed + ".");
        return new ScanResult(landed.size(), java.util.List.copyOf(landed), seed);
    }

    // ------------------------------------------------------------ the XP market (§M12)

    /** The reserved synthetic key experience trades under — internal, never an item, never in item surfaces. */
    public static final String XP_KEY = "argutusmarket:xp";

    public static boolean isXpKey(String key) { return XP_KEY.equals(key); }

    public Double xpQuote() { return bookQuote(XP_KEY); }

    /**
     * Judge an XP buy (points against money). Refusals are total
     * — no partial fills (§M12): the full amount or nothing.
     */
    public Judgement judgeXpBuy(UUID player, int points) {
        String gate = tradingRefusal();
        if (gate != null) return Judgement.refuse(gate);
        Double quote = xpQuote();
        if (quote == null) return Judgement.refuse("Experience is not priced in the book right now.");
        if (points <= 0) return Judgement.refuse("Amount must be positive.");
        if (points > settings.maxQty()) return Judgement.refuse("At most " + settings.maxQty() + " XP per trade.");
        if (store.shadowQty(XP_KEY) < points) return Judgement.refuse("The book holds only " + (long) Math.floor(store.shadowQty(XP_KEY)) + " XP right now.");
        double total = buySettlementTotal(XP_KEY, points, quote); // §M23
        double unit = total / points;
        boolean real = realMoneyLeg();
        double balance = real ? economy.balance(player) : store.ledgerBalance(player);
        if (balance + 1e-9 < total) {
            return Judgement.refuse("Not enough " + (real ? "money" : "backup credit") + ": " + points + " XP costs " + fmt(total) + ", balance is " + fmt(balance) + ".");
        }
        return new Judgement(true, null, points, unit, total, real);
    }

    /** Execute an XP buy's money + book side; the caller grants the points. */
    public TradeOutcome executeXpBuy(UUID player, String playerName, int points, long day, long nowMillis) {
        Judgement j = judgeXpBuy(player, points);
        if (!j.ok()) return TradeOutcome.refuse(j.refusal());
        if (j.realMoney()) {
            if (!economy.withdraw(player, j.total())) return TradeOutcome.refuse("The withdrawal failed — no money moved, no XP granted.");
        } else if (!store.ledgerDebit(player, j.total())) {
            return TradeOutcome.refuse("Not enough backup credit.");
        }
        double reserveAfter = store.adjustReserve(j.realMoney(), j.total()); // §M25
        store.shadowImport(XP_KEY, j.qty());
        recordTrend(XP_KEY, j.qty(), true);
        double balanceAfter = j.realMoney() ? economy.balance(player) : store.ledgerBalance(player);
        if (j.realMoney()) store.refreshKnownBalance(player, balanceAfter, nowMillis);
        store.logTrade(new SharedMarketStore.TradeLogEntry(day, playerName, player.toString(), XP_KEY, j.qty(), j.unitPrice(), -j.total(), balanceAfter));
        store.save();
        emit(MarketEvent.TRADE_BUY, data(
                "player", player.toString(), "name", playerName, "item", XP_KEY,
                "qty", String.valueOf(j.qty()), "unit", EventData.num(j.unitPrice()), "total", EventData.num(j.total()),
                "real", j.realMoney() ? "1" : "0", "day", String.valueOf(day),
                "shadow-after", EventData.num(store.shadowQty(XP_KEY)),
                "balance-after", EventData.num(balanceAfter),
                "reserve-after", EventData.num(reserveAfter),
                "reserve-leg", j.realMoney() ? "real" : "backup"), nowMillis);
        return new TradeOutcome(true, null, j.qty(), j.unitPrice(), j.total(), balanceAfter, j.realMoney());
    }

    /** Judge an XP sell: the player's own points are the stock; the daily cap (backup-credit sales only, §M22) refuses rather than slices (§M12 total refusals). */
    public Judgement judgeXpSell(UUID player, int points, int playerXpPoints, long day) {
        String gate = tradingRefusal();
        if (gate != null) return Judgement.refuse(gate);
        Double quote = xpQuote();
        if (quote == null) return Judgement.refuse("Experience is not priced in the book right now.");
        if (points <= 0) return Judgement.refuse("Amount must be positive.");
        if (points > settings.maxQty()) return Judgement.refuse("At most " + settings.maxQty() + " XP per trade.");
        if (playerXpPoints < points) return Judgement.refuse("You hold " + playerXpPoints + " XP — not enough to sell " + points + ".");
        double credit = sellSettlementTotal(XP_KEY, points, quote); // §M23
        double unit = credit / points;
        double headroom = dailySellCapHeadroom(player, day);
        if (credit > headroom + 1e-9) return Judgement.refuse("That sale would pass the daily sell cap (" + fmt(settings.dailySellCap()) + " credit/day) — XP sales are all-or-nothing.");
        return new Judgement(true, null, points, unit, credit, realMoneyLeg());
    }

    /** Execute an XP sell's money + book side; the caller deducts the points first and restores them on refusal (the items order). */
    public TradeOutcome executeXpSellMoney(UUID player, String playerName, int points, long day, long nowMillis) {
        String gate = tradingRefusal();
        if (gate != null) return TradeOutcome.refuse(gate);
        Double quote = xpQuote();
        if (quote == null) return TradeOutcome.refuse("Experience is not priced in the book right now.");
        double credit = sellSettlementTotal(XP_KEY, points, quote); // §M23
        double unit = points > 0 ? credit / points : BackupMarketMath.playerSellUnit(quote, economy.sellScale());
        boolean real = realMoneyLeg();
        if (real) {
            if (!economy.deposit(player, credit)) return TradeOutcome.refuse("The payment failed — sale cancelled, XP returned.");
        } else {
            store.ledgerCredit(player, credit);
        }
        if (!real) store.addSoldToday(player, day, credit); // §M22: only backup-credit earnings feed the daily cap counter
        double reserveAfter = store.adjustReserve(real, -credit); // §M25
        store.shadowExport(XP_KEY, points);
        recordTrend(XP_KEY, points, false);
        double balanceAfter = real ? economy.balance(player) : store.ledgerBalance(player);
        if (real) store.refreshKnownBalance(player, balanceAfter, nowMillis);
        store.logTrade(new SharedMarketStore.TradeLogEntry(day, playerName, player.toString(), XP_KEY, points, unit, credit, balanceAfter));
        store.save();
        emit(MarketEvent.TRADE_SELL, data(
                "player", player.toString(), "name", playerName, "item", XP_KEY,
                "qty", String.valueOf(points), "unit", EventData.num(unit), "total", EventData.num(credit),
                "real", real ? "1" : "0", "day", String.valueOf(day),
                "shadow-after", EventData.num(store.shadowQty(XP_KEY)),
                "balance-after", EventData.num(balanceAfter),
                "reserve-after", EventData.num(reserveAfter),
                "reserve-leg", real ? "real" : "backup",
                "sold-day", String.valueOf(day), "sold-today-after", EventData.num(store.soldToday(player, day))), nowMillis);
        return new TradeOutcome(true, null, points, unit, credit, balanceAfter, real);
    }

    // ------------------------------------------------------------ the enchant market (§M15)

    /**
     * Enchants are a distinct commodity class in the same book,
     * under their own key space: {@code enchant:<path>} (a
     * namespace-carrying path keeps its namespace —
     * {@code enchant:somemod:rage}). The keys are colon keys, so
     * the store prices them from the REFERENCE book (§M5) exactly
     * like modded items: the basis is Divinity's enchant table
     * while it lives (the host folds the port's live enchant
     * entries into the reference basis on its refresh — the
     * file-basis snapshot pattern of §M6), the config reference
     * table or the scrap default where Divinity never priced the
     * enchant, and the shadow curve learns from real trade volume
     * from there. They never collide with item keys (no colon
     * item key starts with the prefix) or the XP key.
     *
     * ACCESS CLASS: enchants are Divinity-priced commodities, so
     * they take the VANILLA items' rule — while Divinity lives,
     * its own enchant desk answers (this surface is the
     * understudy); this desk trades in OUTAGE and PROMOTED.
     *
     * THE HELD-ITEM MODEL lives with the callers: this layer is
     * Bukkit-free and sees the held item only as (current level,
     * max level) integers. Buying adds levels, selling strips
     * them; the caller applies/strips and restores on refusal,
     * in the items order. Refusals are TOTAL for the classes
     * where a partial trade would lie: insufficient funds, the
     * enchant not on the item (or fewer levels than asked), and
     * levels that would pass the item's max. The daily sell cap
     * (backup-credit sales only, §M22) slices, exactly as item
     * sells slice.
     */
    public static final String ENCHANT_PREFIX = "enchant:";

    public static boolean isEnchantKey(String key) { return key != null && key.startsWith(ENCHANT_PREFIX); }

    /** Normalize any enchant reference — a bare name, a minecraft: key, an enchant: book key — to the book key. */
    public static String enchantKeyOf(String ref) {
        if (ref == null) return ENCHANT_PREFIX;
        String t = ref.trim().toLowerCase(java.util.Locale.ROOT);
        if (t.startsWith(ENCHANT_PREFIX)) return t;
        if (t.startsWith("minecraft:")) return ENCHANT_PREFIX + t.substring("minecraft:".length());
        return ENCHANT_PREFIX + t;
    }

    /** The display path of an enchant book key (the prefix stripped). */
    public static String enchantPathOf(String key) {
        return isEnchantKey(key) ? key.substring(ENCHANT_PREFIX.length()) : key;
    }

    /**
     * Fold Divinity's live enchant table into a reference-basis
     * table: Divinity's price wins for every enchant it prices
     * (it is the snapshot authority for its own desk), the base
     * table (config) fills the gaps. Pure, so the host's basis
     * refresh is testable at this seam.
     */
    public static Map<String, Double> withEnchantBasis(Map<String, Double> base, Map<String, EconomyPort.LiveEntry> liveEnchants) {
        Map<String, Double> out = new LinkedHashMap<>(base);
        if (liveEnchants != null) {
            liveEnchants.forEach((k, v) -> { if (v != null && v.price() > 0) out.put(k, v.price()); });
        }
        return out;
    }

    /** Every enchant key this market can quote: the book's known enchant keys plus Divinity's live table, sorted. */
    public java.util.List<String> knownEnchantKeys() {
        java.util.TreeSet<String> out = new java.util.TreeSet<>();
        for (String key : store.tradeableKeys()) if (isEnchantKey(key)) out.add(key);
        out.addAll(economy.liveEnchantEntries().keySet());
        return java.util.List.copyOf(out);
    }

    /** Enchants trade here exactly when vanilla items do: not while Divinity lives. */
    public boolean enchantTradeableNow() {
        return BackupMarketMath.accessOpen(state == State.MIRRORING, false);
    }

    /** The per-enchant refusal while Divinity's own desk holds the trade, or null when this desk may trade. */
    public String enchantGateError(String key) {
        if (store.isBanned(key)) return "§c" + key + " is banned from the market by an admin — it does not trade.";
        if (enchantTradeableNow()) return null;
        return "§eDivinityEconomy is live — §f" + key + "§e trades at §f/ebuy§e (Divinity's own enchant desk). This market's enchant desk opens when Divinity is down, or in forever mode.";
    }

    public Double enchantQuote(String key) { return bookQuote(key); }

    /** Judge an enchant buy: add {@code levels} to a held item carrying {@code currentLevel} of a max-{@code maxLevel} enchant. Total refusals (§M15). */
    public Judgement judgeEnchantBuy(UUID player, String key, int levels, int currentLevel, int maxLevel) {
        String gate = tradingRefusal();
        if (gate != null) return Judgement.refuse(gate);
        Double quote = bookQuote(key);
        if (quote == null) return Judgement.refuse(key + " is not traded here (no Divinity enchant price, no reference basis).");
        if (levels <= 0) return Judgement.refuse("Levels must be positive.");
        if (levels > settings.maxQty()) return Judgement.refuse("At most " + settings.maxQty() + " levels per trade.");
        if (currentLevel + levels > maxLevel) {
            return Judgement.refuse("That would take " + key + " to level " + (currentLevel + levels)
                    + " — past its max level " + maxLevel + ". Enchant buys are all-or-nothing.");
        }
        if (store.shadowQty(key) < levels) {
            return Judgement.refuse("The book holds only " + (long) Math.floor(store.shadowQty(key)) + " levels of " + key + " right now.");
        }
        double total = buySettlementTotal(key, levels, quote); // §M23
        double unit = total / levels;
        boolean real = realMoneyLeg();
        double balance = real ? economy.balance(player) : store.ledgerBalance(player);
        if (real ? balance + 1e-9 < total : !BackupMarketMath.canDebit(balance, total)) {
            return Judgement.refuse("Not enough " + (real ? "money" : "backup credit") + ": " + levels + " levels of " + key
                    + " cost " + fmt(total) + ", balance is " + fmt(balance) + ".");
        }
        return new Judgement(true, null, levels, unit, total, real);
    }

    /** Execute an enchant buy's money + book side (re-judged against the held item's CURRENT levels); the caller applies the levels. */
    public TradeOutcome executeEnchantBuy(UUID player, String playerName, String key, int levels, int currentLevel, int maxLevel, long day, long nowMillis) {
        Judgement j = judgeEnchantBuy(player, key, levels, currentLevel, maxLevel);
        if (!j.ok()) return TradeOutcome.refuse(j.refusal());
        if (j.realMoney()) {
            if (!economy.withdraw(player, j.total())) {
                return TradeOutcome.refuse("The withdrawal failed — no money moved, no levels applied.");
            }
        } else if (!store.ledgerDebit(player, j.total())) {
            return TradeOutcome.refuse("Not enough backup credit (short "
                    + fmt(BackupMarketMath.shortfall(store.ledgerBalance(player), j.total())) + "). Sell into the backup to earn credit.");
        }
        double reserveAfter = store.adjustReserve(j.realMoney(), j.total()); // §M25
        store.shadowImport(key, j.qty());
        recordTrend(key, j.qty(), true);
        double balanceAfter = j.realMoney() ? economy.balance(player) : store.ledgerBalance(player);
        if (j.realMoney()) store.refreshKnownBalance(player, balanceAfter, nowMillis);
        store.logTrade(new SharedMarketStore.TradeLogEntry(day, playerName, player.toString(), key, j.qty(), j.unitPrice(), -j.total(), balanceAfter));
        store.save();
        emit(MarketEvent.TRADE_BUY, data(
                "player", player.toString(), "name", playerName, "item", key,
                "qty", String.valueOf(j.qty()), "unit", EventData.num(j.unitPrice()), "total", EventData.num(j.total()),
                "real", j.realMoney() ? "1" : "0", "day", String.valueOf(day),
                "shadow-after", EventData.num(store.shadowQty(key)),
                "balance-after", EventData.num(balanceAfter),
                "reserve-after", EventData.num(reserveAfter),
                "reserve-leg", j.realMoney() ? "real" : "backup"), nowMillis);
        return new TradeOutcome(true, null, j.qty(), j.unitPrice(), j.total(), balanceAfter, j.realMoney());
    }

    /** Judge an enchant sell: strip {@code levels} from a held item carrying {@code heldLevel}. The daily cap (backup-credit sales only, §M22) slices, as item sells do; the not-on-item classes refuse totally. */
    public Judgement judgeEnchantSell(UUID player, String key, int levels, int heldLevel, long day) {
        String gate = tradingRefusal();
        if (gate != null) return Judgement.refuse(gate);
        Double quote = bookQuote(key);
        if (quote == null) return Judgement.refuse(key + " is not traded here (no Divinity enchant price, no reference basis).");
        if (levels <= 0) return Judgement.refuse("Levels must be positive.");
        if (heldLevel <= 0) return Judgement.refuse("The held item does not carry " + key + ".");
        if (levels > heldLevel) {
            return Judgement.refuse("The held item carries only " + heldLevel + " level(s) of " + key
                    + " — enchant sells are all-or-nothing below that.");
        }
        int qty = Math.min(levels, settings.maxQty());
        double unit = BackupMarketMath.playerSellUnit(quote, economy.sellScale());
        qty = BackupMarketMath.sellQtyUnderCap(qty, unit, dailySellCapHeadroom(player, day));
        if (qty <= 0) return Judgement.refuse("Daily sell cap reached (" + fmt(settings.dailySellCap()) + " credit/day). Try again tomorrow.");
        double total = sellSettlementTotal(key, qty, quote); // §M23: cap slicing above is unchanged; the settled total walks the curve
        return new Judgement(true, null, qty, total / qty, total, realMoneyLeg());
    }

    /** Execute an enchant sell's money + book side for exactly {@code levels} — the caller strips the levels first and restores them on refusal (the items order). */
    public TradeOutcome executeEnchantSellMoney(UUID player, String playerName, String key, int levels, long day, long nowMillis) {
        String gate = tradingRefusal();
        if (gate != null) return TradeOutcome.refuse(gate);
        Double quote = bookQuote(key);
        if (quote == null) return TradeOutcome.refuse(key + " is not traded here.");
        double credit = sellSettlementTotal(key, levels, quote); // §M23
        double unit = levels > 0 ? credit / levels : BackupMarketMath.playerSellUnit(quote, economy.sellScale());
        boolean real = realMoneyLeg();
        if (real) {
            if (!economy.deposit(player, credit)) {
                return TradeOutcome.refuse("The payment failed — sale cancelled, levels restored.");
            }
        } else {
            store.ledgerCredit(player, credit);
        }
        if (!real) store.addSoldToday(player, day, credit); // §M22: only backup-credit earnings feed the daily cap counter
        double reserveAfter = store.adjustReserve(real, -credit); // §M25
        store.shadowExport(key, levels);
        recordTrend(key, levels, false);
        double balanceAfter = real ? economy.balance(player) : store.ledgerBalance(player);
        if (real) store.refreshKnownBalance(player, balanceAfter, nowMillis);
        store.logTrade(new SharedMarketStore.TradeLogEntry(day, playerName, player.toString(), key, levels, unit, credit, balanceAfter));
        store.save();
        emit(MarketEvent.TRADE_SELL, data(
                "player", player.toString(), "name", playerName, "item", key,
                "qty", String.valueOf(levels), "unit", EventData.num(unit), "total", EventData.num(credit),
                "real", real ? "1" : "0", "day", String.valueOf(day),
                "shadow-after", EventData.num(store.shadowQty(key)),
                "balance-after", EventData.num(balanceAfter),
                "reserve-after", EventData.num(reserveAfter),
                "reserve-leg", real ? "real" : "backup",
                "sold-day", String.valueOf(day), "sold-today-after", EventData.num(store.soldToday(player, day))), nowMillis);
        return new TradeOutcome(true, null, levels, unit, credit, balanceAfter, real);
    }
}
