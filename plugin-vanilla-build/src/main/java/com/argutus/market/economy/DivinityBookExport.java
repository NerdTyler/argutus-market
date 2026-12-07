package com.argutus.market.economy;

import com.argutus.market.logic.ItemKeys;
import com.argutus.market.store.SharedMarketStore;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * The NPCs continuity export (SPEC §M16, 0.3.0): in standalone
 * mode the market maintains a Divinity-format copy of its book
 * — materials.yml + enchants.yml in the exact field shape
 * DivinityEconomy writes (ALLOWED / QUANTITY / PRICE /
 * ELASTICITY) — at a configured path, refreshed on the
 * snapshot cadence.
 *
 * WHY: file-reading consumers of Divinity's data (ArgutusNPCs'
 * MarketPriceHook is the fleet's example: it prices NPC work
 * from materials.yml, read-only) keep working after
 * DivinityEconomy is removed, pointed at the export instead —
 * no consumer change required. Unlike the hybrid server's
 * priceless Divinity file, the export carries a real PRICE and
 * ELASTICITY for every entry: Argutus has real prices for
 * everything in its book, so the export FIXES that basis.
 *
 * Modded item keys are NOT exported: Divinity's format is a
 * vanilla-material table and the consumers of it price vanilla
 * work. Enchants export under their Divinity names (the path
 * upper-cased), the materials bridge in reverse.
 *
 * The pass runs ONLY in standalone mode (the host gates it):
 * in legacy-mirror mode Divinity owns its own files and the
 * export stays unwritten.
 */
public final class DivinityBookExport {

    /** One export's two tables: entry name → field map (ALLOWED/QUANTITY/PRICE/ELASTICITY). */
    public record ExportData(Map<String, Map<String, Object>> materials,
                             Map<String, Map<String, Object>> enchants) {}

    private final boolean enabled;
    private final File exportDir;
    private ExportData lastWritten;

    /** @param enabled standalone mode only — in legacy-mirror the pass is a no-op by construction. */
    public DivinityBookExport(boolean enabled, File exportDir) {
        this.enabled = enabled;
        this.exportDir = exportDir;
    }

    public boolean enabled() { return enabled; }

    /** Build the export tables from the book: PRICE = the current book quote, QUANTITY = the book's shadow stock. */
    public static ExportData build(SharedMarketStore store, Function<String, Double> quoteFn) {
        Map<String, Map<String, Object>> materials = new LinkedHashMap<>();
        Map<String, Map<String, Object>> enchants = new LinkedHashMap<>();
        var latest = store.latest();
        for (String key : store.tradeableKeys()) {
            if ("argutusmarket:xp".equals(key)) continue; // the XP commodity is not a Divinity material
            Double quote = quoteFn.apply(key);
            if (quote == null) continue;
            double elasticity = SharedMarketStore.REFERENCE_ELASTICITY;
            if (latest != null && latest.entries().containsKey(key)) {
                elasticity = latest.entries().get(key).elasticity();
            }
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("ALLOWED", true);
            fields.put("QUANTITY", store.shadowQty(key));
            fields.put("PRICE", quote);
            fields.put("ELASTICITY", elasticity);
            if (key.startsWith("enchant:")) {
                enchants.put(key.substring("enchant:".length()).toUpperCase(java.util.Locale.ROOT), fields);
            } else if (!ItemKeys.isModdedKey(key)) {
                materials.put(key, fields);
            }
        }
        return new ExportData(materials, enchants);
    }

    /**
     * The cadence pass: rebuild the tables and rewrite the two
     * files ONLY when the content moved. Returns true when files
     * were written. A disabled (legacy-mirror) pass writes
     * nothing, ever.
     */
    public boolean tick(SharedMarketStore store, Function<String, Double> quoteFn) {
        if (!enabled) return false;
        ExportData data = build(store, quoteFn);
        if (data.equals(lastWritten)) return false;
        try {
            write(new File(exportDir, "materials.yml"), data.materials());
            write(new File(exportDir, "enchants.yml"), data.enchants());
            lastWritten = data;
            return true;
        } catch (IOException | RuntimeException ex) {
            return false; // the next cadence retries; the market never fails over its export
        }
    }

    private static void write(File file, Map<String, Map<String, Object>> table) throws IOException {
        YamlConfiguration y = new YamlConfiguration();
        table.forEach((name, fields) -> fields.forEach((k, v) -> y.set(name + "." + k, v)));
        com.argutus.market.store.AtomicFiles.saveYaml(y, file);
    }
}
