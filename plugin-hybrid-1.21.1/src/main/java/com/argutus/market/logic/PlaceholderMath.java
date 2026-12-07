package com.argutus.market.logic;

import java.util.Locale;

/**
 * The pure arithmetic of the %de_*% placeholders (§M20,
 * 0.4.0 — GAP-18): Divinity's balance-math expressions and
 * the &lt;name&gt;_&lt;amount&gt; tail grammar its valued
 * placeholders use. Bukkit-free; the expansion class in
 * hook/ supplies balances, quotes and held items.
 */
public final class PlaceholderMath {
    private PlaceholderMath() {}

    /**
     * Apply a Divinity math tail — {@code +_1000},
     * {@code -_2.5}, {@code *_2}, {@code /_4} (an {@code x}
     * also multiplies) — to a balance. Null when the tail
     * doesn't parse or would divide by zero.
     */
    public static Double balanceMath(double balance, String tail) {
        if (tail == null) return null;
        String t = tail.trim();
        int cut = t.indexOf('_');
        if (cut < 1 || cut == t.length() - 1) return null;
        String op = t.substring(0, cut).trim().toLowerCase(Locale.ROOT);
        double value;
        try { value = Double.parseDouble(t.substring(cut + 1).trim()); }
        catch (RuntimeException e) { return null; }
        return switch (op) {
            case "+" -> balance + value;
            case "-" -> balance - value;
            case "*", "x" -> balance * value;
            case "/" -> value == 0 ? null : balance / value;
            default -> null;
        };
    }

    /**
     * Split a valued-placeholder tail — {@code DIAMOND_SWORD_5}
     * — into [name, amount]: the amount is the LAST
     * underscore-separated segment, and only when it is a
     * positive integer (material names carry underscores of
     * their own). Null when the tail has no numeric end.
     */
    public static String[] valuedTail(String tail) {
        if (tail == null) return null;
        String t = tail.trim();
        int cut = t.lastIndexOf('_');
        if (cut <= 0 || cut == t.length() - 1) return null;
        String amount = t.substring(cut + 1);
        try {
            if (Integer.parseInt(amount) <= 0) return null;
        } catch (RuntimeException e) { return null; }
        return new String[]{t.substring(0, cut), amount};
    }
}
