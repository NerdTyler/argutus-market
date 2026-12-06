package com.argutus.market.economy;

import java.util.Map;
import java.util.UUID;

/**
 * The economy seam (SPEC §M6) — everything ArgutusMarket needs
 * from the economy it is based on, behind one interface.
 *
 * The REFERENCE implementation is DivinityEconomyPort, and it is
 * the one this plugin ships and defaults to: ArgutusMarket is
 * BASED ON DivinityEconomy — its prices are Divinity's prices,
 * its money is Divinity money (through Vault, whose provider
 * DivinityEconomy is). This port exists for ADAPTATION — another
 * economy can be implemented behind it — not for
 * economy-agnostic operation: with no economy behind the port
 * there is no price basis and no money, and the market does not
 * open (the survival books of §M7 are Divinity-derived for the
 * same reason).
 *
 * Implementations must be fail-soft: absence reads as
 * marketLive() == false, null prices, empty tables, failed
 * transfers — never as an exception into the market.
 */
public interface EconomyPort {

    /** One item's live market state, straight from the economy's own table. */
    record LiveEntry(double price, double quantity, double elasticity) {}

    /** Is the live economy up right now (its market and its money reachable)? The outage signal. */
    boolean marketLive();

    /** The live price of one item key, or null — economy down, or the item unpriced there. */
    Double livePrice(String itemKey);

    /** The whole live market table (item key → entry) — the price book's snapshot source; empty while down. */
    Map<String, LiveEntry> liveEntries();

    /**
     * The live ENCHANT table (enchant book key → entry) — the
     * enchant market's basis source (§M15); empty while down or
     * when the economy carries no enchant table. Keys are the
     * market's own enchant keys ({@code enchant:<path>}).
     */
    Map<String, LiveEntry> liveEnchantEntries();

    /** The economy's buy price scale for player trades (1.0 when it carries none). */
    double buyScale();

    /** The economy's sell price scale for player trades (1.0 when it carries none). */
    double sellScale();

    /** A player's real balance; 0 while unreachable. */
    double balance(UUID player);

    /** Deposit real money; true only when the deposit actually landed. */
    boolean deposit(UUID player, double amount);

    /** Withdraw real money; true only when the withdrawal actually landed. */
    boolean withdraw(UUID player, double amount);
}
