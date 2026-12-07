package com.argutus.market.economy;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * The reference EconomyPort (SPEC §M6): DivinityEconomy.
 *
 * ArgutusMarket is BASED ON DivinityEconomy. This implementation
 * is a port of the two seams ArgutusNPCs reads Divinity through
 * today, combined behind EconomyPort:
 *
 *  PRICES (NPCs' MarketPriceHook, §50/§51): DivinityEconomy ships
 *  no manager API this layer can bind to, so prices are read from
 *  DivinityEconomy's OWN data files, read-only:
 *    <plugins>/DivinityEconomy/materials.yml — per-material
 *        PRICE / QUANTITY / ELASTICITY / ALLOWED, the live V2
 *        (Elasticity) market table Divinity itself trades from.
 *        Re-read whenever its mtime moves.
 *    <plugins>/DivinityEconomy/config.yml — the buy/sell price
 *        scales player trades apply, when present.
 *    <plugins>/DivinityEconomy/enchants.yml — the enchant
 *        market's table (§M15), same per-entry shape; read the
 *        same way, re-read on mtime. Its names bridge onto the
 *        market's enchant keys by lower-casing (SHARPNESS →
 *        enchant:sharpness) — the materials bridge, one level
 *        down. Divinity's own alias table (enchantAliases.yml)
 *        is NOT read: a name that lower-cases onto no registry
 *        enchant simply never resolves at the trade layer.
 *  LIVENESS is the PLUGIN's state, never the file's: a disabled
 *  DivinityEconomy leaves its data folder behind with frozen
 *  prices, and the outage mode must engage exactly then.
 *  marketLive() = the plugin is present AND enabled.
 *
 *  MONEY (NPCs' VaultEconomyHook): DivinityEconomy IS the Vault
 *  economy provider, so real balances move through Vault's
 *  Economy service, re-resolved on every call until a provider
 *  registers (a provider that registers seconds after boot must
 *  not leave the money paths dead for the session).
 */
public final class DivinityEconomyPort implements EconomyPort {

    private final Logger logger;
    private final File marketFile;
    private final File configFile;
    private final File enchantFile;
    private final File potionFile;
    private final File entityFile;
    private Map<String, LiveEntry> entries = Map.of();
    private Map<String, LiveEntry> enchantEntries = Map.of();
    private long marketMtime = -1;
    private long configMtime = -1;
    private long enchantMtime = -1;
    private long variantMtime = -1;
    private boolean parsedOnce;
    private boolean enchantParsedOnce;
    private boolean variantParsedOnce;
    private double buyScale = 1.0;
    private double sellScale = 1.0;

    public DivinityEconomyPort(JavaPlugin host) {
        this.logger = host.getLogger();
        File dir = new File(host.getDataFolder().getParentFile(), "DivinityEconomy");
        this.marketFile = new File(dir, "materials.yml");
        this.configFile = new File(dir, "config.yml");
        this.enchantFile = new File(dir, "enchants.yml");
        this.potionFile = new File(dir, "potions.yml");
        this.entityFile = new File(dir, "entities.yml");
    }

    // ------------------------------------------------------------ liveness

    /** The availability signal: DivinityEconomy present AND enabled. */
    @Override
    public boolean marketLive() {
        Plugin p = divinityPlugin();
        return p != null && p.isEnabled();
    }

    private Plugin divinityPlugin() {
        Plugin p = Bukkit.getPluginManager().getPlugin("DivinityEconomy");
        if (p != null) return p;
        for (Plugin q : Bukkit.getPluginManager().getPlugins()) {
            if (q.getName().equalsIgnoreCase("DivinityEconomy")) return q;
        }
        return null;
    }

    // ------------------------------------------------------------ prices

    /** The live price of one item, or null — Divinity down, or the item unpriced / not ALLOWED there. */
    @Override
    public Double livePrice(String itemKey) {
        if (!marketLive()) return null;
        refresh();
        LiveEntry e = entries.get(ItemKeysBridge.canonical(itemKey));
        return e == null ? null : e.price();
    }

    /** The live market table (canonical keys) — the price book's snapshot source; empty while Divinity is down. */
    @Override
    public Map<String, LiveEntry> liveEntries() {
        if (!marketLive()) return Map.of();
        refresh();
        return entries;
    }

    /** The live enchant table (enchant book keys) — the §M15 basis source; empty while Divinity is down, or while its enchants.yml carries no priced entries (the up-but-priceless condition, exactly as materials). */
    @Override
    public Map<String, LiveEntry> liveEnchantEntries() {
        if (!marketLive()) return Map.of();
        refreshEnchants();
        return enchantEntries;
    }

    /** Divinity's buy price scale for player trades (1.0 when its config doesn't carry one). */
    @Override
    public double buyScale() { refreshScales(); return buyScale; }

    /** Divinity's sell price scale for player trades (1.0 when its config doesn't carry one). */
    @Override
    public double sellScale() { refreshScales(); return sellScale; }

    // ------------------------------------------------------------ money (Vault; Divinity is the provider)

    /** The live Vault economy, re-resolving on use until a provider registers; null while none has. */
    private Economy economy() {
        if (Bukkit.getPluginManager().getPlugin("Vault") == null) return null;
        var rsp = Bukkit.getServicesManager().getRegistration(Economy.class);
        return rsp == null ? null : rsp.getProvider();
    }

    @Override
    public double balance(UUID player) {
        Economy eco = economy();
        return eco == null ? 0 : eco.getBalance(Bukkit.getOfflinePlayer(player));
    }

    @Override
    public boolean deposit(UUID player, double amount) {
        Economy eco = economy();
        if (eco == null || amount <= 0) return false;
        var res = eco.depositPlayer(Bukkit.getOfflinePlayer(player), amount);
        return res != null && res.transactionSuccess();
    }

    @Override
    public boolean withdraw(UUID player, double amount) {
        Economy eco = economy();
        if (eco == null || amount <= 0) return false;
        var res = eco.withdrawPlayer(Bukkit.getOfflinePlayer(player), amount);
        return res != null && res.transactionSuccess();
    }

    // ------------------------------------------------------------ Divinity file reading

    private void refresh() {
        if (!marketFile.isFile()) { entries = Map.of(); marketMtime = -1; return; }
        long mt = marketFile.lastModified();
        if (mt == marketMtime && parsedOnce) { refreshVariants(); return; }
        try {
            Map<String, LiveEntry> parsed = parse(YamlConfiguration.loadConfiguration(marketFile));
            if (!parsed.isEmpty()) {
                entries = parsed;
                marketMtime = mt;
                parsedOnce = true;
                variantMtime = -1; // the variant fold rides the materials table: a fresh base re-folds
            }
        } catch (RuntimeException tornRead) {
            // Divinity mid-save: keep the last good table; the next pass re-reads.
        }
        refreshVariants();
    }

    /**
     * The variant fold (§M20): Divinity's potions.yml and
     * entities.yml price variant TOKENS (AWKWARD_POTION,
     * BOGGED_SPAWNER…) that the materials table never carries.
     * They fold into the live table under their token keys —
     * the same tolerant parse, ALLOWED=false excluded — so
     * snapshots and live quotes see them exactly as Divinity
     * prices them. Re-read when either file's mtime moves.
     */
    private void refreshVariants() {
        long mt = Math.max(potionFile.isFile() ? potionFile.lastModified() : -1,
                entityFile.isFile() ? entityFile.lastModified() : -1);
        if (mt == variantMtime && variantParsedOnce) return;
        try {
            Map<String, LiveEntry> folded = new LinkedHashMap<>(entries);
            if (potionFile.isFile()) parse(YamlConfiguration.loadConfiguration(potionFile)).forEach(folded::putIfAbsent);
            if (entityFile.isFile()) parse(YamlConfiguration.loadConfiguration(entityFile)).forEach(folded::putIfAbsent);
            entries = folded;
            variantMtime = mt;
            variantParsedOnce = true;
        } catch (RuntimeException tornRead) {
            // Divinity mid-save: keep the last good table; the next pass re-reads.
        }
    }

    /**
     * Tolerant parse of the market table: materials may sit under
     * a `materials:` section (or `market:` / `items:` / `prices:`)
     * or at the root, and field names are matched case-insensitively
     * (PRICE / price / Price). An entry needs a PRICE; ALLOWED=false
     * excludes it; QUANTITY / ELASTICITY default to 0.
     */
    static Map<String, LiveEntry> parse(YamlConfiguration y) {
        ConfigurationSection root = y.getConfigurationSection("materials");
        if (root == null) root = y.getConfigurationSection("market");
        if (root == null) root = y.getConfigurationSection("items");
        if (root == null) root = y.getConfigurationSection("prices");
        if (root == null) root = y;
        Map<String, LiveEntry> out = new LinkedHashMap<>();
        for (String key : root.getKeys(false)) {
            ConfigurationSection s = root.getConfigurationSection(key);
            if (s == null) continue;
            Double price = num(s, "PRICE");
            if (price == null) continue;
            Boolean allowed = bool(s, "ALLOWED");
            if (Boolean.FALSE.equals(allowed)) continue;
            Double qty = num(s, "QUANTITY");
            Double elas = num(s, "ELASTICITY");
            out.put(key.toUpperCase(Locale.ROOT),
                    new LiveEntry(price, qty == null ? 0 : qty, elas == null ? 0 : elas));
        }
        return out;
    }

    private void refreshEnchants() {
        if (!enchantFile.isFile()) { enchantEntries = Map.of(); enchantMtime = -1; return; }
        long mt = enchantFile.lastModified();
        if (mt == enchantMtime && enchantParsedOnce) return;
        try {
            Map<String, LiveEntry> parsed = parseEnchants(YamlConfiguration.loadConfiguration(enchantFile));
            if (!parsed.isEmpty()) {
                enchantEntries = parsed;
                enchantMtime = mt;
                enchantParsedOnce = true;
            }
        } catch (RuntimeException tornRead) {
            // Divinity mid-save: keep the last good table; the next pass re-reads.
        }
    }

    /**
     * Tolerant parse of the enchant table (§M15): the same
     * per-entry shape as materials (PRICE / QUANTITY / ELASTICITY
     * / ALLOWED, case-insensitive fields, an optional wrapping
     * section), bridged onto the market's enchant keys by
     * lower-casing the entry name under the {@code enchant:}
     * prefix. An entry needs a PRICE — a file carrying
     * ALLOWED+QUANTITY and no PRICE (Divinity-on-Mohist) parses
     * to an empty table, which the caller reads as "no basis
     * from Divinity", never as an outage.
     */
    static Map<String, LiveEntry> parseEnchants(YamlConfiguration y) {
        ConfigurationSection root = y.getConfigurationSection("enchants");
        if (root == null) root = y.getConfigurationSection("market");
        if (root == null) root = y.getConfigurationSection("items");
        if (root == null) root = y.getConfigurationSection("prices");
        if (root == null) root = y;
        Map<String, LiveEntry> out = new LinkedHashMap<>();
        for (String key : root.getKeys(false)) {
            ConfigurationSection s = root.getConfigurationSection(key);
            if (s == null) continue;
            Double price = num(s, "PRICE");
            if (price == null) continue;
            Boolean allowed = bool(s, "ALLOWED");
            if (Boolean.FALSE.equals(allowed)) continue;
            Double qty = num(s, "QUANTITY");
            Double elas = num(s, "ELASTICITY");
            out.put("enchant:" + key.toLowerCase(Locale.ROOT),
                    new LiveEntry(price, qty == null ? 0 : qty, elas == null ? 0 : elas));
        }
        return out;
    }

    private void refreshScales() {
        if (!configFile.isFile()) return;
        long mt = configFile.lastModified();
        if (mt == configMtime) return;
        try {
            YamlConfiguration y = YamlConfiguration.loadConfiguration(configFile);
            Double buy = findScale(y, "buy-scale", "buyscale", "buy_scale", "buy-multiplier", "buy-price-scale");
            Double sell = findScale(y, "sell-scale", "sellscale", "sell_scale", "sell-multiplier", "sell-price-scale");
            if (buy != null) buyScale = buy;
            if (sell != null) sellScale = sell;
            configMtime = mt;
        } catch (RuntimeException tornRead) {
            // Keep the last scales; retried on the next mtime move.
        }
    }

    /** Depth-first search for a scale key anywhere in Divinity's config (its layout is its own). */
    private static Double findScale(ConfigurationSection root, String... names) {
        for (String path : root.getKeys(true)) {
            String leaf = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
            for (String n : names) {
                if (leaf.equals(n)) {
                    Object v = root.get(path);
                    if (v instanceof Number num) return num.doubleValue();
                }
            }
        }
        return null;
    }

    private static Double num(ConfigurationSection s, String field) {
        for (String k : s.getKeys(false)) {
            if (k.equalsIgnoreCase(field)) {
                Object v = s.get(k);
                return v instanceof Number n ? n.doubleValue() : null;
            }
        }
        return null;
    }

    private static Boolean bool(ConfigurationSection s, String field) {
        for (String k : s.getKeys(false)) {
            if (k.equalsIgnoreCase(field)) {
                Object v = s.get(k);
                return v instanceof Boolean b ? b : null;
            }
        }
        return null;
    }

    /**
     * Item names onto Divinity's table: Bukkit's generic WOOL has
     * no entry there while WHITE_WOOL does (verified in the NPCs
     * build, 2026-11-29) — the one mapping the verified sample
     * forces; everything else is the upper-cased name. Identical
     * to ItemKeys.canonicalName; kept as a tiny local bridge so
     * this class reads exactly like the hook it ports.
     */
    private static final class ItemKeysBridge {
        static String canonical(String item) {
            return com.argutus.market.logic.ItemKeys.canonicalName(item == null ? "" : item);
        }
    }
}
