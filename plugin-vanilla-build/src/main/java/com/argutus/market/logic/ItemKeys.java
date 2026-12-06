package com.argutus.market.logic;

import java.util.Locale;

/**
 * PORT (ArgutusMarket 0.1.0): faithful port of ArgutusNPCs'
 * com.argutus.npcs.logic.ItemKeys (SPEC §51.7). This repo's
 * SPEC §M2/§M5 are the local text.
 *
 * Backup-market item identity (SPEC §51.7 amendment, NPCs 1.5.38 —
 * Tyler's order 2026-12-06: "allow the market to work with modded
 * items, just make it roll it into argutus market backup").
 *
 * THE IDENTITY RULE: the backup market keys an item by its
 * REGISTRY KEY, not by a vanilla Material enum name. A reference
 * with a namespace ("modid:item_name") IS a registry key and is
 * kept, lower-cased. A reference in the minecraft namespace — or
 * with no namespace at all — is a vanilla item and bridges to the
 * market's existing canonical name form (upper-cased, with the one
 * WOOL → WHITE_WOOL mapping MarketPriceHook.canonical carries), so
 * on a vanilla server every key, snapshot entry, shadow line and
 * trade-log line is byte-identical to what it was before this
 * amendment. Everything else — ANY other namespace — is a modded
 * item, and its key is its registry key.
 *
 * NAMESPACE-AGNOSTIC BY CONSTRUCTION (Tyler's future-proofing
 * requirement, same order): nothing here — or anywhere in the
 * §51.7 implementation — names a mod, a namespace, or an item id.
 * The only namespace this class knows is "minecraft", and only to
 * bridge it onto the vanilla form. An item from a mod installed
 * next month resolves, prices and trades the day it appears, with
 * no code or config change: unlisted, it starts at the reference
 * book's scrap default; listed in price-backup.reference-prices,
 * it starts at its table price.
 *
 * Bukkit-free: names in, keys out. (Material → key resolution
 * lives with the Bukkit callers, who hand this class the
 * material's registry-key string.)
 */
public final class ItemKeys {
    private ItemKeys() {}

    /**
     * Normalize any item reference — a player-typed name, a
     * canonical snapshot name, a material name, a full registry
     * key — to the backup market's item key.
     */
    public static String keyOf(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.isEmpty()) return "";
        int cut = t.indexOf(':');
        if (cut < 0) return canonicalName(t);
        String namespace = t.substring(0, cut).toLowerCase(Locale.ROOT);
        String path = t.substring(cut + 1);
        if (namespace.equals("minecraft")) return canonicalName(path);
        return namespace + ":" + path.toLowerCase(Locale.ROOT);
    }

    /** A key is a modded item's key exactly when it still carries its (non-minecraft) namespace. */
    public static boolean isModdedKey(String key) {
        return key != null && key.indexOf(':') >= 0;
    }

    /** The vanilla canonical form — the same two rules MarketPriceHook.canonical applies (upper-case; WOOL trades as WHITE_WOOL). */
    public static String canonicalName(String name) {
        String u = name.trim().toUpperCase(Locale.ROOT);
        return "WOOL".equals(u) ? "WHITE_WOOL" : u;
    }
}
