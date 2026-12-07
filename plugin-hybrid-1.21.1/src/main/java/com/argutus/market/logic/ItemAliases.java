package com.argutus.market.logic;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Divinity's shorthand name grammar (§M20, 0.4.0 — GAP-21):
 * Divinity ships alias tables (~26,000 material entries in
 * its LIVE materialAliases.yml, ~11,000 potion entries, 78
 * enchant entries) and resolves item arguments through them
 * in every command — {@code diamondsword}, {@code totem},
 * {@code debris}, {@code 13cd} are the names a Divinity-trained
 * player types first. The tables ship here as bundled
 * resources (extracted from Divinity's live data folder) and
 * the host prefers Divinity's own live files when they exist
 * beside the plugin, so an operator-edited table wins.
 *
 * Resolution ORDER is the caller's law: the canonical key
 * first (ItemKeys.keyOf + a known-key check), this table
 * second. An alias never shadows a canonical name.
 *
 * Bukkit-free: flat {@code alias: TARGET} text in, keys out.
 * The live files are plain two-column YAML scalars, parsed
 * line-wise — no YAML engine needed at this seam.
 */
public final class ItemAliases {

    private final Map<String, String> items;    // lower alias -> item key (material name or variant token)
    private final Map<String, String> enchants; // lower alias -> enchant name (upper-case registry form)

    public ItemAliases(Map<String, String> materialAliases, Map<String, String> potionAliases,
                       Map<String, String> enchantAliases) {
        this.items = new LinkedHashMap<>();
        if (materialAliases != null) materialAliases.forEach((a, t) -> {
            if (a != null && t != null) items.put(norm(a), ItemKeys.keyOf(t));
        });
        if (potionAliases != null) potionAliases.forEach((a, t) -> {
            // Potion aliases point at variant tokens (LONG_POISON_POTION…);
            // a material alias of the same spelling wins (materials were loaded first).
            if (a != null && t != null) items.putIfAbsent(norm(a), ItemKeys.keyOf(t));
        });
        this.enchants = new LinkedHashMap<>();
        if (enchantAliases != null) enchantAliases.forEach((a, t) -> {
            if (a != null && t != null) enchants.put(norm(a), t.trim().toUpperCase(Locale.ROOT));
        });
    }

    public static ItemAliases empty() { return new ItemAliases(Map.of(), Map.of(), Map.of()); }

    /** Parse one flat alias file ({@code alias: TARGET} per line; blanks and #-comments skipped; a torn line is skipped, never fatal). */
    public static Map<String, String> parseTable(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        if (text == null) return out;
        for (String line : text.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            int cut = t.indexOf(':');
            if (cut <= 0) continue;
            String alias = t.substring(0, cut).trim();
            String target = t.substring(cut + 1).trim();
            if (alias.isEmpty() || target.isEmpty()) continue;
            out.put(alias.toLowerCase(Locale.ROOT), target);
        }
        return out;
    }

    /** The item key a typed shorthand names, or null when the tables don't know it. */
    public String resolveItemKey(String typed) {
        if (typed == null) return null;
        return items.get(norm(typed));
    }

    /** The enchant registry name (upper-case form) a typed shorthand names, or null. */
    public String resolveEnchantName(String typed) {
        if (typed == null) return null;
        return enchants.get(norm(typed));
    }

    public int itemAliasCount() { return items.size(); }

    public int enchantAliasCount() { return enchants.size(); }

    /** The raw enchant alias table (lower alias -> upper-case registry name) for EnchantItems' static seam. */
    public Map<String, String> enchantAliasTable() { return Map.copyOf(enchants); }

    private static String norm(String s) { return s.trim().toLowerCase(Locale.ROOT); }
}
