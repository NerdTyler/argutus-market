package com.argutus.market.logic;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * Bare-path item resolution (§M22, 0.4.2) — Tyler's order
 * 2026-12-07: "Make it so you don't need to put the prefix
 * name, but you can if you want." Modded items live under
 * namespaced registry keys ({@code modid:item_path}); until
 * now every door matched only the FULL key, so trading a
 * modded item meant typing its namespace. This seam adds
 * the weakest, last-resort step: the bare path.
 *
 * THE PRECEDENCE (the doors' law, in order):
 *   1. the canonical full key (ItemKeys.keyOf, when it
 *      names something real — the caller judges "real");
 *   2. Divinity's alias table (ItemAliases) — a CURATED
 *      mapping, chosen by Divinity or the operator for
 *      that exact spelling;
 *   3. the bare path: the tradeable keys whose path
 *      segment (after the colon) equals the typed token.
 * The alias table outranks the bare path because a curated
 * mapping is an explicit statement about a spelling, while
 * a bare path is a guess from the registry: a mod that
 * registers {@code somemod:totem} must not hijack the
 * alias {@code totem} → TOTEM_OF_UNDYING that Divinity
 * trained players to type.
 *
 * THE BARE-PATH MATCH: case-insensitive, and spaces and
 * underscores are equivalent separators on both sides (the
 * Divinity alias grammar is spaceless — "diamondsword" —
 * while registry paths are underscored — "iron_sword"; a
 * player shouldn't need to know which the item uses).
 * Exactly one candidate resolves. More than one is
 * AMBIGUOUS — the doors refuse, naming the candidate full
 * keys; this seam never picks. None is UNKNOWN — the doors
 * fall back to today's refusal, unchanged. Vanilla keys
 * carry no colon: their path is the whole name, and step 1
 * has already claimed every real one, so vanilla behaviour
 * is identical.
 *
 * Bukkit-free: strings and key sets in, a Resolution out.
 */
public final class ItemResolve {
    private ItemResolve() {}

    /** The outcome of resolving one typed item token. */
    public record Resolution(String key, List<String> candidates) {
        public boolean resolved() { return key != null; }
        public boolean ambiguous() { return key == null && candidates != null && !candidates.isEmpty(); }
        public static Resolution resolved(String key) { return new Resolution(key, List.of()); }
        public static Resolution ambiguous(List<String> candidates) { return new Resolution(null, List.copyOf(candidates)); }
        public static Resolution unknown() { return new Resolution(null, List.of()); }
    }

    /** A key's path segment: after the first colon; the whole key when it carries no namespace. */
    public static String pathOf(String key) {
        if (key == null) return "";
        int cut = key.indexOf(':');
        return cut < 0 ? key : key.substring(cut + 1);
    }

    /** The comparison form: lower-cased, with spaces and underscores stripped (equivalent separators). */
    public static String matchForm(String s) {
        if (s == null) return "";
        return s.trim().toLowerCase(Locale.ROOT).replace(" ", "").replace("_", "");
    }

    /**
     * Resolve one typed token. {@code canonicalKey} /
     * {@code canonicalKnown} are the caller's step-1 result
     * (ItemKeys.keyOf + its known-key check); {@code aliasKey}
     * is step 2 (ItemAliases, null when the tables don't know
     * the spelling); {@code tradeableKeys} is the candidate
     * set for step 3 (the doors pass the book's keys, minus
     * the XP and enchant keys, which are other desks' items).
     */
    public static Resolution resolve(String typed, String canonicalKey, boolean canonicalKnown,
                                     String aliasKey, Collection<String> tradeableKeys) {
        if (canonicalKnown && canonicalKey != null && !canonicalKey.isEmpty()) return Resolution.resolved(canonicalKey);
        if (aliasKey != null) return Resolution.resolved(aliasKey);
        String want = matchForm(typed);
        if (want.isEmpty() || tradeableKeys == null) return Resolution.unknown();
        List<String> matches = new ArrayList<>();
        for (String key : tradeableKeys) {
            if (key == null || matches.contains(key)) continue;
            if (matchForm(pathOf(key)).equals(want)) matches.add(key);
        }
        matches.sort(String::compareTo);
        if (matches.size() == 1) return Resolution.resolved(matches.get(0));
        if (matches.size() > 1) return Resolution.ambiguous(matches);
        return Resolution.unknown();
    }

    /** The refusal sentence for an ambiguous token (the doors add their colour): names every candidate full key. */
    public static String ambiguityText(String typed, List<String> candidates) {
        StringBuilder sb = new StringBuilder();
        sb.append(typed).append(" is ambiguous — did you mean ");
        for (int i = 0; i < candidates.size(); i++) {
            if (i > 0) sb.append(i == candidates.size() - 1 ? " or " : ", ");
            sb.append(candidates.get(i));
        }
        sb.append("? Type the full name.");
        return sb.toString();
    }

    /**
     * Tab-completion matching (§M22): a key completes when
     * the typed prefix matches the full key OR its path
     * segment (compared in match form, so case and separators
     * don't matter). The caller inserts the FULL key, so the
     * executed command is unambiguous, and each key is
     * visited once — no duplicate suggestions.
     */
    public static boolean completes(String typedPrefix, String key) {
        if (key == null) return false;
        String pre = matchForm(typedPrefix);
        if (pre.isEmpty()) return true;
        return matchForm(key).startsWith(pre) || matchForm(pathOf(key)).startsWith(pre);
    }
}
