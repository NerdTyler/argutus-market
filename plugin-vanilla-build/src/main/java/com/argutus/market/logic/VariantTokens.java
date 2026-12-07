package com.argutus.market.logic;

import java.util.Locale;

/**
 * Variant token grammar (§M20, 0.4.0 — GAP-19 / GAP-20).
 *
 * Divinity prices two variant families as DISTINCT book
 * tokens, not as their base materials:
 *   potions  — {@code <POTION_TYPE>_<MATERIAL_ID>}:
 *              AWKWARD_POTION, LONG_POISON_POTION,
 *              STRONG_HEALING_SPLASH_POTION,
 *              FIRE_RESISTANCE_TIPPED_ARROW … (the live
 *              potions.yml carries 181 ALLOWED variants;
 *              LONG_/STRONG_ are part of the type name, as
 *              Bukkit's PotionType carries them)
 *   spawners — {@code <ENTITY>_SPAWNER}: BOGGED_SPAWNER and
 *              BREEZE_SPAWNER are the two ALLOWED tokens in
 *              the live entities.yml.
 *
 * This class is the pure string grammar. Whether a parsed
 * type/entity actually exists on the platform — and whether
 * a token is in the book at all — is the Bukkit caller's
 * check (a token-shaped string like TRIAL_SPAWNER parses
 * here but names no entity, and never materializes).
 */
public final class VariantTokens {
    private VariantTokens() {}

    /** Longest suffixes first: a lingering potion must not parse as a plain potion with a longer type name. */
    private static final String[] POTION_SUFFIXES = {"_LINGERING_POTION", "_SPLASH_POTION", "_TIPPED_ARROW", "_POTION"};

    public record PotionToken(String potionType, String material) {}

    /** The token for one potion variant: type POISON + material SPLASH_POTION → POISON_SPLASH_POTION. */
    public static String potionToken(String potionType, String material) {
        return potionType.trim().toUpperCase(Locale.ROOT) + "_" + material.trim().toUpperCase(Locale.ROOT);
    }

    /** Parse a potion token back into (type, material); null when the key is not token-shaped (or the type part is empty). */
    public static PotionToken parsePotionToken(String key) {
        if (key == null) return null;
        String k = key.trim().toUpperCase(Locale.ROOT);
        for (String suffix : POTION_SUFFIXES) {
            if (k.endsWith(suffix) && k.length() > suffix.length()) {
                return new PotionToken(k.substring(0, k.length() - suffix.length()), suffix.substring(1));
            }
        }
        return null;
    }

    /** The entity name a spawner token names (BOGGED_SPAWNER → BOGGED); null when not token-shaped. Plain SPAWNER is the base material, not a token. */
    public static String spawnerEntity(String key) {
        if (key == null) return null;
        String k = key.trim().toUpperCase(Locale.ROOT);
        String suffix = "_SPAWNER";
        if (k.endsWith(suffix) && k.length() > suffix.length()) return k.substring(0, k.length() - suffix.length());
        return null;
    }

    /** The spawner token for one entity type: BREEZE → BREEZE_SPAWNER. */
    public static String spawnerToken(String entityType) {
        return entityType.trim().toUpperCase(Locale.ROOT) + "_SPAWNER";
    }

    /** True when the key is shaped like either variant family (existence in the book/registry is the caller's check). */
    public static boolean isVariantToken(String key) {
        return parsePotionToken(key) != null || spawnerEntity(key) != null;
    }
}
