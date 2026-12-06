package com.argutus.market.economy;

import java.util.Map;
import java.util.UUID;

/**
 * The EconomyPort's null implementation (SPEC §M6): no live
 * economy, no prices, no money. It exists so the seam has a
 * defined empty value (tests, adaptation starting point) — it is
 * NOT a supported way to run the market: behind this port there
 * is no price basis, and ArgutusMarket stays closed until real
 * books exist (see the survival lifecycle, §M7).
 */
public final class NoOpEconomyPort implements EconomyPort {

    @Override public boolean marketLive() { return false; }

    @Override public Double livePrice(String itemKey) { return null; }

    @Override public Map<String, LiveEntry> liveEntries() { return Map.of(); }

    @Override public Map<String, LiveEntry> liveEnchantEntries() { return Map.of(); }

    @Override public double buyScale() { return 1.0; }

    @Override public double sellScale() { return 1.0; }

    @Override public double balance(UUID player) { return 0; }

    @Override public boolean deposit(UUID player, double amount) { return false; }

    @Override public boolean withdraw(UUID player, double amount) { return false; }
}
