package com.argutus.market;

import com.argutus.market.command.DivinityParityCommands;
import com.argutus.market.command.EnchantItems;
import com.argutus.market.command.MailCommands;
import com.argutus.market.command.MarketCommands;
import com.argutus.market.command.SellInspector;
import com.argutus.market.hook.DePlaceholderExpansion;
import com.argutus.market.hook.FactionsHook;
import com.argutus.market.logic.MarketTaxMath;
import com.argutus.market.logic.ItemAliases;
import com.argutus.market.economy.DivinityBookExport;
import com.argutus.market.economy.DivinityEconomyPort;
import com.argutus.market.economy.DivinityFiles;
import com.argutus.market.economy.EarlyRegistration;
import com.argutus.market.economy.EconomyPort;
import com.argutus.market.economy.PromotedEconomy;
import com.argutus.market.economy.ProviderDecision;
import com.argutus.market.economy.StandaloneEconomyPort;
import com.argutus.market.mail.MailCourier;
import com.argutus.market.mail.MailStore;
import com.argutus.market.service.MailService;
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
import com.argutus.market.sync.RelaySyncEngine;
import com.argutus.market.sync.SyncCursor;
import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
 * ArgutusNPCs, ported faithfully. Since 0.3.0 the plugin is
 * its own economy by default (§M16): standalone mode, Nostr
 * relay sync cross-server, cross-server mail (§M17), and
 * DivinityEconomy reduced to a one-time import source /
 * legacy-mirror source. In legacy-mirror mode the 0.2.0
 * lifecycle still applies — mirror Divinity, and outlive it
 * permanently if it dies (§M7). Since 0.3.1 (§M18) the
 * standalone Vault economy registers during onLoad, before
 * any plugin enables, so dependents that hard-check for a
 * provider at their own enable always find one.
 *
 * This class is only wiring: the store, the economy port for
 * the configured mode, the service, the commands, the periodic
 * passes (lifecycle tick, settlement, snapshots, balance
 * sweeps, the continuity export, mail expiry), the async sync
 * + courier tick, and — when this market is the economy —
 * registering this plugin as the Vault economy.
 */
public final class ArgutusMarket extends JavaPlugin implements Listener {

    private SharedMarketStore store;
    private EconomyPort economy;
    private MarketService service;
    private PromotedEconomy promotedEconomy;
    /** 0.3.0 (§M16): the economy mode — standalone (this plugin IS the economy; Divinity is a one-time import source) vs legacy-mirror (the 0.2.0 wiring). */
    private boolean standaloneMode;
    /** False only when the standalone provider decision BLOCKED registration (a foreign Vault economy + no take-over): the market then opens read-only. */
    private boolean providerArmed = true;
    /** A deliberate take-over registers at Highest so the foreign provider is actually displaced. */
    private boolean takeoverPriority;
    /** 0.3.1 (§M18): the onLoad early-registration bookkeeping — carries the load-time provider decision across the load → enable boundary and guards against double registration. Inactive in legacy-mirror mode. */
    private EarlyRegistration earlyRegistration;
    private FileEventLog fileEventLog;
    private RelaySyncEngine syncEngine;
    private DivinityBookExport divinityExport;
    private MailStore mailStore;
    private MailService mailService;
    /** §M20 (0.4.0): Divinity's shorthand alias tables — loaded at enable, reloaded by the Divinity import. */
    private ItemAliases itemAliases = ItemAliases.empty();
    /** §M24 (0.4.4): the Factions seam for the purchase tax — reflective, softdepend, standalone-safe. */
    private FactionsHook factionsHook;
    private MarketCommands marketCommands;
    private DivinityParityCommands parityCommands;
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

