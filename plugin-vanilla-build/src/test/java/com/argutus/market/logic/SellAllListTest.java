package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §M20 (GAP-7) — the sellall list grammar. THE correctness-critical
 * case is the comma exclusion: Divinity reads {@code !dirt,stone}
 * as ONE argument excluding BOTH names; Argutus 0.3.2 read it as
 * one key "dirt,stone" that matched nothing, so the protected
 * items sold with everything else.
 */
class SellAllListTest {

    private static String resolve(String typed) { return ItemKeys.keyOf(typed); }

    @Test
    void commaExclusionExcludesEveryNameInTheList() {
        var parsed = SellAllList.parse(new String[]{"!dirt,stone"}, SellAllListTest::resolve);
        assertEquals(List.of("DIRT", "STONE"), parsed.exclude());
        assertTrue(parsed.include().isEmpty());
    }

    @Test
    void protectedItemsSurviveASellEverythingElseSimulation() {
        // The incident shape, replayed at the parse seam: inventory
        // holds DIRT, STONE and COBBLESTONE; the player typed the
        // comma exclusion. What sells = held minus excluded.
        var parsed = SellAllList.parse(new String[]{"!dirt,stone"}, SellAllListTest::resolve);
        List<String> held = List.of("DIRT", "STONE", "COBBLESTONE");
        List<String> sells = held.stream()
                .filter(k -> parsed.include().isEmpty() || parsed.include().contains(k))
                .filter(k -> !parsed.exclude().contains(k))
                .toList();
        assertEquals(List.of("COBBLESTONE"), sells);
    }

    @Test
    void commaInclusionListsEveryName() {
        var parsed = SellAllList.parse(new String[]{"dirt,stone"}, SellAllListTest::resolve);
        assertEquals(List.of("DIRT", "STONE"), parsed.include());
        assertTrue(parsed.exclude().isEmpty());
    }

    @Test
    void spaceFormKeepsWorking() {
        var parsed = SellAllList.parse(new String[]{"dirt", "!stone"}, SellAllListTest::resolve);
        assertEquals(List.of("DIRT"), parsed.include());
        assertEquals(List.of("STONE"), parsed.exclude());
    }

    @Test
    void mixedFormsCombine() {
        var parsed = SellAllList.parse(new String[]{"dirt,gravel", "!stone", "!sand,clay"}, SellAllListTest::resolve);
        assertEquals(List.of("DIRT", "GRAVEL"), parsed.include());
        assertEquals(List.of("STONE", "SAND", "CLAY"), parsed.exclude());
    }

    @Test
    void resolverIsAppliedToEveryPart() {
        // Shorthand names resolve through the caller's resolver (the alias seam) per comma part.
        var parsed = SellAllList.parse(new String[]{"!totem"}, typed ->
                typed.equals("totem") ? "TOTEM_OF_UNDYING" : ItemKeys.keyOf(typed));
        assertEquals(List.of("TOTEM_OF_UNDYING"), parsed.exclude());
    }

    @Test
    void blanksAndEmptiesAreSkipped() {
        var parsed = SellAllList.parse(new String[]{"", " ", "!", "dirt,,stone"}, SellAllListTest::resolve);
        assertEquals(List.of("DIRT", "STONE"), parsed.include());
        assertTrue(parsed.exclude().isEmpty());
        var none = SellAllList.parse(null, SellAllListTest::resolve);
        assertTrue(none.include().isEmpty() && none.exclude().isEmpty());
    }
}
