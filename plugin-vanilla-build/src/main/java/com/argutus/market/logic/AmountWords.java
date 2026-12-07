package com.argutus.market.logic;

import java.util.Locale;

/**
 * Amount words for the sell-side parity doors (§M19):
 * DivinityEconomy accepted the keywords {@code max} and
 * {@code all} as a sell amount — "everything I hold" — and
 * the parity port (§M5) originally parsed amounts as bare
 * integers only, so {@code /sell COBBLESTONE max} was
 * refused as not-a-number. This is the one shared resolver
 * every sell-side amount now goes through.
 *
 * The resolution is against what the seller holds AT JUDGE
 * TIME, and the two-step confirm keys on the judged
 * quantity: re-running the keyword command after the held
 * count changed re-judges against the new count and re-arms
 * instead of confirming a stale quantity.
 */
public final class AmountWords {
    private AmountWords() {}

    /** True when the typed amount is one of the keywords (any case, surrounding space ignored). */
    public static boolean isKeyword(String s) {
        if (s == null) return false;
        String t = s.trim().toLowerCase(Locale.ROOT);
        return t.equals("max") || t.equals("all");
    }

    /**
     * Resolve a typed sell amount against the held count.
     * A keyword resolves to {@code held} — 0 when nothing is
     * held, which the callers' existing qty &lt;= 0 refusal
     * then rejects (never a sale of nothing). A number passes
     * through untouched, negatives included (the callers
     * refuse them, as before). Anything else is -1, the
     * invalid marker the parity doors already refuse on.
     */
    public static int parse(String s, int held) {
        if (s == null) return -1;
        if (isKeyword(s)) return Math.max(0, held);
        try { return Integer.parseInt(s.trim()); } catch (RuntimeException e) { return -1; }
    }
}
