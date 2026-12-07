package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** §M20 (GAP-21): Divinity's shorthand tables — parsing, resolution, and the material-over-potion precedence. */
class ItemAliasesTest {

    @Test
    void parseTableReadsFlatPairsAndSkipsNoise() {
        Map<String, String> table = ItemAliases.parseTable("""
                # a comment
                diamondsword: DIAMOND_SWORD

                totem: TOTEM_OF_UNDYING
                torn line without colon
                : no alias
                empty:
                debris: ANCIENT_DEBRIS
                """);
        assertEquals(3, table.size());
        assertEquals("DIAMOND_SWORD", table.get("diamondsword"));
        assertEquals("TOTEM_OF_UNDYING", table.get("totem"));
        assertEquals("ANCIENT_DEBRIS", table.get("debris"));
    }

    @Test
    void resolvesShorthandNames() {
        ItemAliases aliases = new ItemAliases(
                Map.of("diamondsword", "DIAMOND_SWORD", "totem", "TOTEM_OF_UNDYING", "13cd", "MUSIC_DISC_13"),
                Map.of("poisonpotion", "POISON_POTION"),
                Map.of("sharp", "SHARPNESS"));
        assertEquals("DIAMOND_SWORD", aliases.resolveItemKey("diamondsword"));
        assertEquals("DIAMOND_SWORD", aliases.resolveItemKey("DiamondSword"));
        assertEquals("TOTEM_OF_UNDYING", aliases.resolveItemKey("totem"));
        assertEquals("MUSIC_DISC_13", aliases.resolveItemKey("13cd"));
        assertEquals("POISON_POTION", aliases.resolveItemKey("poisonpotion"));
        assertEquals("SHARPNESS", aliases.resolveEnchantName("sharp"));
        assertNull(aliases.resolveItemKey("nosuchname"));
        assertNull(aliases.resolveEnchantName("nosuchname"));
    }

    @Test
    void materialAliasWinsOverPotionAliasOfSameSpelling() {
        ItemAliases aliases = new ItemAliases(
                Map.of("healing", "GOLDEN_APPLE"),
                Map.of("healing", "HEALING_POTION"),
                Map.of());
        assertEquals("GOLDEN_APPLE", aliases.resolveItemKey("healing"));
    }

    @Test
    void emptyTablesResolveNothing() {
        ItemAliases aliases = ItemAliases.empty();
        assertNull(aliases.resolveItemKey("totem"));
        assertEquals(0, aliases.itemAliasCount());
        assertEquals(0, aliases.enchantAliasCount());
    }
}