    /**
     * EARLY REGISTRATION (§M18, 0.3.1): in standalone mode the
     * Vault economy registers HERE, during load — before ANY
     * plugin's onEnable runs. Dependents that check the
     * ServicesManager at their own enable (ArgutusCompanies
     * and ArgutusFactions hard-disable when no provider
     * exists — the outage this fixes) therefore always find
     * one; plugin.yml's loadbefore makes the ordering
     * explicit. Data-folder reads are legal during onLoad, so
     * the store and the Vault face are constructed now: a call
     * arriving between load and enable is served from the
     * loaded book by PromotedEconomy, which delegates to the
     * store and nothing else — fail-safe, never an NPE from a
     * half-built plugin. Legacy-mirror mode registers NOTHING
     * here: Divinity remains the provider and onEnable
     * behaves exactly as in 0.3.0.
     */
    @Override
    public void onLoad() {
        standaloneMode = !"legacy-mirror".equalsIgnoreCase(
                getConfig().getString("market.economy-mode", "standalone"));
        earlyRegistration = EarlyRegistration.atLoad(standaloneMode,
                getConfig().getBoolean("market.take-over-economy", false),
                existingEconomyName());
        if (!earlyRegistration.active()) return;
        store = new SharedMarketStore(resolveSharedDir());
        store.load();
        economy = new StandaloneEconomyPort(store);
        promotedEconomy = new PromotedEconomy(store,
                getConfig().getString("economy.currency-name-singular", "coin"),
                getConfig().getString("economy.currency-name-plural", "coins"));
        var decision = earlyRegistration.decision();
        switch (decision.outcome()) {
            case REGISTER -> {
                registerVaultEconomy(ServicePriority.High);
                getLogger().info("ArgutusMarket: standalone mode — registered as the Vault economy provider during onLoad (§M18), before any plugin enables, so dependents enabling after this plugin always find a provider.");
            }
            case TAKEOVER -> {
                takeoverPriority = true;
                registerVaultEconomy(ServicePriority.Highest);
                getLogger().warning("ArgutusMarket: standalone TAKE-OVER — " + decision.foreignProvider()
                        + " is registered as the Vault economy and market.take-over-economy is set, so this market registers OVER it (highest priority) during onLoad (§M18). This is the deliberate migration posture.");
            }
            case BLOCKED -> getLogger().warning("ArgutusMarket: standalone mode but " + decision.foreignProvider()
                    + " is the registered Vault economy and market.take-over-economy is NOT set — no provider will be registered; this market opens READ-ONLY at enable until the operator resolves the conflict.");
            case NOT_APPLICABLE -> { /* standalone only — unreachable here */ }
        }
    }

    /** The shared store's directory: config shared-store.path, absolute or relative to the data folder. */
    private File resolveSharedDir() {
        String sharedPath = getConfig().getString("shared-store.path", "shared");
        File sharedDir = new File(sharedPath);
        if (!sharedDir.isAbsolute()) sharedDir = new File(getDataFolder(), sharedPath);
        return sharedDir;
    }

