package com.argutus.market.economy;

import com.argutus.market.store.SharedMarketStore;

import java.util.Map;
import java.util.UUID;

/**
 * The STANDALONE economy port (SPEC §M16, 0.3.0): the market's
 * own book IS the economy. No DivinityEconomy anywhere in this
 * class — no file reads, no plugin lookups; money lives in the
 * shared store's per-player live accounts (the same book the
 * Vault face, PromotedEconomy, serves), and prices come from
 * the price book, never from a live foreign table, so every
 * "live table" answer is empty by construction.
 *
 * marketLive() is TRUE: in standalone mode the economy is up
 * because WE are up. The lifecycle never consults it in
 * standalone mode (the service pins its state); the answer
 * exists for status surfaces and for any legacy-shaped caller.
 */
public final class StandaloneEconomyPort implements EconomyPort {

    private final SharedMarketStore store;

    public StandaloneEconomyPort(SharedMarketStore store) {
        this.store = store;
    }

    @Override public boolean marketLive() { return true; }

    /** Prices are the book's, not a live table's: the service's quote path reads the book outside MIRRORING. */
    @Override public Double livePrice(String itemKey) { return null; }

    @Override public Map<String, LiveEntry> liveEntries() { return Map.of(); }

    @Override public Map<String, LiveEntry> liveEnchantEntries() { return Map.of(); }

    /** No foreign desk's scales exist to inherit: trades price at the book, 1:1. */
    @Override public double buyScale() { return 1.0; }

    @Override public double sellScale() { return 1.0; }

    @Override public double balance(UUID player) { return store.liveBalance(player); }

    @Override public boolean deposit(UUID player, double amount) {
        if (amount <= 0) return false;
        store.setLiveBalance(player, store.liveBalance(player) + amount);
        return true;
    }

    @Override public boolean withdraw(UUID player, double amount) {
        if (amount <= 0) return false;
        double balance = store.liveBalance(player);
        if (balance + 1e-9 < amount) return false;
        store.setLiveBalance(player, Math.max(0, balance - amount));
        return true;
    }
}
