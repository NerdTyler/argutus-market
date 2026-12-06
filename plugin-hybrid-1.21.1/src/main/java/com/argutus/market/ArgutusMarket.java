package com.argutus.market;

import com.argutus.market.command.MarketCommands;
import com.argutus.market.economy.DivinityEconomyPort;
import com.argutus.market.economy.EconomyPort;
import com.argutus.market.economy.PromotedEconomy;
import com.argutus.market.event.CompositeEventLog;
import com.argutus.market.event.EventLogPort;
import com.argutus.market.event.FileEventLog;
import com.argutus.market.event.MarketEvent;
import com.argutus.market.event.nostr.BunkerSigner;
import com.argutus.market.event.nostr.IdentityChoice;
import com.argutus.market.event.nostr.LocalSigner;
import com.argutus.market.event.nostr.Nip46BunkerRpc;
import com.argutus.market.event.nostr.NostrEventLog;
import com.argutus.market.event.nostr.NostrIdentity;
import com.argutus.market.event.nostr.NostrSigner;
import com.argutus.market.event.nostr.PriceFeed;
import com.argutus.market.event.nostr.WebSocketTransport;
import com.argutus.market.service.FederationService;
import com.argutus.market.service.MarketService;
import com.argutus.market.service.RebuildManager;
import com.argutus.market.service.UpstreamBook;
import com.argutus.market.store.SharedMarketStore;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * ArgutusMarket — the market layer as a standalone plugin
 * (SPEC §M1): the §50 price book and the §51 backup market of
 * ArgutusNPCs, ported faithfully, based on DivinityEconomy,
 * cross-server by shared store, and able to outlive
 * DivinityEconomy permanently (§M7).
 *
 * This class is only wiring: the store, the Divinity port, the
 * service, the command, the periodic passes (lifecycle tick,
 * settlement, snapshots, balance sweeps), and — in forever
 * mode — registering this plugin as the Vault economy.
 */
public final class ArgutusMarket extends JavaPlugin implements Listener {

    private SharedMarketStore store;
    private EconomyPort economy;
    private MarketService service;
    private PromotedEconomy promotedEconomy;
    private NostrSigner signer;
    private PriceFeed priceFeed;
    private FederationService federation;
    private com.argutus.market.event.nostr.NostrTransport federationTransport;
    private boolean joinRequestSent;
    /**
     * The plugin-owned async executor (0.1.2): EVERY blocking
     * Nostr transport call — receipt publishes, feed publishes,
     * federation DM fetch/send — runs here or on the async
     * scheduler, never on the server thread. Single-threaded so
     * dispatched work keeps submission order (the receipt chain
     * depends on it).
     */
    private ExecutorService nostrExecutor;
    private ZoneId dayZone = ZoneId.systemDefault();
    /** The last enchant table Divinity published (§M15): kept so an outage keeps its basis instead of falling back to scrap. */
    private Map<String, EconomyPort.LiveEntry> lastEnchantTable = Map.of();

