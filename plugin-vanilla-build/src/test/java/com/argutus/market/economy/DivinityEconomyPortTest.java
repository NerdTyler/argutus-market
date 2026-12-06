package com.argutus.market.economy;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The enchant table parse (§M15): Divinity's enchants.yml read
 * the materials way — priced entries bridge onto enchant: keys,
 * the up-but-priceless variant parses to nothing (no basis from
 * Divinity — never an outage), ALLOWED=false is excluded.
 */
class DivinityEconomyPortTest {

    private static YamlConfiguration yaml(String text) {
        YamlConfiguration y = new YamlConfiguration();
        try {
            y.loadFromString(text);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        return y;
    }

    @Test
    void pricedEntriesBridgeOntoEnchantKeys() {
        Map<String, EconomyPort.LiveEntry> out = DivinityEconomyPort.parseEnchants(yaml("""
                SHARPNESS:
                  PRICE: 120.0
                  QUANTITY: 40
                  ELASTICITY: 0.8
                  ALLOWED: true
                fire_protection:
                  price: 55.0
                """));
        assertEquals(2, out.size());
        EconomyPort.LiveEntry sharp = out.get("enchant:sharpness");
        assertEquals(120.0, sharp.price());
        assertEquals(40.0, sharp.quantity());
        assertEquals(0.8, sharp.elasticity());
        EconomyPort.LiveEntry fire = out.get("enchant:fire_protection");
        assertEquals(55.0, fire.price());
        assertEquals(0.0, fire.quantity());
        assertEquals(0.0, fire.elasticity());
    }

    @Test
    void wrappedSectionParses() {
        Map<String, EconomyPort.LiveEntry> out = DivinityEconomyPort.parseEnchants(yaml("""
                enchants:
                  UNBREAKING:
                    PRICE: 30.0
                """));
        assertEquals(1, out.size());
        assertTrue(out.containsKey("enchant:unbreaking"));
    }

    @Test
    void pricelessEntriesParseToNothing() {
        // The hybrid condition: ALLOWED + QUANTITY and no PRICE fields at all.
        Map<String, EconomyPort.LiveEntry> out = DivinityEconomyPort.parseEnchants(yaml("""
                SHARPNESS:
                  ALLOWED: true
                  QUANTITY: 40
                UNBREAKING:
                  ALLOWED: true
                  QUANTITY: 12
                """));
        assertTrue(out.isEmpty());
    }

    @Test
    void disallowedEntriesAreExcluded() {
        Map<String, EconomyPort.LiveEntry> out = DivinityEconomyPort.parseEnchants(yaml("""
                SHARPNESS:
                  PRICE: 120.0
                  ALLOWED: false
                UNBREAKING:
                  PRICE: 30.0
                """));
        assertEquals(1, out.size());
        assertTrue(out.containsKey("enchant:unbreaking"));
    }
}
