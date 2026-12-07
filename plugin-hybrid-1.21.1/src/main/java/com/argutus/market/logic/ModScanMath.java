package com.argutus.market.logic;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * The modded-item registry scan's arithmetic (§M21, 0.4.1 —
 * Tyler's order 2026-12-07: "looks like market didnt account
 * for the mods on the one server and the items… have it run a
 * script of the mod items… that basically checks for all items
 * that are not vanilla, and then adds them to the market for
 * that server").
 *
 * THE PROBLEM IT ANSWERS: the book is seeded from
 * DivinityEconomy's tables, and Divinity is a vanilla plugin —
 * its materials table names no modded item. On the hybrid
 * (Mohist/Youer) server every modded item therefore starts
 * with no book entry of its own: the §51.7 reference book can
 * quote it at the flat scrap default, but it stands in no
 * snapshot, no tradeable-key list, no price feed — the market
 * never accounted for it. The scan gives every such item a
 * real book entry (the scanned basis, seeded at the
 * operator's seed price), after which it is a book item like
 * any other and every door reaches it unchanged.
 *
 * THIS CLASS IS THE PURE SEAM: registry keys in (any form —
 * they are canonicalised through ItemKeys, the one identity
 * rule), the book's keys and the banned set in, the keys to
 * add out. A key is added exactly when ALL of these hold:
 *
 *   - it is NOT vanilla: after canonicalisation it still
 *     carries a non-minecraft namespace (ItemKeys.isModdedKey);
 *   - it is NOT already priced: the book holds no entry for
 *     it (snapshot, reference table, imported basis, or an
 *     earlier scan) — the scan NEVER overwrites a price;
 *   - it is NOT banned: an admin's ALLOWED toggle (§M20)
 *     outranks the scan — a banned item stays out of the book;
 *   - it is NOT a variant-token duplicate: a candidate whose
 *     path is a §M20 variant token the book already carries
 *     (a mod-registered BOGGED_SPAWNER against the book's
 *     BOGGED_SPAWNER token) would split one item family's
 *     market across two keys — the token entry already prices
 *     that family, so the namespaced twin is skipped.
 *
 * The output is sorted (TreeSet order) and duplicate-free:
 * two registry spellings of one item (case variants the
 * canonicalisation folds together) add exactly once. The
 * same inputs always produce the same list, so a scan is
 * idempotent by construction — run it twice and the second
 * run's book set already contains everything the first added.
 *
 * Bukkit-free: strings in, strings out. The host gathers the
 * registry keys (the platform's item registry) and the book
 * sets (the store); this class only decides.
 */
public final class ModScanMath {
    private ModScanMath() {}

    /**
     * The keys a scan adds: every non-vanilla registry key the
     * book does not already carry, minus the banned, minus
     * variant-token duplicates of book keys. Sorted, unique.
     * Null inputs read as empty.
     */
    public static List<String> keysToAdd(Collection<String> registryKeys, Set<String> bookKeys, Set<String> bannedKeys) {
        Set<String> book = bookKeys == null ? Set.of() : bookKeys;
        Set<String> banned = bannedKeys == null ? Set.of() : bannedKeys;
        TreeSet<String> out = new TreeSet<>();
        if (registryKeys == null) return List.of();
        for (String raw : registryKeys) {
            String key = ItemKeys.keyOf(raw);
            if (!ItemKeys.isModdedKey(key)) continue; // vanilla (or an unresolvable name): not the scan's business
            if (book.contains(key) || banned.contains(key)) continue;
            if (out.contains(key)) continue;
            String path = key.substring(key.indexOf(':') + 1).toUpperCase(Locale.ROOT);
            if (VariantTokens.isVariantToken(path) && book.contains(path)) continue; // the token's entry already prices this family
            out.add(key);
        }
        return new ArrayList<>(out);
    }
}