    @Override
    public void onEnable() {
        saveDefaultConfig();

        String zoneName = getConfig().getString("day-zone", "");
        if (zoneName != null && !zoneName.isBlank()) {
            try { dayZone = ZoneId.of(zoneName.trim()); }
            catch (RuntimeException bad) { getLogger().warning("ArgutusMarket: bad day-zone '" + zoneName + "' — using the server default zone."); }
        }

        String sharedPath = getConfig().getString("shared-store.path", "shared");
        File sharedDir = new File(sharedPath);
        if (!sharedDir.isAbsolute()) sharedDir = new File(getDataFolder(), sharedPath);
        store = new SharedMarketStore(sharedDir);
        store.load();
        refreshReferenceBasis();

        nostrExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "ArgutusMarket-Nostr");
            t.setDaemon(true);
            return t;
        });

        economy = new DivinityEconomyPort(this);
        var settings = new MarketService.Settings(
                getConfig().getDouble("backup-market.daily-sell-cap", 400),
                getConfig().getInt("backup-market.max-qty", 640),
                getConfig().getInt("price-book.snapshot-retention-days", 7),
                getConfig().getLong("survival.promotion-threshold-hours", 24) * 3_600_000L,
                getConfig().getLong("survival.balance-snapshot-interval-minutes", 5) * 60_000L);
        // The market's ONE Nostr identity (§M10) comes first: the
        // receipt log and the price feed both sign with it.
        signer = buildSigner();
        EventLogPort events = buildEventLog(sharedDir, resolveInstanceId());
        service = new MarketService(store, economy, settings, getLogger(), new MarketService.LifecycleHook() {
            @Override public void onPromoted() { registerPromotedEconomy(); }
            @Override public void onHandback() { unregisterPromotedEconomy(); }
        }, events);
        // The master trading gate (config market.trading-enabled,
        // default TRUE): a MIRROR deployment sets it false and
        // then mirrors + broadcasts with every trade refused,
        // while the live market keeps the trading job (§M7).
        service.setTradingEnabled(getConfig().getBoolean("market.trading-enabled", true));
        if (!service.tradingEnabled()) {
            getLogger().warning("ArgutusMarket: market.trading-enabled is FALSE — MIRROR MODE: this instance mirrors DivinityEconomy, sweeps balances, and broadcasts its price book, but every trade refuses; trading still runs through the live market.");
        }
        service.onStartup(System.currentTimeMillis());

        var rebuilds = new RebuildManager(store, service, sharedDir,
                new File(getDataFolder(), "rebuild-candidate"),
                this::referenceTable,
                () -> getConfig().getDouble("price-book.default-reference-price", 1.0),
                settings.snapshotRetentionDays(), getLogger());

        // Federation (§M11): the book source — seed / follow / own.
        federation = buildFederation();
        if (federation != null && federation.mode() != FederationService.Mode.SEED) {
            // Wired for FOLLOW and for OWN (a hub's prices move with its members' trends);
            // with no members yet the remote volume is zero and quotes are purely local.
            service.setTrendSource(federation, getConfig().getDouble("federation.max-influence-percent", 5.0) / 100.0);
        }
        federationNotice();

        // The public price feed (§M10): the market presenting
        // itself under the same identity — prices only.
        priceFeed = buildPriceFeed();
        priceFeed.publishProfile();

        var cmd = new MarketCommands(this, service, rebuilds);
        // Command parity (§M5): /backupmarket is the primary player
        // command — the same word and subcommands as the ArgutusNPCs
        // built-in market it will one day replace — and /market is a
        // registered alias surface over the SAME handlers.
        for (String name : java.util.List.of("backupmarket", "market")) {
            var pc = getCommand(name);
            if (pc != null) { pc.setExecutor(cmd); pc.setTabCompleter(cmd); }
        }
        // The Divinity parity set (§M5): one executor for every
        // Divinity-named door, registered as understudies.
        var parity = new com.argutus.market.command.DivinityParityCommands(this, service);
        for (String name : java.util.List.of("buy", "sell", "sellall", "handbuy", "handsell", "value", "information",
                "handinformation", "handvalue", "balance", "listbalances", "listitems", "sendcash",
                "xpbuy", "xpsell", "ebuy", "esell", "esellall", "evalue", "einfo", "ehandvalue",
                "editbal", "setbal", "clearbal", "setvalue", "setstock")) {
            var pc = getCommand(name);
            if (pc != null) { pc.setExecutor(parity); pc.setTabCompleter(parity); }
        }
        // The GUI hub (§M13, 0.2.0): /backupmarket bare and /market
        // gui open it; the chat prompt serves its custom amounts.
        var chatPrompt = new com.argutus.market.gui.ChatPrompt(this);
        var hub = new com.argutus.market.gui.MarketHub(this, service, chatPrompt);
        cmd.setGuiOpener(hub::openBoard);
        Bukkit.getPluginManager().registerEvents(hub, this);
        Bukkit.getPluginManager().registerEvents(chatPrompt, this);
        Bukkit.getPluginManager().registerEvents(this, this);

        // The minute tick (SYNC — server thread): lifecycle
        // transitions, then the mirroring passes (settlement on
        // return, the daily price snapshot, the balance sweep on
        // its own interval). In-memory and local-file work ONLY:
        // nothing in this task may touch the network (0.1.2 — the
        // transports block, and a blocked tick is a stalled server).
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            long now = System.currentTimeMillis();
            refreshReferenceBasis();
            service.evaluate(now);
            service.settleSweep(dayIndex(), now, id -> {
                String n = Bukkit.getOfflinePlayer(id).getName();
                return n == null ? id.toString() : n;
            });
            service.snapshotPass(dayIndex(), now);
            service.balanceSweepTick(this::gatherBalances, now);
        }, 1200L, 1200L);

        // The minute tick (ASYNC — never the server thread): the
        // public price feed and the federation pass. Both reach
        // the Nostr transports, whose WebSocket round trips block
        // with bounded timeouts — that waiting belongs out here.
        Bukkit.getScheduler().runTaskTimerAsynchronously(this, () -> {
            long now = System.currentTimeMillis();
            publishFeed(now);
            federationTick(now);
        }, 1200L, 1200L);

        getLogger().info("ArgutusMarket enabled — state: " + service.state()
                + ", shared store: " + sharedDir.getAbsolutePath());
    }

    @Override
    public void onDisable() {
        // The shutdown balance snapshot (§M7): the last sweep lands
        // on disable too, so a clean stop never loses balances.
        if (service != null) service.balanceSweepNow(this::gatherBalances, System.currentTimeMillis());
        if (store != null) store.save();
        if (federation != null) federation.saveState(federationStateFile());
        // Drain the Nostr executor with a bound: queued receipts
        // get their chance to land; a wedged relay cannot hang
        // the shutdown. (The file log already holds every act —
        // the Nostr copy is the off-box copy, never the only one.)
        if (nostrExecutor != null) {
            nostrExecutor.shutdown();
            try {
                if (!nostrExecutor.awaitTermination(10, TimeUnit.SECONDS)) nostrExecutor.shutdownNow();
            } catch (InterruptedException ie) {
                nostrExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    /** A join is a settlement retry beat (offline deposits make it global, not just the joiner's) — the NPCs §51 discipline. */
    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        service.settleSweep(dayIndex(), System.currentTimeMillis(), id -> {
            String n = Bukkit.getOfflinePlayer(id).getName();
            return n == null ? id.toString() : n;
        });
    }

    /** The current market day (epoch day in the configured zone) — the snapshot/cap day the NPCs original read from its town book. */
    public long dayIndex() {
        return LocalDate.now(dayZone).toEpochDay();
    }

    public MarketService service() { return service; }

    /** Every known player's real balance, for the balance sweep. Only reachable while an economy answers. */
    private Map<UUID, Double> gatherBalances() {
        Map<UUID, Double> out = new LinkedHashMap<>();
        for (OfflinePlayer p : Bukkit.getOfflinePlayers()) {
            out.put(p.getUniqueId(), economy.balance(p.getUniqueId()));
        }
        return out;
    }

    /** Inject the modded-item reference basis from config into the store (at load and on the tick, so config edits land without a restart — the NPCs discipline). The XP market's seed (§M12) joins the basis while it is enabled, unless the operator priced XP explicitly. The enchant basis (§M15) folds in from Divinity's enchant table while it lives — the file-basis snapshot for the reference-class commodities — with the last-good table kept across an outage. */
    private void refreshReferenceBasis() {
        Map<String, Double> table = referenceTable();
        if (xpEnabled()) {
            table.putIfAbsent(MarketService.XP_KEY, getConfig().getDouble("xp-market.seed-price", 0.05));
        }
        if (economy != null) {
            Map<String, EconomyPort.LiveEntry> liveEnchants = economy.liveEnchantEntries();
            if (!liveEnchants.isEmpty()) lastEnchantTable = liveEnchants;
            table = MarketService.withEnchantBasis(table, lastEnchantTable);
        }
        store.setReferenceBasis(table, getConfig().getDouble("price-book.default-reference-price", 1.0));
    }

    /** The config's reference-price table (positive entries only), read fresh each call. */
    private Map<String, Double> referenceTable() {
        Map<String, Double> table = new LinkedHashMap<>();
        var sec = getConfig().getConfigurationSection("price-book.reference-prices");
        if (sec != null) {
            for (String k : sec.getKeys(false)) {
                double v = sec.getDouble(k);
                if (v > 0) table.put(k, v);
            }
        }
        return table;
    }

    // ------------------------------------------------------------ §M9 event logs + §M10 public identity/feed

    /** This instance's id in the event stream: config first (two-server deployments MUST set distinct ids), else the server name. */
    private String resolveInstanceId() {
        String configured = getConfig().getString("instance-id", "");
        String raw = (configured != null && !configured.isBlank()) ? configured : Bukkit.getServer().getName();
        String clean = raw == null ? "" : raw.replaceAll("[^A-Za-z0-9._-]", "-");
        return clean.isBlank() ? "instance" : clean;
    }

    /**
     * The receipt stream (§M9): the file log ALWAYS runs (in the
     * shared store's events/ folder, so both instances' streams
     * co-locate and either can replay the whole). When the host
     * configures receipt relays, the same receipts ALSO publish
     * there as signed Nostr events under the market's one
     * identity (§M10) — to those relays and NOWHERE else.
     * Receipts contain balances and per-player trades: the relay
     * list is the privacy fence.
     */
    private EventLogPort buildEventLog(File sharedDir, String instanceId) {
        java.util.List<EventLogPort> logs = new java.util.ArrayList<>();
        logs.add(new FileEventLog(new File(sharedDir, "events"), instanceId, getLogger()));
        java.util.List<String> relays = getConfig().getStringList("nostr.relays");
        if (!relays.isEmpty()) {
            java.util.Set<String> trusted = new java.util.LinkedHashSet<>();
            for (String t : getConfig().getStringList("nostr.trusted-pubkeys")) {
                try { trusted.add(MarketEvent.hex(com.argutus.market.event.nostr.Bech32.keyBytes(t, "npub"))); }
                catch (RuntimeException bad) { getLogger().warning("ArgutusMarket: ignoring unparseable nostr.trusted-pubkeys entry."); }
            }
            logs.add(new NostrEventLog(signer, new WebSocketTransport(relays, 10_000, getLogger()), instanceId, trusted, getLogger(), nostrExecutor));
            getLogger().info("ArgutusMarket nostr receipts: publishing committed events to " + relays.size() + " configured relay(s), signed by the market identity.");
        }
        return new CompositeEventLog(logs);
    }

    /**
     * THE MARKET IDENTITY (§M10) — the operator's choice, three
     * modes: a configured bunker wins; a configured own key wins
     * over auto; auto (a keypair the plugin generates on first
     * run) fills the gap. A broken bunker/key config falls back
     * to auto with a loud warning rather than taking the market
     * down.
     *
     * DEDICATED KEY RULE: an own-key nsec must be a key made for
     * this market — never a personal nsec. The key is read once
     * into the signer and never written anywhere else.
     */
    private NostrSigner buildSigner() {
        String keyText = getConfig().getString("nostr.identity.private-key", "");
        String bunkerText = getConfig().getString("nostr.identity.bunker", "");
        NostrSigner.Mode mode = IdentityChoice.resolve(keyText, bunkerText);
        if (mode == NostrSigner.Mode.BUNKER) {
            try {
                var rpc = new Nip46BunkerRpc(Nip46BunkerRpc.parse(bunkerText), 20_000, getLogger());
                var bunker = new BunkerSigner(rpc, getLogger());
                getLogger().info("ArgutusMarket identity: BUNKER (NIP-46 remote signer) — market npub " + bunker.npub() + ". The key never touches this server.");
                return bunker;
            } catch (RuntimeException bad) {
                getLogger().warning("ArgutusMarket identity: the configured bunker is unusable (" + bad.getMessage() + ") — falling back to the auto-generated identity.");
            }
        } else if (mode == NostrSigner.Mode.OWN_KEY) {
            try {
                byte[] key = com.argutus.market.event.nostr.Bech32.keyBytes(resolveEnv(keyText), "nsec");
                var own = new LocalSigner(key, NostrSigner.Mode.OWN_KEY);
                getLogger().info("ArgutusMarket identity: OWN KEY (operator-supplied dedicated key) — market npub " + own.npub() + ".");
                return own;
            } catch (RuntimeException bad) {
                getLogger().warning("ArgutusMarket identity: the configured own key is unusable (" + bad.getMessage() + ") — falling back to the auto-generated identity.");
            }
        }
        NostrIdentity auto = NostrIdentity.loadOrCreate(new File(getDataFolder(), "market-identity.key"), getLogger());
        var signer = new LocalSigner(auto.seckey(), NostrSigner.Mode.AUTO);
        getLogger().info("ArgutusMarket identity: AUTO (plugin-generated) — market npub " + signer.npub() + ".");
        return signer;
    }

    /** A config value that may be an env:NAME indirection (keys live in host config/env only). */
    private static String resolveEnv(String text) {
        String t = text == null ? "" : text.trim();
        if (t.startsWith("env:")) {
            String name = t.substring(4).trim();
            String v = System.getenv(name);
            if (v == null || v.isBlank()) throw new IllegalArgumentException("environment variable " + name + " is not set");
            return v.trim();
        }
        return t;
    }

    /**
     * The public price feed (§M10): ON by default, one switch
     * turns it off. Publishes PRICES AND BOOK STATE ONLY from the
     * market's own identity to the feed's relay list (built-in
     * well-known public relays by default, config-overridable).
     */
    private PriceFeed buildPriceFeed() {
        boolean enabled = getConfig().getBoolean("nostr-feed.enabled", true);
        java.util.List<String> relays = getConfig().getStringList("nostr-feed.relays");
        if (relays.isEmpty()) {
            relays = java.util.List.of("wss://relay.damus.io", "wss://nos.lol", "wss://relay.snort.social");
        }
        long interval = getConfig().getLong("nostr-feed.interval-minutes", 15) * 60_000L;
        double threshold = getConfig().getDouble("nostr-feed.move-threshold-percent", 1.0);
        return new PriceFeed(signer, new WebSocketTransport(relays, 10_000, getLogger()), enabled, interval, threshold, getLogger(), nostrExecutor);
    }

    private void publishFeed(long now) {
        if (priceFeed == null || !priceFeed.enabled()) return;
        // The feed publishes the SHARED book (§M8): reload first, so
        // a snapshot the sister instance just wrote is what the world
        // sees — not this instance's stale in-memory view (0.1.2).
        store.reloadBookIfChanged();
        java.util.List<PriceFeed.Quote> quotes = new java.util.ArrayList<>();
        var latest = store.latest();
        for (String key : store.tradeableKeys()) {
            Double q = service.bookQuote(key);
            if (q == null) continue;
            double elasticity = com.argutus.market.store.SharedMarketStore.REFERENCE_ELASTICITY;
            if (latest != null && latest.entries().containsKey(key)) elasticity = latest.entries().get(key).elasticity();
            quotes.add(new PriceFeed.Quote(key, q, store.shadowQty(key), service.buyUnit(key), service.sellUnit(key), elasticity));
        }
        priceFeed.maybePublish(quotes, service.state().name(), dayIndex(), now);
    }

    /** The market's public Nostr address (for /market status). */
    public String marketNpub() {
        return signer == null ? "(identity unavailable)" : signer.npub();
    }

    /** Whether the XP market (§M12) is enabled here — config-gated, default on. */
    public boolean xpEnabled() {
        return getConfig().getBoolean("xp-market.enabled", true);
    }

    // ------------------------------------------------------------ federation (§M11)

    private FederationService buildFederation() {
        String modeText = getConfig().getString("market.book-source", "seed");
        FederationService.Mode mode = switch (modeText == null ? "seed" : modeText.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "follow" -> FederationService.Mode.FOLLOW;
            case "own" -> FederationService.Mode.OWN;
            default -> FederationService.Mode.SEED;
        };
        String upstreamHex = null;
        String npubText = getConfig().getString("market.upstream-npub", "");
        if (npubText != null && !npubText.isBlank()) {
            try { upstreamHex = MarketEvent.hex(com.argutus.market.event.nostr.Bech32.keyBytes(npubText, "npub")); }
            catch (RuntimeException bad) { getLogger().warning("ArgutusMarket federation: market.upstream-npub is unparseable — federation is off until it is fixed."); }
        }
        java.util.List<String> relays = getConfig().getStringList("market.upstream-relays");
        if (relays.isEmpty()) relays = java.util.List.of("wss://relay.damus.io", "wss://nos.lol", "wss://relay.snort.social");
        federationTransport = new WebSocketTransport(relays, 10_000, getLogger());
        java.util.Set<String> denylist = new java.util.LinkedHashSet<>();
        for (String w : getConfig().getStringList("federation.denylist")) {
            try { denylist.add(MarketEvent.hex(com.argutus.market.event.nostr.Bech32.keyBytes(w, "npub"))); }
            catch (RuntimeException bad) { getLogger().warning("ArgutusMarket federation: ignoring unparseable denylist entry."); }
        }
        com.argutus.market.logic.BehaviorMonitor.Config defaults = com.argutus.market.logic.BehaviorMonitor.Config.defaults();
        com.argutus.market.logic.BehaviorMonitor.Config behavior = new com.argutus.market.logic.BehaviorMonitor.Config(
                getConfig().getDouble("federation.behavior.flag-cost", defaults.flagCost()),
                getConfig().getDouble("federation.behavior.restore-per-clean-window", defaults.restorePerCleanWindow()),
                getConfig().getDouble("federation.behavior.deweight-threshold", defaults.deweightThreshold()),
                getConfig().getDouble("federation.behavior.quarantine-threshold", defaults.quarantineThreshold()),
                getConfig().getInt("federation.behavior.quarantine-windows-to-revoke", defaults.quarantineWindowsToRevoke()),
                getConfig().getDouble("federation.behavior.consistency-tolerance-percent", defaults.consistencyTolerance() * 100) / 100.0,
                getConfig().getInt("federation.behavior.consistency-windows-to-flag", defaults.consistencyWindowsToFlag()),
                getConfig().getInt("federation.behavior.cap-probe-windows-to-flag", defaults.capProbeWindowsToFlag()),
                getConfig().getDouble("federation.behavior.plausibility-factor", defaults.plausibilityFactor()),
                getConfig().getInt("federation.behavior.plausibility-windows-to-flag", defaults.plausibilityWindowsToFlag()));
        FederationService fed = new FederationService(mode, upstreamHex, denylist,
                getConfig().getDouble("federation.per-reporter-volume-cap", 1000),
                getConfig().getLong("federation.trend-window-minutes", 60) * 60_000L,
                System.currentTimeMillis(), behavior);
        fed.loadState(federationStateFile());
        fed.setEvents(new FederationService.Events() {
            @Override public void joined(String pub, String name) {
                getLogger().info("ArgutusMarket federation: market joined — " + name + " ("
                        + com.argutus.market.event.nostr.Bech32.npubOf(MarketEvent.unhex(pub)) + "). Its trend reports now count, inside the influence fences.");
                service.noteExternalEvent("FEDERATION_JOIN", Map.of("member", pub, "name", name == null ? "" : name));
                fed.saveState(federationStateFile());
            }
            @Override public void revoked(String pub, String reason) {
                getLogger().warning("ArgutusMarket federation: member revoked — "
                        + com.argutus.market.event.nostr.Bech32.npubOf(MarketEvent.unhex(pub)) + " (" + reason + ")");
                service.noteExternalEvent("FEDERATION_REVOKE", Map.of("member", pub, "reason", reason));
                fed.saveState(federationStateFile());
            }
            @Override public void behavior(String pub, java.util.List<com.argutus.market.logic.BehaviorMonitor.Signal> flags, double score, String action) {
                service.noteExternalEvent("FEDERATION_BEHAVIOR", Map.of("member", pub,
                        "flags", flags.toString(), "score", String.valueOf(Math.round(score)), "action", action));
            }
            @Override public void alert(String message) { getLogger().warning("ArgutusMarket " + message); }
        });
        return fed;
    }

    private java.io.File federationStateFile() {
        return new java.io.File(getDataFolder(), "federation-state.txt");
    }

    /** The first-run notice (§M11): plain language, in the console, whenever an upstream is in play. No silent dependency, ever. */
    private void federationNotice() {
        if (federation == null || federation.mode() == FederationService.Mode.OWN || federation.upstreamPubkeyHex() == null) return;
        String npub = com.argutus.market.event.nostr.Bech32.npubOf(MarketEvent.unhex(federation.upstreamPubkeyHex()));
        if (federation.mode() == FederationService.Mode.SEED) {
            getLogger().info("ArgutusMarket federation: this market's prices will be SEEDED once from the upstream market " + npub
                    + " (its public price feed). The seed is a one-time import of public prices; nothing is ever sent from this server. From the seed on, the book is yours and diverges freely. To run entirely on your own book, set market.book-source: own.");
        } else {
            getLogger().info("ArgutusMarket federation: this market FOLLOWS the upstream market " + npub
                    + " — your market's trade trends are shared privately (Nostr DM) with your upstream and its prices partly shape yours: one market, by choice. Money never leaves this server; only demand signals travel. To run entirely on your own book, set market.book-source: own.");
        }
    }

    private void federationTick(long now) {
        if (federation == null || federationTransport == null) return;
        // SEED: a one-time import at first run, retried until it lands.
        if (federation.mode() == FederationService.Mode.SEED
                && federation.upstreamPubkeyHex() != null
                && !store.bookSeeded() && store.latest() == null) {
            UpstreamBook.fetchBook(federationTransport, federation.upstreamPubkeyHex()).ifPresent(book -> {
                store.recordSnapshot(book.day(), book.entries(), getConfig().getInt("price-book.snapshot-retention-days", 7));
                store.markBookSeeded();
                store.save();
                getLogger().info("ArgutusMarket federation: seeded the price book from the upstream market ("
                        + book.entries().size() + " items, upstream day " + book.day() + "). The book is this server's own from here.");
            });
            return;
        }
        if (signer == null || signer.dmCrypto() == null) return;
        // INBOX: joins, trend reports, upstream aggregates — in every mode (a market in own mode can still BE a hub).
        try {
            for (String json : federationTransport.fetchGiftWraps(signer.pubkeyHex(), 50)) {
                var e = com.argutus.market.event.nostr.NostrEvents.parse(json);
                if (e == null) continue;
                var unwrapped = com.argutus.market.event.nostr.Nip17.unwrap(e, signer.dmCrypto());
                if (unwrapped == null) continue;
                String sender = unwrapped.senderPubkey();
                federation.handleInbound(sender, unwrapped.content(), () -> memberBookOf(sender), now);
            }
        } catch (RuntimeException ignored) {}
        // FOLLOW: join once, report our trends upstream; send our aggregate back down to registered members.
        if (federation.trendsActive() && federation.windowElapsed(now)) {
            long nowSeconds = now / 1000;
            if (federation.upstreamPubkeyHex() != null) {
                if (!joinRequestSent) {
                    sendDm(federation.upstreamPubkeyHex(), FederationService.buildJoinRequest(
                            "Argutus Market", String.join(",", getConfig().getStringList("price-feed.relays"))), nowSeconds);
                    joinRequestSent = true;
                }
                sendDm(federation.upstreamPubkeyHex(), federation.buildReport(now, false), nowSeconds);
            }
            String aggregate = federation.buildReport(now, true);
            for (String member : federation.audiencePubs()) sendDm(member, aggregate, nowSeconds);
            federation.rollWindow(now);
            federation.saveState(federationStateFile());
        }
    }

    /** A member's current published book, as behavior-check input (its public feed, signature-verified by author). */
    private Map<String, com.argutus.market.logic.BehaviorMonitor.BookSnap> memberBookOf(String memberPubkeyHex) {
        Map<String, com.argutus.market.logic.BehaviorMonitor.BookSnap> out = new java.util.LinkedHashMap<>();
        UpstreamBook.fetchBook(federationTransport, memberPubkeyHex).ifPresent(book ->
                book.entries().forEach((k, v) -> out.put(k, new com.argutus.market.logic.BehaviorMonitor.BookSnap(v.price(), v.quantity(), v.elasticity()))));
        return out;
    }

    private void sendDm(String recipientPubkeyHex, String content, long nowSeconds) {
        try {
            var wrap = com.argutus.market.event.nostr.Nip17.wrap(content, signer, signer.dmCrypto(), recipientPubkeyHex, nowSeconds);
            federationTransport.publish(wrap.toJson());
        } catch (RuntimeException ex) {
            getLogger().fine("ArgutusMarket federation: DM send failed (" + ex.getMessage() + ")");
        }
    }

    public FederationService federation() { return federation; }

    /** Federation member lines for /market status: per-member score, weight, and active flags (§M11 behavior check). */
    public java.util.List<String> federationMemberLines() {
        if (federation == null || federation.federationSize() == 0) return java.util.List.of();
        java.util.List<String> out = new java.util.ArrayList<>();
        out.add("§7Federation members: §f" + federation.federationSize());
        for (FederationService.MemberView m : federation.membersView()) {
            String npub = com.argutus.market.event.nostr.Bech32.npubOf(MarketEvent.unhex(m.pubkeyHex()));
            out.add("§7- §f" + (m.name() == null || m.name().isBlank() ? npub.substring(0, 16) + "…" : m.name())
                    + " §7score §f" + Math.round(m.score())
                    + " §7weight §f" + String.format(java.util.Locale.ROOT, "%.2f", m.weight())
                    + (m.denied() ? " §cDENIED" : m.quarantined() ? " §cQUARANTINED" : "")
                    + (m.flags().isEmpty() ? "" : " §7flags §f" + m.flags()));
        }
        return out;
    }

    /** The book-source line for /market status (§M11): the source is always on display, never silent. */
    public String bookSourceLine() {
        if (federation == null) return "own";
        return switch (federation.mode()) {
            case OWN -> "own";
            case SEED -> federation.upstreamPubkeyHex() == null
                    ? "own (no upstream configured)"
                    : "upstream " + com.argutus.market.event.nostr.Bech32.npubOf(MarketEvent.unhex(federation.upstreamPubkeyHex()))
                        + (store.bookSeeded() ? " (seeded — the book is this server's own now)" : " (seed pending)");
            case FOLLOW -> {
                StringBuilder sb = new StringBuilder("following ");
                sb.append(federation.upstreamPubkeyHex() == null ? "(no upstream configured)"
                        : com.argutus.market.event.nostr.Bech32.npubOf(MarketEvent.unhex(federation.upstreamPubkeyHex())));
                sb.append("; federation size ").append(federation.federationSize());
                sb.append("; last trend sync ").append(federation.lastSyncMillis() == 0 ? "never" : new java.util.Date(federation.lastSyncMillis()).toString());
                sb.append("; remote influence ").append(Math.round(federation.remoteInfluenceShare() * 100)).append("%");
                yield sb.toString();
            }
        };
    }

    /** Which identity mode is active (for /market status). */
    public String identityModeLine() {
        if (signer == null) return "unavailable";
        return switch (signer.mode()) {
            case AUTO -> "auto-generated by the plugin";
            case OWN_KEY -> "operator-supplied dedicated key";
            case BUNKER -> "NIP-46 bunker (remote signer — the key is not on this server)";
        };
    }

    public String feedStatusLine() {
        if (priceFeed == null) return "unavailable";
        return priceFeed.enabled() ? "on — the price book is broadcast on Nostr" : "off (config: nostr-feed.enabled)";
    }

    // ------------------------------------------------------------ forever mode: this plugin as the Vault economy

    private void registerPromotedEconomy() {
        if (promotedEconomy == null) {
            promotedEconomy = new PromotedEconomy(store,
                    getConfig().getString("economy.currency-name-singular", "coin"),
                    getConfig().getString("economy.currency-name-plural", "coins"));
        }
        Bukkit.getServicesManager().register(Economy.class, promotedEconomy, this, ServicePriority.High);
        getLogger().warning("ArgutusMarket: registered as the Vault economy provider (forever mode).");
    }

    private void unregisterPromotedEconomy() {
        if (promotedEconomy != null) {
            Bukkit.getServicesManager().unregister(Economy.class, promotedEconomy);
        }
    }
}
