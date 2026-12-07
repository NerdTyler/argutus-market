package com.argutus.market.logic;

/**
 * Item Damage Scaling (§M20, 0.4.0 — GAP-22): Divinity's
 * live config turns it ON in the Materials, Entities and
 * Potions sections — "if a sword has 10% durability, then
 * the price of the sword will be 10%". A damaged item sells
 * pro-rata to its REMAINING durability fraction.
 *
 * Bukkit-free: the caller reads (damage, maxDurability) off
 * the item meta; this class is the arithmetic.
 */
public final class DurabilityMath {
    private DurabilityMath() {}

    /** The remaining-durability fraction in [0,1]: 1 for an undamaged or non-damageable item, 0 for a fully spent one. */
    public static double remainingFraction(int damage, int maxDurability) {
        if (maxDurability <= 0) return 1.0;
        double f = 1.0 - (double) Math.max(0, damage) / (double) maxDurability;
        return Math.max(0.0, Math.min(1.0, f));
    }

    /** One unit's sell value under the scaling rule (the flat unit when scaling is off). */
    public static double scaledUnit(double flatUnit, int damage, int maxDurability, boolean scalingOn) {
        if (!scalingOn) return flatUnit;
        return flatUnit * remainingFraction(damage, maxDurability);
    }
}