    /**
     * The one Vault registration call (§M18): used by the
     * onLoad early path and by the enable-time promotion hook.
     * The EarlyRegistration bookkeeping is marked here, in the
     * same breath as the registration itself, so the two paths
     * can never both fire.
     */
    private void registerVaultEconomy(ServicePriority priority) {
        Bukkit.getServicesManager().register(Economy.class, promotedEconomy, this, priority);
        if (earlyRegistration != null) earlyRegistration.markRegistered();
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadItemAliases();

        String zoneName = getConfig().getString("day-zone", "");
        if (zoneName != null && !zoneName.isBlank()) {
            try { dayZone = ZoneId.of(zoneName.trim()); }
            catch (RuntimeException bad) { getLogger().warning("ArgutusMarket: bad day-zone '" + zoneName + "' — using the server default zone."); }
        }

        File sharedDir = resolveSharedDir();
        if (store == null) {
            // Legacy-mirror mode (standalone built its store during onLoad, §M18).
            store = new SharedMarketStore(sharedDir);
            store.load();
        }
        refreshReferenceBasis();

        nostrExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "ArgutusMarket-Nostr");
            t.setDaemon(true);
            return t;
        });

        // Economy mode (§M16, 0.3.0): standalone is the default —
        // this plugin IS the economy and DivinityEconomy is never
        // consulted at runtime (it remains only as the one-time
        // import's source). legacy-mirror keeps the exact 0.2.0
        // wiring for deployments that have not migrated yet.
        standaloneMode = !"legacy-mirror".equalsIgnoreCase(
                getConfig().getString("market.economy-mode", "standalone"));
        if (economy == null) {
            // Standalone built its port during onLoad (§M18); legacy-mirror builds here, as in 0.3.0.
            economy = standaloneMode ? new StandaloneEconomyPort(store) : new DivinityEconomyPort(this);
        }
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
        // §M24 (0.4.4): the faction purchase tax. The hook is
        // reflective and retries transient absence (this plugin
        // loadbefore Factions, so it enables first); with no
        // Factions at all the fee simply never applies.
        factionsHook = new FactionsHook(getLogger());
        service.setTaxCollector((tax, fee) -> factionsHook.treasuryDeposit(tax.factionId(), fee));
        if (!service.tradingEnabled()) {
            getLogger().warning("ArgutusMarket: market.trading-enabled is FALSE — MIRROR MODE: this instance mirrors DivinityEconomy, sweeps balances, and broadcasts its price book, but every trade refuses; trading still runs through the live market.");
        }
        // The standalone provider decision (§M16) lands BEFORE
        // startup: standalone pins the state to PROMOTED inside
        // onStartup, which fires the registration hook — the
        // decision decides whether that hook may register, and
        // at what priority. A foreign Vault economy is never
        // silently hijacked: without take-over the market opens
        // read-only and every money act names the conflict.
        service.setStandaloneMode(standaloneMode);
        if (standaloneMode) {
            boolean takeOver = getConfig().getBoolean("market.take-over-economy", false);
            // §M18: the decision was made during onLoad and is
            // reused verbatim — re-deciding here would see this
            // market's own early registration and lose the
            // take-over / blocked facts. The fresh decide is
            // only a fallback for a host that skipped onLoad.
            var decision = (earlyRegistration != null && earlyRegistration.active())
                    ? earlyRegistration.decision()
                    : ProviderDecision.decide(true, takeOver, existingEconomyName(), "ArgutusMarket");
            boolean registeredAtLoad = earlyRegistration != null && earlyRegistration.registered();
            switch (decision.outcome()) {
                case REGISTER -> getLogger().info(registeredAtLoad
                        ? "ArgutusMarket: standalone mode — this market registered as the Vault economy during onLoad (§M18)."
                        : "ArgutusMarket: standalone mode — no foreign Vault economy registered; this market will register as the economy.");
                case TAKEOVER -> {
                    takeoverPriority = true;
                    if (!registeredAtLoad) {
                        getLogger().warning("ArgutusMarket: standalone TAKE-OVER — " + decision.foreignProvider()
                                + " is registered as the Vault economy and market.take-over-economy is set, so this market registers OVER it (highest priority). This is the deliberate migration posture.");
                    }
                }
                case BLOCKED -> {
                    providerArmed = false;
                    service.setProviderBlocked(ProviderDecision.blockedRefusal(decision.foreignProvider()));
                    getLogger().severe("ArgutusMarket: standalone mode but " + decision.foreignProvider()
                            + " is the registered Vault economy and market.take-over-economy is NOT set — this market opens READ-ONLY (no provider registration, money acts refuse) until the operator resolves the conflict.");
                }
                case NOT_APPLICABLE -> { /* legacy mode — unreachable here */ }
            }
        }
        service.onStartup(System.currentTimeMillis());

        // The modded-item registry scan (§M21, 0.4.1): the book
        // is seeded from DivinityEconomy's vanilla tables, so
        // without this pass every modded item on the hybrid
        // server stands in no book entry. onEnable runs after
        // mod registration on Mohist/Youer (the registry is
        // complete by the time any plugin enables), so the
        // walk sees every item the server carries. The scan is
        // wrapped so it can NEVER fail the enable: a scan
        // exception logs a warning and the market enables
        // without it; /market scan retries on demand.
        if (getConfig().getBoolean("market.scan-modded-on-startup", true)) {
            try {
                var scan = runModdedScan("STARTUP");
                getLogger().info("ArgutusMarket: modded-item scan (startup): " + scan.added()
                        + " new modded item(s) seeded into the book at " + scan.seedPrice()
                        + " — the book now holds " + store.tradeableKeys().size() + " tradeable keys.");
            } catch (RuntimeException ex) {
                getLogger().warning("ArgutusMarket: the startup modded-item scan failed (" + ex
                        + ") — the market enables without it; run /market scan to retry.");
            }
        }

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
        marketCommands = cmd;
        cmd.setItemAliases(itemAliases);
        // The one-time Divinity import (§M16): the host supplies
        // the source — DivinityEconomy's data folder beside this
        // plugin's folder in plugins/. In standalone mode this
        // command is the ONLY code path that ever reads it.
        // §M20: the alias tables ride the import — a successful
        // import reloads them from Divinity's live files, so a
        // fresh install picks up the operator's tables with the
        // prices.
        cmd.setImporter(force -> {
            var result = service.importDivinity(
                    new DivinityFiles(new File(getDataFolder().getParentFile(), "DivinityEconomy")),
                    force, dayIndex(), System.currentTimeMillis());
            if (result.ok()) loadItemAliases();
            return result;
        });

        // Cross-server mail (§M17): the local mail desk, the
        // courier over the sync relays (content only ever inside
        // NIP-17 wraps between market identities), and the
        // service. No courier (no relays or no DM crypto) leaves
        // mail working on this instance only, loudly logged.
        if (getConfig().getBoolean("mail.enabled", true)) {
            mailStore = new MailStore(new File(getDataFolder(), "mail"));
            mailStore.load();
            MailCourier courier = null;
            java.util.List<String> syncRelays = getConfig().getStringList("nostr.relays");
            if (signer != null && signer.dmCrypto() != null && !syncRelays.isEmpty()) {
                courier = new MailCourier(signer, new WebSocketTransport(syncRelays, 10_000, getLogger()), getLogger());
            } else {
                getLogger().warning("ArgutusMarket mail: no courier (sync relays unconfigured or the identity cannot do NIP-17) — mail works on THIS server only until relays are configured.");
            }
            var mailConfig = new MailService.Config(
                    getConfig().getLong("mail.expiry-days", 30) * 86_400_000L,
                    getConfig().getBoolean("mail.notify-linked", true),
                    getConfig().getInt("mail.max-attachments", 9),
                    getConfig().getInt("mail.max-body-chars", 1000),
                    60_000L, 10L * 60_000L);
            mailService = new MailService(mailStore, service, courier, mailConfig, getLogger());
            var mailCmd = new MailCommands(this, mailService, platformTag());
            cmd.setMailCommands(mailCmd);
            var mailPc = getCommand("mail");
            if (mailPc != null) { mailPc.setExecutor(mailCmd); mailPc.setTabCompleter(mailCmd); }
            Bukkit.getPluginManager().registerEvents(mailCmd, this);
        }

        // Relay sync (§M16): the receipt stream IS the sync
        // payload — instances sharing the market identity and
        // the operator's private sync relays replicate book,
        // balances, mail claims, and the directory by applying
        // each other's signed, hash-chained events. The shared
        // store remains as cache/fallback. All transport I/O
        // runs on the async tick below (the 0.1.2 law).
        if ("nostr".equalsIgnoreCase(getConfig().getString("market.sync-transport", "nostr"))
                && !getConfig().getStringList("nostr.relays").isEmpty() && signer != null) {
            File cursorFile = new File(getDataFolder(), "sync-cursor.txt");
            syncEngine = new RelaySyncEngine(signer,
                    new WebSocketTransport(getConfig().getStringList("nostr.relays"), 10_000, getLogger()),
                    store,
                    () -> fileEventLog == null ? java.util.List.of() : fileEventLog.replay(),
                    resolveInstanceId(), this::trustedSyncAuthors,
                    SyncCursor.load(cursorFile), cursorFile,
                    settings.snapshotRetentionDays(), getLogger());
            syncEngine.setExtraApplier(e -> { if (mailService != null) mailService.applyRemoteEvent(e); });
            syncEngine.setStateName(() -> service.state().name());
            getLogger().info("ArgutusMarket sync: Nostr relay sync is the cross-server transport (relays: "
                    + getConfig().getStringList("nostr.relays").size() + " configured). The shared store remains as local cache/fallback.");
        } else {
            getLogger().info("ArgutusMarket sync: relay sync inactive (transport '" + getConfig().getString("market.sync-transport", "nostr")
                    + "', " + getConfig().getStringList("nostr.relays").size() + " sync relays) — the shared store carries cross-server state, as in 0.2.0.");
        }

        // The NPCs continuity export (§M16): in standalone mode
        // the market maintains a Divinity-format copy of its
        // book at the configured path, so file-reading consumers
        // (ArgutusNPCs' MarketPriceHook) keep pricing from
        // Argutus data after DivinityEconomy is removed. In
        // legacy-mirror Divinity owns its files — no export.
        {
            String exportPath = getConfig().getString("export.divinity-path", "divinity-export");
            File exportDir = new File(exportPath);
            if (!exportDir.isAbsolute()) exportDir = new File(getDataFolder(), exportPath);
            divinityExport = new DivinityBookExport(standaloneMode, exportDir);
            if (standaloneMode) {
                getLogger().info("ArgutusMarket export: maintaining the Divinity-format book export at " + exportDir.getAbsolutePath()
                        + " (materials.yml + enchants.yml, refreshed on the snapshot cadence) for file-reading consumers.");
            }
        }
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
        var parity = new DivinityParityCommands(this, service, itemAliases);
        parityCommands = parity;
        for (String name : java.util.List.of("buy", "sell", "sellall", "handbuy", "handsell", "value", "information",
                "handinformation", "handvalue", "balance", "listbalances", "listitems", "sendcash",
                "xpbuy", "xpsell", "ebuy", "esell", "esellall", "evalue", "einfo", "ehandvalue",
                "editbal", "setbal", "clearbal", "setvalue", "setstock",
                "ping", "ehelp", "esetvalue", "esetstock", "banitem", "banenchant", "reload", "save")) {
            var pc = getCommand(name);
            if (pc != null) { pc.setExecutor(parity); pc.setTabCompleter(parity); }
        }
        // The %de_*% placeholders (§M20, GAP-18): registered only
        // when PlaceholderAPI is present (a softdepend).
        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) {
            try {
                new DePlaceholderExpansion(this, service, itemAliases).register();
                getLogger().info("ArgutusMarket: registered the %de_*% PlaceholderAPI expansion (Divinity parity, §M20).");
            } catch (Throwable t) {
                getLogger().warning("ArgutusMarket: PlaceholderAPI expansion registration failed: " + t);
            }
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
            // The NPCs continuity export rides the snapshot cadence (§M16): it rewrites only when the book moved.
            if (divinityExport != null) divinityExport.tick(store, service::bookQuote);
            // Mail expiry (§M17): local bookkeeping + money legs only — refunds and fund returns credit through the books; the return-mail wraps publish on the async courier tick.
            if (mailService != null) mailService.expiryPass(now);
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

        // The sync tick (ASYNC — never the server thread): relay
        // sync (§M16) and the mail courier (§M17). Both block on
        // WebSocket round trips with bounded timeouts; a relay
        // outage here queues work in the local outbox/store and
        // never touches trading or the server thread.
        long syncPeriodTicks = Math.max(200L, getConfig().getLong("sync.interval-seconds", 45) * 20L);
        Bukkit.getScheduler().runTaskTimerAsynchronously(this, () -> {
            long now = System.currentTimeMillis();
            if (syncEngine != null) syncEngine.tick(now);
            if (mailService != null) mailService.courierTick(now);
        }, syncPeriodTicks, syncPeriodTicks);

        getLogger().info("ArgutusMarket enabled — state: " + service.state()
                + ", shared store: " + sharedDir.getAbsolutePath());
    }

    @Override
    public void onDisable() {
        // The shutdown balance snapshot (§M7): the last sweep lands
        // on disable too, so a clean stop never loses balances.
        if (service != null) service.balanceSweepNow(this::gatherBalances, System.currentTimeMillis());
        if (store != null) store.save();
        if (mailStore != null) mailStore.save();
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
        // Mail (§M17): a join refreshes the identity directory (names are how mail is addressed) and announces waiting mail.
        if (mailService != null) {
            mailService.observeName(e.getPlayer().getUniqueId(), e.getPlayer().getName(), System.currentTimeMillis());
            int unread = mailService.unreadCount(e.getPlayer().getUniqueId());
            if (unread > 0) {
                e.getPlayer().sendMessage("§6You have " + unread + " unread mail — §f/mail inbox§6 to read it. Mail follows you across every connected server.");
            }
        }
    }

    /** The current market day (epoch day in the configured zone) — the snapshot/cap day the NPCs original read from its town book. */
    public long dayIndex() {
        return LocalDate.now(dayZone).toEpochDay();
    }

    /**
     * Run the modded-item registry scan (§M21): gather this
     * server's registry item keys and hand them to the service
     * with the configured seed price. The one entry point both
     * the startup leg and /market scan call, so the two runs
     * are the same act with different actors.
     */
    public MarketService.ScanResult runModdedScan(String actor) {
        return service.scanModdedItems(actor, registryItemKeys(),
                getConfig().getDouble("market.modded-seed-price", 1.0), System.currentTimeMillis());
    }

    /**
     * Every item key in this server's registry: the Material
     * table IS the item registry a Bukkit-family server exposes
     * — on the hybrid (Mohist/Youer) the mods' items stand in
     * it under their own namespaces, on a vanilla server every
     * entry is minecraft:-namespaced and the scan provably
     * adds nothing. Keys are the raw registry keys
     * (namespace:path); ItemKeys canonicalisation — the one
     * identity rule — happens in the scan seam.
     */
    private java.util.List<String> registryItemKeys() {
        java.util.List<String> keys = new java.util.ArrayList<>();
        for (Material mat : Material.values()) {
            if (mat.isItem()) keys.add(mat.getKey().toString());
        }
        return keys;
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

    /**
     * Load Divinity's shorthand alias tables (§M20, GAP-21):
     * DivinityEconomy's own live files win when they exist beside
     * this plugin (an operator-edited table is the freshest
     * truth); otherwise the bundled resources extracted from
     * Divinity's live data folder ship the table. Applied to every
     * surface that resolves item arguments.
     */
    private void loadItemAliases() {
        File divinityDir = new File(getDataFolder().getParentFile(), "DivinityEconomy");
        var materials = ItemAliases.parseTable(readAliasSource(divinityDir, "materialAliases.yml", "material-aliases.yml"));
        var potions = ItemAliases.parseTable(readAliasSource(divinityDir, "potionAliases.yml", "potion-aliases.yml"));
        var enchants = ItemAliases.parseTable(readAliasSource(divinityDir, "enchantAliases.yml", "enchant-aliases.yml"));
        itemAliases = new ItemAliases(materials, potions, enchants);
        EnchantItems.setAliasTable(itemAliases.enchantAliasTable());
        if (marketCommands != null) marketCommands.setItemAliases(itemAliases);
        if (parityCommands != null) parityCommands.setItemAliases(itemAliases);
        getLogger().info("ArgutusMarket: Divinity alias tables loaded — " + itemAliases.itemAliasCount()
                + " item aliases, " + itemAliases.enchantAliasCount() + " enchant aliases (§M20).");
    }

    /** One alias table's text: Divinity's live file when present, else the bundled resource; empty when neither exists. */
    private String readAliasSource(File divinityDir, String liveName, String resourceName) {
        File live = new File(divinityDir, liveName);
        if (live.isFile()) {
            try { return Files.readString(live.toPath(), StandardCharsets.UTF_8); }
            catch (Exception e) { getLogger().warning("ArgutusMarket: could not read " + live + " (" + e + ") — falling back to the bundled alias table."); }
        }
        try (InputStream in = getResource(resourceName)) {
            return in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            getLogger().warning("ArgutusMarket: could not read the bundled alias table " + resourceName + " (" + e + ").");
            return "";
        }
    }

    /**
     * The sell rules (§M20, GAP-22), read fresh from config on
     * every call so a /reload config lands without a restart.
     * The defaults ARE Divinity's live values: damage scaling
     * ON, named items ignored (refused), enchanted items refused.
     */
    public SellInspector.Rules sellRules() {
        return new SellInspector.Rules(
                getConfig().getBoolean("sell-rules.damage-scaling", true),
                getConfig().getBoolean("sell-rules.ignore-named-items", true),
                getConfig().getBoolean("sell-rules.refuse-enchanted-items", true));
    }

    /**
     * The §M24 purchase-tax context where this player stands:
     * the claim-owning faction and the percent its government
     * collects (config read fresh, the sell-rules discipline, so
     * /reload config lands live). Null in wilderness, with no
     * Factions, or at a zero rate — the buy then runs exactly
     * as it did before 0.4.4.
     */
    private boolean legacyTaxKeysWarned;

    public MarketService.PurchaseTax purchaseTaxAt(Player p) {
        if (p == null || factionsHook == null) return null;
        FactionsHook.FactionInfo owner = factionsHook.claimOwnerAt(p.getLocation());
        if (owner == null) return null;
        if (!legacyTaxKeysWarned && (getConfig().isSet("market-tax.purchase-percent")
                || getConfig().isSet("market-tax.rates"))) {
            legacyTaxKeysWarned = true;
            getLogger().warning("ArgutusMarket: market-tax.purchase-percent / market-tax.rates are "
                    + "DEPRECATED and ignored (§M26) - the purchase tax reads the uniform rate from "
                    + "ArgutusCompanies climate.<government>.tax-rate.");
        }
        // §M26 single source: Companies climate.<gov>.tax-rate,
        // read live from that plugin's config; absent Companies
        // (or unset key) falls back to the mirrored table.
        Double climateRate = null;
        org.bukkit.plugin.Plugin companies = org.bukkit.Bukkit.getPluginManager().getPlugin("ArgutusCompanies");
        if (companies != null && owner.governmentId() != null) {
            String path = "climate." + owner.governmentId().trim().toLowerCase(java.util.Locale.ROOT) + ".tax-rate";
            if (companies.getConfig().isSet(path)) climateRate = companies.getConfig().getDouble(path);
        }
        double percent = MarketTaxMath.uniformPercent(owner.governmentId(), climateRate);
        if (percent <= 0) return null;
        return new MarketService.PurchaseTax(owner.id(), owner.name(), owner.governmentId(), percent);
    }

    /** The one-line tax notice for quote surfaces, or null where no fee applies here. */
    public String purchaseTaxNotice(Player p) {
        MarketService.PurchaseTax tax = purchaseTaxAt(p);
        if (tax == null) return null;
        String pct = tax.percent() == Math.rint(tax.percent())
                ? String.valueOf((long) tax.percent()) : String.valueOf(tax.percent());
        return "Market tax here: " + pct + "% to " + tax.factionName() + " on purchases.";
    }

    /** The config half of the admin /reload door (§M20, GAP-12): re-read config.yml and re-apply the live-read settings. */
    public void reloadMarketConfig() {
        reloadConfig();
        if (service != null) service.setTradingEnabled(getConfig().getBoolean("market.trading-enabled", true));
        refreshReferenceBasis();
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
        fileEventLog = new FileEventLog(new File(sharedDir, "events"), instanceId, getLogger());
        logs.add(fileEventLog);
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

    /** The currently registered Vault economy's name, or null — the provider decision's input (§M16). Guarded: a half-built provider must never take enable down. */
    private String existingEconomyName() {
        try {
            var reg = Bukkit.getServicesManager().getRegistration(Economy.class);
            if (reg == null || reg.getProvider() == null) return null;
            return reg.getProvider().getName();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The economy-mode line for /market status (§M16): the mode and the provider posture, always on display. */
    public String economyModeLine() {
        if (!standaloneMode) return "legacy-mirror (0.2.0 behaviour — DivinityEconomy is the live economy source)";
        if (!providerArmed) return "standalone — READ-ONLY (Vault provider conflict; market.take-over-economy is not set)";
        return "standalone (this market is the economy" + (takeoverPriority ? ", by take-over" : "")
                + (earlyRegistration != null && earlyRegistration.registered() ? "; provider registered during onLoad (§M18)" : "") + ")";
    }

    /** The sync line for /market status (§M16): transport, cursor height, and the peers this instance has heard announce themselves. */
    public String syncStatusLine() {
        if (syncEngine == null) return "shared-store (legacy transport)";
        StringBuilder sb = new StringBuilder("nostr relays — applied ")
                .append(syncEngine.cursor().appliedCount()).append(" events");
        var peers = syncEngine.peerStates();
        if (!peers.isEmpty()) {
            sb.append("; peers: ");
            boolean first = true;
            for (var e : peers.entrySet()) {
                if (!first) sb.append(", ");
                first = false;
                sb.append(e.getKey()).append(" (").append(e.getValue().state()).append(", book day ").append(e.getValue().bookDay()).append(")");
            }
        }
        return sb.toString();
    }

    /**
     * Whose signed events the sync engine may apply (§M16): the
     * market's own identity (the fleet shares it), federation
     * members in good standing, and the operator's configured
     * trusted pubkeys. Recomputed per tick so federation changes
     * land without a restart. Signature + chain validity are
     * checked separately, for every event, regardless.
     */
    private java.util.Set<String> trustedSyncAuthors() {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        if (signer != null) out.add(signer.pubkeyHex());
        if (federation != null) {
            for (FederationService.MemberView m : federation.membersView()) {
                if (!m.denied()) out.add(m.pubkeyHex());
            }
        }
        for (String t : getConfig().getStringList("nostr.trusted-pubkeys")) {
            try { out.add(MarketEvent.hex(com.argutus.market.event.nostr.Bech32.keyBytes(t, "npub"))); }
            catch (RuntimeException ignored) {}
        }
        return out;
    }

    /** This server's platform tag for mail escrow (§M17): an exact item form is claimable where the tag matches. */
    private String platformTag() {
        return "paper:" + Bukkit.getBukkitVersion();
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
        if (!providerArmed) {
            // §M16 BLOCKED: standalone without take-over and a foreign provider registered — never hijack it.
            getLogger().severe("ArgutusMarket: NOT registering as the Vault economy — the standalone provider decision blocked it (foreign provider, no take-over). The market stays read-only.");
            return;
        }
        if (earlyRegistration != null && earlyRegistration.registered()) {
            // §M18: standalone registered during onLoad, before
            // this hook's startup promotion — registering again
            // would double the registration. The provider is up.
            getLogger().info("ArgutusMarket: the Vault economy provider was already registered during onLoad (§M18) — the startup promotion hook does not register again.");
            return;
        }
        if (promotedEconomy == null) {
            promotedEconomy = new PromotedEconomy(store,
                    getConfig().getString("economy.currency-name-singular", "coin"),
                    getConfig().getString("economy.currency-name-plural", "coins"));
        }
        registerVaultEconomy(takeoverPriority ? ServicePriority.Highest : ServicePriority.High);
        getLogger().warning("ArgutusMarket: registered as the Vault economy provider"
                + (standaloneMode ? " (standalone mode" + (takeoverPriority ? ", take-over" : "") + ")." : " (forever mode)."));
    }

    private void unregisterPromotedEconomy() {
        if (promotedEconomy != null) {
            Bukkit.getServicesManager().unregister(Economy.class, promotedEconomy);
        }
        if (earlyRegistration != null) earlyRegistration.markUnregistered();
    }
}
