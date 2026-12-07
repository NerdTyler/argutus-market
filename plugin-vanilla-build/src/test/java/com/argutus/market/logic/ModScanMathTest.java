package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** §M21: the registry scan's pure seam — non-vanilla only, never already-priced, never banned, never a variant-token duplicate, sorted and idempotent-shaped. */
class ModScanMathTest {

    @Test
    void vanillaOnlyInputAddsNothing() {
        var add = ModScanMath.keysToAdd(
                List.of("minecraft:dirt", "minecraft:stone", "minecraft:diamond_sword", "dirt", "WOOL"),
                Set.of(), Set.of());
        assertTrue(add.isEmpty());
    }

    @Test
    void moddedKeysAreAdded() {
        var add = ModScanMath.keysToAdd(
                List.of("minecraft:dirt", "create:cogwheel", "mekanism:ingot_osmium"),
                Set.of(), Set.of());
        assertEquals(List.of("create:cogwheel", "mekanism:ingot_osmium"), add);
    }

    @Test
    void alreadyPricedKeysAreSkipped() {
        var add = ModScanMath.keysToAdd(
                List.of("create:cogwheel", "mekanism:ingot_osmium"),
                Set.of("create:cogwheel", "DIAMOND"), Set.of());
        assertEquals(List.of("mekanism:ingot_osmium"), add);
    }

    @Test
    void bannedKeysAreSkipped() {
        var add = ModScanMath.keysToAdd(
                List.of("create:cogwheel", "mekanism:ingot_osmium"),
                Set.of(), Set.of("mekanism:ingot_osmium"));
        assertEquals(List.of("create:cogwheel"), add);
    }

    @Test
    void variantTokenDuplicatesAreSkipped() {
        // The book already carries the BOGGED_SPAWNER token (§M20): a
        // mod-registered namesake would split that item family's market.
        var add = ModScanMath.keysToAdd(
                List.of("somemod:bogged_spawner", "somemod:zombie_spawner", "somemod:gear"),
                Set.of("BOGGED_SPAWNER"), Set.of());
        // ZOMBIE_SPAWNER is token-shaped but NOT in the book — a genuinely
        // new modded item, so it is added; only the duplicate is skipped.
        assertEquals(List.of("somemod:gear", "somemod:zombie_spawner"), add);
    }

    @Test
    void outputIsSortedAndDeduplicatedAcrossSpellings() {
        var add = ModScanMath.keysToAdd(
                List.of("BMod:Gear", "bmod:gear", "amod:widget", "bmod:gear", "zmod:anvil_mk2"),
                Set.of(), Set.of());
        assertEquals(List.of("amod:widget", "bmod:gear", "zmod:anvil_mk2"), add);
    }

    @Test
    void nullAndEmptyInputsAreSafe() {
        assertTrue(ModScanMath.keysToAdd(null, null, null).isEmpty());
        assertTrue(ModScanMath.keysToAdd(List.of(), Set.of("a:b"), Set.of()).isEmpty());
        assertEquals(List.of("a:b"), ModScanMath.keysToAdd(List.of("a:b"), null, null));
    }
}
