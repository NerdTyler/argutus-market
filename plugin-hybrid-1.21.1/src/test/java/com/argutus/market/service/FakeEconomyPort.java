package com.argutus.market.service;

import com.argutus.market.economy.EconomyPort;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** A controllable EconomyPort for service tests: liveness, price table, balances, and transfer recording. */
final class FakeEconomyPort implements EconomyPort {
    boolean live = true;
    boolean depositOk = true;
    boolean withdrawOk = true;
    final Map<String, LiveEntry> table = new LinkedHashMap<>();
    final Map<String, LiveEntry> enchantTable = new LinkedHashMap<>();
    final Map<UUID, Double> balances = new HashMap<>();
    final List<String> deposits = new ArrayList<>();
    final List<String> withdrawals = new ArrayList<>();
    double buyScale = 1.0;
    double sellScale = 1.0;

    @Override public boolean marketLive() { return live; }

    @Override public Double livePrice(String itemKey) {
        if (!live) return null;
        LiveEntry e = table.get(itemKey);
        return e == null ? null : e.price();
    }

    @Override public Map<String, LiveEntry> liveEntries() {
        return live ? table : Map.of();
    }

    @Override public Map<String, LiveEntry> liveEnchantEntries() {
        return live ? enchantTable : Map.of();
    }

    @Override public double buyScale() { return buyScale; }
    @Override public double sellScale() { return sellScale; }

    @Override public double balance(UUID player) { return balances.getOrDefault(player, 0.0); }

    @Override public boolean deposit(UUID player, double amount) {
        if (!live || !depositOk) return false;
        balances.merge(player, amount, Double::sum);
        deposits.add(player + ":" + amount);
        return true;
    }

    @Override public boolean withdraw(UUID player, double amount) {
        if (!live || !withdrawOk) return false;
        if (balance(player) + 1e-9 < amount) return false;
        balances.merge(player, -amount, Double::sum);
        withdrawals.add(player + ":" + amount);
        return true;
    }
}
