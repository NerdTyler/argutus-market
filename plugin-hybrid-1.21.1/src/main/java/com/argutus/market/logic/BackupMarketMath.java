package com.argutus.market.logic;

/**
 * PORT (ArgutusMarket 0.1.0): faithful port of ArgutusNPCs'
 * com.argutus.npcs.logic.BackupMarketMath (SPEC §51/§51.7).
 * This repo's SPEC §M4/§M5 are the local text.
 *
 * Backup market player access (SPEC §51, NPCs 1.5.15) — the pure
 * arithmetic of the ledger market that opens ONLY while
 * DivinityEconomy is down.
 *
 * The load-bearing fact (live boot log, 2026-11-29):
 * DivinityEconomy IS the Vault economy provider. With it down,
 * Vault has NO economy and real player balances are unreachable,
 * so backup trades settle in an NPCs-kept per-player LEDGER:
 * selling credits it, buying debits it, and it can NEVER go
 * negative — a player can only spend what they have earned
 * selling into the backup during the same outage. When
 * DivinityEconomy returns, positive balances settle into real
 * Vault balances exactly once per player per outage period.
 *
 * Prices are the §50 shadow quotes (PriceMath) with Divinity's
 * own buy/sell scales applied when its config carries them.
 * Player trades move the same shadow book the Director trades
 * move — one market, two doors.
 *
 * Bukkit-free: money is doubles.
 */
public final class BackupMarketMath {
    private BackupMarketMath() {}

    private static final double EPS = 1e-9;

    /** Player access is open exactly while the real market is unavailable — never in parallel with it. */
    public static boolean accessOpen(boolean marketLive) {
        return !marketLive;
    }

    /**
     * The §51.7 (1.5.38) per-item-class verdict (Tyler's amendment:
     * "the modded sells to the backup all the time since divinity
     * isnt using modded items"). The outage-only rule binds VANILLA
     * items exactly as before — while Divinity is live they trade
     * at the real market, never in parallel. MODDED items (any
     * non-minecraft registry key) are tradeable through the backup
     * at ALL times: Divinity never prices them, so the backup is
     * their only market and no parallel-market conflict can exist.
     */
    public static boolean accessOpen(boolean marketLive, boolean moddedItem) {
        return moddedItem || !marketLive;
    }

    // ------------------------------------------------------------ ledger

    /** A debit the ledger can cover. The ledger never goes negative — this is the whole rule. */
    public static boolean canDebit(double balance, double cost) {
        return cost >= 0 && balance + EPS >= cost;
    }

    /** Balance after a sale credit (credits are never negative). */
    public static double afterCredit(double balance, double credit) {
        return balance + Math.max(0, credit);
    }

    /** Balance after a buy debit; an unaffordable debit leaves the balance untouched. */
    public static double afterDebit(double balance, double cost) {
        return canDebit(balance, cost) ? balance - cost : balance;
    }

    /** The shortfall a refused buy reports: how much more ledger credit the player needs. */
    public static double shortfall(double balance, double cost) {
        return Math.max(0, cost - Math.max(0, balance));
    }

    // ------------------------------------------------------------ caps and bounds

    /** Sell-credit headroom left under a player's daily cap. */
    public static double sellCreditHeadroom(double soldToday, double dailyCap) {
        return Math.max(0, dailyCap - Math.max(0, soldToday));
    }

    /** The largest whole-unit sale whose credit fits the remaining daily headroom. */
    public static int sellQtyUnderCap(int qtyWanted, double unitPrice, double headroom) {
        if (qtyWanted <= 0 || unitPrice <= 0) return 0;
        int byCap = (int) Math.floor((Math.max(0, headroom) + EPS) / unitPrice);
        return Math.min(qtyWanted, byCap);
    }

    /** Buys are bounded by the shadow stock on hand — the backup cannot sell what the market doesn't hold. */
    public static int buyQtyBounded(int qtyWanted, double shadowQty) {
        if (qtyWanted <= 0) return 0;
        int stock = (int) Math.floor(Math.max(0, shadowQty) + EPS);
        return Math.min(qtyWanted, stock);
    }

    // ------------------------------------------------------------ player prices

    /** What a player pays per unit: the shadow quote with Divinity's buy scale applied. */
    public static double playerBuyUnit(double shadowQuote, double buyScale) {
        return Math.max(0, shadowQuote) * Math.max(0, buyScale);
    }

    /** What a player receives per unit: the shadow quote with Divinity's sell scale applied. */
    public static double playerSellUnit(double shadowQuote, double sellScale) {
        return Math.max(0, shadowQuote) * Math.max(0, sellScale);
    }

    // ------------------------------------------------------------ settlement

    /**
     * The amount due at settlement: a positive balance not yet
     * settled for this outage period. Settling twice pays once —
     * the second call sees the settled flag and is due nothing.
     */
    public static double settlementDue(double balance, boolean alreadySettled) {
        return alreadySettled ? 0 : Math.max(0, balance);
    }
}
