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
