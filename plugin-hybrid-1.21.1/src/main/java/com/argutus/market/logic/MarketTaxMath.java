package com.argutus.market.logic;

import java.util.Locale;
import java.util.Map;

/**
 * The faction purchase tax (§M24, 0.4.4) — pure math. Tyler's
 * ruling (2026-12-11): "if you are in a faction you pay a small
 * fee for the market purchases" — standing in a faction's claimed
 * territory, an item purchase carries a small fee on top of the
 * price, paid into that faction's treasury. The rate is ONE flat
 * config percent for every government in v1, with a per-government
 * override map so varying it later is a config change, not a code
 * change. The one baked-in exception is doctrine, not a rate:
 * an Anarchist state has no state, so it collects nothing unless
 * the operator explicitly configures a rate for it.
 */
public final class MarketTaxMath {

    private MarketTaxMath() {}

    /** The shipped default: a small fee (config market-tax.purchase-percent). */
    public static final double DEFAULT_PERCENT = 2.0;

    /**
     * The percent that applies under {@code governmentId}:
     * an explicit per-government override wins (even for
     * anarchist — an operator who configures it means it);
     * anarchist otherwise collects 0; every other government,
     * known or unknown, inherits the flat default. Negative
     * configuration reads as 0 — a tax never pays the buyer.
     * A null government (wilderness / no faction) is 0: there
     * is nobody to collect.
     */
    public static double percentFor(String governmentId, double defaultPercent,
                                    Map<String, Double> overrides) {
        if (governmentId == null || governmentId.isBlank()) return 0;
        String gov = governmentId.trim().toLowerCase(Locale.ROOT);
        if (overrides != null) {
            for (Map.Entry<String, Double> e : overrides.entrySet()) {
                if (e.getKey() != null && e.getKey().trim().equalsIgnoreCase(gov)
                        && e.getValue() != null) {
                    return Math.max(0, e.getValue());
                }
            }
        }
        if (gov.equals("anarchist")) return 0;
        return Math.max(0, defaultPercent);
    }

    /**
     * The fee on a purchase total, rounded to cents (half up) —
     * the market's money shape. The buyer is charged
     * {@code total + fee} and the faction receives exactly
     * {@code fee}: rounding lives entirely inside the fee, so
     * conservation is exact, never approximate.
     */
    public static double fee(double total, double percent) {
        if (total <= 0 || percent <= 0) return 0;
        return Math.round(total * percent) / 100.0;
    }
}
