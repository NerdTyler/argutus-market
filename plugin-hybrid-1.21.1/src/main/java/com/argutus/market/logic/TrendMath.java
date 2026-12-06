package com.argutus.market.logic;

/**
 * Federation demand-pool math (§M11): in follow mode an item's
 * price is the PriceMath mimic curve evaluated on the COMBINED
 * volume of the whole federation — local shadow plus accepted
 * remote trend volume — with the remote pull bounded per window
 * so a lying or runaway reporter can nudge a price, never swing
 * it.
 *
 * Trend volume is expressed as a NET SHADOW DELTA: remote sells
 * add stock (price pressure down), remote buys draw it (price
 * pressure up) — the same signs the local shadow moves with.
 */
public final class TrendMath {
    private TrendMath() {}

    /** The combined pool's stock for one item: local + remote net, never below zero. */
    public static double combinedQty(double localQty, double remoteNetQty) {
        return Math.max(0, localQty + remoteNetQty);
    }

    /**
     * Bound the remote pull: the federated price may sit at most
     * capFraction away from the local-only price, in either
     * direction, within one sync window. Over successive windows
     * the local price itself moves (local trades land in the
     * local book), so convergence happens window by window.
     */
    public static double boundedPrice(double localPrice, double combinedPrice, double capFraction) {
        double cap = Math.max(0, capFraction);
        if (combinedPrice > localPrice) return Math.min(combinedPrice, localPrice * (1 + cap));
        if (combinedPrice < localPrice) return Math.max(combinedPrice, localPrice * (1 - cap));
        return localPrice;
    }

    /** Clamp one reporter's per-item net volume to the aggregation cap (the per-reporter fence). */
    public static double clampReporterNet(double net, double cap) {
        if (cap <= 0) return net;
        return Math.max(-cap, Math.min(cap, net));
    }
}
