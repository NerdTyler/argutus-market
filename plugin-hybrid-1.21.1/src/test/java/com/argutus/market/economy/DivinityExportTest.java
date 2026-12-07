package com.argutus.market.economy;

import com.argutus.market.store.SharedMarketStore;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The NPCs continuity export (§M16): in standalone mode the
 * market maintains a Divinity-format copy of its book so
 * file-reading consumers (ArgutusNPCs' MarketPriceHook) keep
 * pricing from Argutus data after DivinityEconomy is removed.
 * The export must parse with the port's own tolerant parser,
 * carry a PRICE for every entry (it FIXES hybrid's priceless
 * file), and its prices must equal the book's quotes. In
 * legacy-mirror nothing is written — Divinity owns its files.
 */
class DivinityExportTest {

    @TempDir File root;

    private SharedMarketStore seededStore() {
        SharedMarketStore store = new SharedMarketStore(new File(root, "store"));
        store.recordSnapshot(100, Map.of(
                "DIAMOND", new SharedMarketStore.PricePoint(42.5, 100, 0.5),
                "OAK_LOG", new SharedMarketStore.PricePoint(1.25, 1000, 0.5)), 7);
        store.setImportedBasis(Map.of("enchant:sharpness", 120.0));
        store.save();
        return store;
    }

    @Test
    void exportParsesWithThePortsParserAndMatchesQuotes() {
        SharedMarketStore store = seededStore();
        File dir = new File(root, "export");
        DivinityBookExport export = new DivinityBookExport(true, dir);
        assertTrue(export.tick(store, store::mimicPrice));
        File materials = new File(dir, "materials.yml");
        File enchants = new File(dir, "enchants.yml");
        assertTrue(materials.isFile());
        assertTrue(enchants.isFile());
        // The same tolerant parser the port reads Divinity with reads the export back.
        var parsedMaterials = DivinityEconomyPort.parse(YamlConfiguration.loadConfiguration(materials));
        var parsedEnchants = DivinityEconomyPort.parseEnchants(YamlConfiguration.loadConfiguration(enchants));
        assertEquals(42.5, parsedMaterials.get("DIAMOND").price());
        assertEquals(1.25, parsedMaterials.get("OAK_LOG").price());
        assertTrue(parsedEnchants.containsKey("enchant:sharpness"));
        assertTrue(parsedEnchants.get("enchant:sharpness").price() > 0,
                "the export carries a real PRICE for enchants — it fixes the priceless-file problem");
        // Every exported entry carries the full field shape (ALLOWED/QUANTITY/PRICE/ELASTICITY).
        YamlConfiguration y = YamlConfiguration.loadConfiguration(materials);
        assertTrue(y.getBoolean("DIAMOND.ALLOWED"));
        assertEquals(42.5, y.getDouble("DIAMOND.PRICE"));
        assertEquals(0.5, y.getDouble("DIAMOND.ELASTICITY"));
        assertTrue(y.getDouble("DIAMOND.QUANTITY") > 0);
        // Export prices equal book quotes at export time.
        assertEquals(store.mimicPrice("DIAMOND"), parsedMaterials.get("DIAMOND").price());
        assertEquals(store.mimicPrice("enchant:sharpness"), parsedEnchants.get("enchant:sharpness").price());
    }

    @Test
    void unchangedBookDoesNotRewrite() {
        SharedMarketStore store = seededStore();
        File dir = new File(root, "export2");
        DivinityBookExport export = new DivinityBookExport(true, dir);
        assertTrue(export.tick(store, store::mimicPrice));
        assertFalse(export.tick(store, store::mimicPrice), "an unchanged book must not rewrite the export");
    }

    @Test
    void legacyMirrorWritesNothing() {
        SharedMarketStore store = seededStore();
        File dir = new File(root, "export3");
        DivinityBookExport export = new DivinityBookExport(false, dir);
        assertFalse(export.tick(store, store::mimicPrice));
        assertFalse(new File(dir, "materials.yml").exists());
        assertFalse(dir.exists(), "a legacy-mirror export must not even create the directory");
    }
}
