package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** §M20 (GAP-19/20): the variant token grammar — potion variants and entity spawners as distinct book keys. */
class VariantTokensTest {

    @Test
    void potionTokenRoundTrips() {
        assertEquals("POISON_POTION", VariantTokens.potionToken("POISON", "POTION"));
        var parsed = VariantTokens.parsePotionToken("POISON_POTION");
        assertEquals("POISON", parsed.potionType());
        assertEquals("POTION", parsed.material());
    }

    @Test
    void longestSuffixWins() {
        var splash = VariantTokens.parsePotionToken("POISON_SPLASH_POTION");
        assertEquals("POISON", splash.potionType());
        assertEquals("SPLASH_POTION", splash.material());
        var lingering = VariantTokens.parsePotionToken("LONG_POISON_LINGERING_POTION");
        assertEquals("LONG_POISON", lingering.potionType());
        assertEquals("LINGERING_POTION", lingering.material());
        var arrow = VariantTokens.parsePotionToken("POISON_TIPPED_ARROW");
        assertEquals("POISON", arrow.potionType());
        assertEquals("TIPPED_ARROW", arrow.material());
    }

    @Test
    void plainMaterialsAreNotPotionTokens() {
        assertNull(VariantTokens.parsePotionToken("DIAMOND_SWORD"));
        assertNull(VariantTokens.parsePotionToken("POTION")); // no type part
        assertNull(VariantTokens.parsePotionToken(null));
    }

    @Test
    void spawnerTokens() {
        assertEquals("BOGGED", VariantTokens.spawnerEntity("BOGGED_SPAWNER"));
        assertEquals("BREEZE", VariantTokens.spawnerEntity("BREEZE_SPAWNER"));
        assertEquals("BOGGED_SPAWNER", VariantTokens.spawnerToken("BOGGED"));
        assertNull(VariantTokens.spawnerEntity("SPAWNER")); // the plain material is not a token
        assertNull(VariantTokens.spawnerEntity("DIAMOND"));
    }

    @Test
    void variantDetection() {
        assertTrue(VariantTokens.isVariantToken("AWKWARD_POTION"));
        assertTrue(VariantTokens.isVariantToken("BREEZE_SPAWNER"));
        assertFalse(VariantTokens.isVariantToken("SPAWNER"));
        assertFalse(VariantTokens.isVariantToken("COBBLESTONE"));
    }
}
