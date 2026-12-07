package com.argutus.market.economy;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * DivinityDataSource over a real DivinityEconomy data folder
 * (SPEC §M16): the import's one deliberate read. The table
 * parses are the port's own tolerant parses
 * (DivinityEconomyPort.parse / parseEnchants — the same shapes
 * the market mirrored from for years). Balances come from
 * userdata/<uuid>.yml when those files are YAML with a
 * balance-shaped field; any other storage shape reads as
 * "not readable" and the import says so, rather than guessing.
 *
 * This class performs NO reads at construction and is only
 * invoked by the import command.
 */
public final class DivinityFiles implements DivinityDataSource {

    private final File dataDir;

    public DivinityFiles(File divinityDataDir) {
        this.dataDir = divinityDataDir;
    }

    public File dataDir() { return dataDir; }

    @Override
    public Map<String, EconomyPort.LiveEntry> materials() {
        File f = new File(dataDir, "materials.yml");
        if (!f.isFile()) return Map.of();
        try {
            return DivinityEconomyPort.parse(YamlConfiguration.loadConfiguration(f));
        } catch (RuntimeException torn) {
            return Map.of();
        }
    }

    /** Divinity's potion-variant table (§M20): the same tolerant parse — token keys at the root, PRICE required, ALLOWED=false excluded. */
    @Override
    public Map<String, EconomyPort.LiveEntry> potions() {
        File f = new File(dataDir, "potions.yml");
        if (!f.isFile()) return Map.of();
        try {
            return DivinityEconomyPort.parse(YamlConfiguration.loadConfiguration(f));
        } catch (RuntimeException torn) {
            return Map.of();
        }
    }

    /** Divinity's entity-spawner table (§M20): the same tolerant parse over entities.yml. */
    @Override
    public Map<String, EconomyPort.LiveEntry> entities() {
        File f = new File(dataDir, "entities.yml");
        if (!f.isFile()) return Map.of();
        try {
            return DivinityEconomyPort.parse(YamlConfiguration.loadConfiguration(f));
        } catch (RuntimeException torn) {
            return Map.of();
        }
    }

    @Override
    public Map<String, EconomyPort.LiveEntry> enchants() {
        File f = new File(dataDir, "enchants.yml");
        if (!f.isFile()) return Map.of();
        try {
            return DivinityEconomyPort.parseEnchants(YamlConfiguration.loadConfiguration(f));
        } catch (RuntimeException torn) {
            return Map.of();
        }
    }

    @Override
    public Map<UUID, Double> balances() {
        Map<UUID, Double> out = new LinkedHashMap<>();
        File dir = new File(dataDir, "userdata");
        File[] files = dir.listFiles((d, n) -> n.endsWith(".yml"));
        if (files == null) return out;
        for (File f : files) {
            String name = f.getName().substring(0, f.getName().length() - 4);
            UUID id;
            try { id = UUID.fromString(name); } catch (IllegalArgumentException notAPlayer) { continue; }
            try {
                Double balance = findBalance(YamlConfiguration.loadConfiguration(f));
                if (balance != null) out.put(id, balance);
            } catch (RuntimeException torn) { /* one torn file skips one player, never the import */ }
        }
        return out;
    }

    @Override
    public boolean balancesReadable() {
        File dir = new File(dataDir, "userdata");
        if (!dir.isDirectory()) return false;
        File[] files = dir.listFiles((d, n) -> n.endsWith(".yml"));
        if (files == null || files.length == 0) return false;
        for (File f : files) {
            try {
                if (findBalance(YamlConfiguration.loadConfiguration(f)) != null) return true;
            } catch (RuntimeException ignored) {}
        }
        return false;
    }

    /** Depth-first search for a balance-shaped field (balance / money / cash), at any nesting Divinity chooses. */
    private static Double findBalance(ConfigurationSection root) {
        for (String path : root.getKeys(true)) {
            String leaf = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
            if (leaf.equals("balance") || leaf.equals("money") || leaf.equals("cash")) {
                Object v = root.get(path);
                if (v instanceof Number n) return n.doubleValue();
            }
        }
        return null;
    }
}
