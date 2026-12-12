package com.argutus.market.logic;

/**
 * PORT (ArgutusMarket 0.1.0): faithful port of ArgutusNPCs'
 * com.argutus.npcs.logic.PriceMath (SPEC §50) — same numbers,
 * same curves. This repo's SPEC §M3 is the local text.
 *
 * Market-mimic pricing (SPEC §50, NPCs 1.5.15, Tyler's second
 * amendment 2026-11-29 11:47 EST: "make sure the backup mimics
 * divinity craft market") — the pure math of the price backup's
 * fallback mode.
 *
 * DivinityEconomy prices move with supply via elasticity. The
 * backup therefore does not serve a frozen photo: it keeps a
 * SHADOW QUANTITY per item, seeded from the daily snapshot's
 * QUANTITY, and prices off the anchored elasticity curve
 *
 *     fallbackPrice = snapshotPrice × (snapshotQty / shadowQty) ^ elasticity
 *
 * The anchor is exact: shadowQty == snapshotQty → the price IS
 * the snapshot price. §50's own trades move the shadow while the
 * fallback serves: an import draws the shadow down (scarcity —
 * later fallback prices rise), an export adds to it (glut —
 * prices fall). When DivinityEconomy returns, live prices win
 * immediately and the next daily snapshot reseeds the shadow.
 *
 * (DivinityEconomy's own jar exposes no price formula to this
 * layer — the access route is its data file — so the anchored
 * curve above is the spec, per the amendment's own fallback
 * clause.)
 *
 * Bukkit-free: prices and quantities are doubles.
 */
public final class PriceMath {
    private PriceMath() {}

    /** The shadow quantity never falls below this on an import draw — scarcity stays finite. */
    public static final double SHADOW_FLOOR = 1.0;

    /**
     * The mimic price for one item. Degenerate inputs (no price,
     * no quantities) return the snapshot price unchanged — an
     * item the market barely tracks must not invent movement.
     */
    public static double mimicPrice(double snapshotPrice, double snapshotQty, double shadowQty, double elasticity) {
        if (snapshotPrice <= 0) return Math.max(0, snapshotPrice);
        if (snapshotQty <= 0 || shadowQty <= 0) return snapshotPrice;
        return snapshotPrice * Math.pow(snapshotQty / shadowQty, elasticity);
    }

    /** An import of {@code qty} units draws the shadow supply down, floored at SHADOW_FLOOR. */
    public static double shadowAfterImport(double shadowQty, int qty) {
        return Math.max(SHADOW_FLOOR, shadowQty - Math.max(0, qty));
    }

    /**
     * The §M23 (0.4.3) settlement integral: the total value of
     * moving the shadow from {@code shadowFrom} to {@code shadowTo}
     * along the anchored mimic curve — ∫ anchorPrice ×
     * (anchorQty / q)^elasticity dq between the two shadow
     * quantities, always non-negative (direction is the caller's
     * business). A trade that settles for this total prices its
     * own impact IN: each successive unit settles at the price
     * the units before it pushed the curve to, so a round trip
     * over the same shadow interval costs exactly what it pays
     * and no money is created by the cycle (the pre-0.4.3 flat
     * settlement paid the whole quantity at the pre-trade price
     * and moved the shadow only after payment — the standalone
     * sell→buyback mint, audit B1).
     *
     * Degenerate inputs mirror mimicPrice: a non-positive anchor
     * price settles nothing; a non-positive anchor quantity or a
     * zero elasticity means the curve is flat, so the total is
     * the anchor price times the quantity moved. Elasticity
     * exactly 1 takes the logarithmic form. For elasticity < 1
     * the integral down to a zero shadow is finite and exact
     * (a buy that drains the book prices the full traded
     * quantity, including the units below the display floor);
     * for elasticity ≥ 1 the lower bound is clamped to
     * SHADOW_FLOOR so the total stays finite.
     */
    public static double integratedTotal(double anchorPrice, double anchorQty,
                                         double shadowFrom, double shadowTo, double elasticity) {
        if (anchorPrice <= 0) return 0;
        double moved = Math.abs(shadowTo - shadowFrom);
        if (moved <= 0) return 0;
        if (anchorQty <= 0 || elasticity == 0) return anchorPrice * moved;
        double lo = Math.min(shadowFrom, shadowTo);
        double hi = Math.max(shadowFrom, shadowTo);
        if (elasticity == 1.0) {
            return anchorPrice * anchorQty * Math.log(hi / Math.max(lo, SHADOW_FLOOR));
        }
        double loTerm = elasticity < 1.0 && lo <= 0 ? 0 : Math.pow(Math.max(lo, SHADOW_FLOOR), 1.0 - elasticity);
        return anchorPrice * Math.pow(anchorQty, elasticity)
                * (Math.pow(hi, 1.0 - elasticity) - loTerm) / (1.0 - elasticity);
    }

    /** An export of {@code qty} units adds to the shadow supply. */
    public static double shadowAfterExport(double shadowQty, int qty) {
        return shadowQty + Math.max(0, qty);
    }

    /**
     * The fallback selection order, Tyler's amendment verbatim:
     * the live market price wins; else the snapshot's shadow
     * price; else null — the caller's flat reference basis is the
     * last resort and is NOT this method's business.
     */
    public static Double selectReference(Double live, Double snapshotShadow) {
        return selectReference(live, snapshotShadow, null);
    }

    /**
     * The §51.7 (1.5.38) extension of the order for items Divinity
     * never prices: live market price → snapshot shadow → the
     * reference book's quote (the config reference table, or the
     * scrap default for unlisted modded items, moved by the
     * reference shadow) → null. Vanilla items never reach the
     * third tier — their reference quote is null by construction —
     * so the two-argument order above is unchanged for them.
     */
    public static Double selectReference(Double live, Double snapshotShadow, Double reference) {
        if (live != null) return live;
        if (snapshotShadow != null) return snapshotShadow;
        return reference;
    }
}
