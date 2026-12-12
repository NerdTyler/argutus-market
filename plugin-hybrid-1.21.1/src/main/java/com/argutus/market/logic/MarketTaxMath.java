package com.argutus.market.logic;

import java.util.Locale;
import java.util.Map;

/**
 * The faction purchase tax (§M24, 0.4.4; uniform rate §M26,
 * 0.4.6) — pure math. Tyler's rulings (2026-12-11): buying in a
 * faction's claimed territory carries a fee on top of the price
 * into that faction's treasury, and "caesar sets his rate based
 * on how his faction type works" — ONE rate per government type,
 * the same rate every other tax surface collects.
 *
 * SINGLE SOURCE: ArgutusCompanies config
 * {@code climate.<government>.tax-rate} (a fraction: 0.05 = 5%).
 * The host reads that live value and passes it in; the table
 * below is only the standalone fallback mirroring the shipped
 * Companies defaults, so a market without Companies still taxes
 * uniformly instead of falling back to the retired flat 2%.
 * Legacy {@code market-tax.purchase-percent} /
 * {@code market-tax.rates} keys are deprecated and ignored.
 */
public final class MarketTaxMath {

    private MarketTaxMath() {}

    /** Standalone fallback percents, mirroring Companies climate defaults. Unknown/wilderness = 0. */
    private static final Map<String, Double> UNIFORM_PERCENT = Map.ofEntries(
            Map.entry("fascist", 10.0),
            Map.entry("monarchy", 5.0),
            Map.entry("junta", 5.0),
            Map.entry("theocracy", 5.0),
            Map.entry("feudal", 5.0),
            Map.entry("technocracy", 5.0),
            Map.entry("republic", 5.0),
            Map.entry("collective", 5.0),
            Map.entry("oligarchy", 1.0),
            Map.entry("anarchist", 0.0),
            Map.entry("warband", 0.0));

    /**
     * The uniform percent for {@code governmentId}.
     * {@code climateRateFraction} is the live Companies
     * {@code climate.<gov>.tax-rate} when the host could read it
     * (null = Companies absent/unset -> fallback table). A null
     * or blank government (wilderness) collects nothing: there
     * is nobody to collect. Negative values read as 0 — a tax
     * never pays the buyer.
     */
    public static double uniformPercent(String governmentId, Double climateRateFraction) {
        if (governmentId == null || governmentId.isBlank()) return 0;
        if (climateRateFraction != null) return Math.max(0, climateRateFraction * 100.0);
        return UNIFORM_PERCENT.getOrDefault(governmentId.trim().toLowerCase(Locale.ROOT), 0.0);
    }

    /** Fallback-table percent (no live Companies climate read). */
    public static double uniformPercent(String governmentId) {
        return uniformPercent(governmentId, null);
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
