package com.argutus.market.economy;

import com.argutus.market.store.SharedMarketStore;
import net.milkbowl.vault.economy.AbstractEconomy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.OfflinePlayer;

/**
 * FOREVER MODE's money (SPEC §M7): when the market is PROMOTED,
 * this is the Vault economy. Balances live in the shared store's
 * per-player shards, so the sister server's provider — registered
 * from the same promotion — serves the SAME book: one economy,
 * two doors, identical balances (§M8).
 *
 * Seeding happened in the store (balance book + outage ledger
 * deltas) before registration; this class is a thin Vault skin
 * over that book. Every mutation writes the player's shard
 * through to disk in the same call.
 */
public final class PromotedEconomy extends AbstractEconomy {

    private final SharedMarketStore store;
    private final String currencySingular;
    private final String currencyPlural;

    public PromotedEconomy(SharedMarketStore store, String currencySingular, String currencyPlural) {
        this.store = store;
        this.currencySingular = currencySingular;
        this.currencyPlural = currencyPlural;
    }

    @Override public boolean isEnabled() { return true; }

    @Override public String getName() { return "ArgutusMarket"; }

    @Override public boolean hasBankSupport() { return false; }

    // No bank support (hasBankSupport() == false): every bank call answers "not implemented", per the Vault contract.
    private static EconomyResponse noBanks() {
        return new EconomyResponse(0, 0, EconomyResponse.ResponseType.NOT_IMPLEMENTED, "ArgutusMarket does not support banks.");
    }

    @Override public EconomyResponse createBank(String name, OfflinePlayer player) { return noBanks(); }
    @Override public EconomyResponse createBank(String name, String player) { return noBanks(); }
    @Override public EconomyResponse deleteBank(String name) { return noBanks(); }
    @Override public EconomyResponse bankBalance(String name) { return noBanks(); }
    @Override public EconomyResponse bankHas(String name, double amount) { return noBanks(); }
    @Override public EconomyResponse bankWithdraw(String name, double amount) { return noBanks(); }
    @Override public EconomyResponse bankDeposit(String name, double amount) { return noBanks(); }
    @Override public EconomyResponse isBankOwner(String name, OfflinePlayer player) { return noBanks(); }
    @Override public EconomyResponse isBankOwner(String name, String playerName) { return noBanks(); }
    @Override public EconomyResponse isBankMember(String name, OfflinePlayer player) { return noBanks(); }
    @Override public EconomyResponse isBankMember(String name, String playerName) { return noBanks(); }
    @Override public java.util.List<String> getBanks() { return java.util.List.of(); }

    @Override public int fractionalDigits() { return 2; }

    @Override public String format(double amount) { return String.format(java.util.Locale.ROOT, "%.2f", amount); }

    @Override public String currencyNamePlural() { return currencyPlural; }

    @Override public String currencyNameSingular() { return currencySingular; }

    @Override
    public boolean hasAccount(OfflinePlayer player) {
        return store.hasLiveAccount(player.getUniqueId());
    }

    @Override
    public boolean createPlayerAccount(OfflinePlayer player) {
        if (store.hasLiveAccount(player.getUniqueId())) return false;
        store.setLiveBalance(player.getUniqueId(), store.liveBalance(player.getUniqueId()));
        return true;
    }

    @Override public boolean hasAccount(String playerName) {
        OfflinePlayer p = org.bukkit.Bukkit.getOfflinePlayer(playerName);
        return p != null && hasAccount(p);
    }

    @Override public boolean hasAccount(OfflinePlayer player, String worldName) { return hasAccount(player); }

    @Override public boolean hasAccount(String playerName, String worldName) { return hasAccount(playerName); }

    @Override public boolean createPlayerAccount(String playerName) {
        OfflinePlayer p = org.bukkit.Bukkit.getOfflinePlayer(playerName);
        return p != null && createPlayerAccount(p);
    }

    @Override public boolean createPlayerAccount(OfflinePlayer player, String worldName) { return createPlayerAccount(player); }

    @Override public boolean createPlayerAccount(String playerName, String worldName) { return createPlayerAccount(playerName); }

    @Override
    public double getBalance(OfflinePlayer player) {
        return store.liveBalance(player.getUniqueId());
    }

    @Override
    public boolean has(OfflinePlayer player, double amount) {
        return getBalance(player) >= amount;
    }

    @Override
    public EconomyResponse withdrawPlayer(OfflinePlayer player, double amount) {
        double balance = getBalance(player);
        if (amount < 0) {
            return new EconomyResponse(0, balance, EconomyResponse.ResponseType.FAILURE, "Cannot withdraw a negative amount");
        }
        if (balance < amount) {
            return new EconomyResponse(0, balance, EconomyResponse.ResponseType.FAILURE, "Insufficient funds");
        }
        double after = balance - amount;
        store.setLiveBalance(player.getUniqueId(), after);
        return new EconomyResponse(amount, after, EconomyResponse.ResponseType.SUCCESS, null);
    }

    @Override
    public EconomyResponse depositPlayer(OfflinePlayer player, double amount) {
        double balance = getBalance(player);
        if (amount < 0) {
            return new EconomyResponse(0, balance, EconomyResponse.ResponseType.FAILURE, "Cannot deposit a negative amount");
        }
        double after = balance + amount;
        store.setLiveBalance(player.getUniqueId(), after);
        return new EconomyResponse(amount, after, EconomyResponse.ResponseType.SUCCESS, null);
    }

    // The name/world variants Vault's AbstractEconomy leaves abstract:
    // one world, one book — they all resolve to the same live balance.
    private static OfflinePlayer byName(String playerName) {
        return org.bukkit.Bukkit.getOfflinePlayer(playerName);
    }

    private static EconomyResponse noSuchPlayer(String playerName) {
        return new EconomyResponse(0, 0, EconomyResponse.ResponseType.FAILURE, "Unknown player: " + playerName);
    }

    @Override public double getBalance(String playerName) {
        OfflinePlayer p = byName(playerName);
        return p == null ? 0 : getBalance(p);
    }

    @Override public double getBalance(OfflinePlayer player, String worldName) { return getBalance(player); }

    @Override public double getBalance(String playerName, String worldName) { return getBalance(playerName); }

    @Override public boolean has(String playerName, double amount) {
        OfflinePlayer p = byName(playerName);
        return p != null && has(p, amount);
    }

    @Override public boolean has(OfflinePlayer player, String worldName, double amount) { return has(player, amount); }

    @Override public boolean has(String playerName, String worldName, double amount) { return has(playerName, amount); }

    @Override public EconomyResponse withdrawPlayer(String playerName, double amount) {
        OfflinePlayer p = byName(playerName);
        return p == null ? noSuchPlayer(playerName) : withdrawPlayer(p, amount);
    }

    @Override public EconomyResponse withdrawPlayer(OfflinePlayer player, String worldName, double amount) { return withdrawPlayer(player, amount); }

    @Override public EconomyResponse withdrawPlayer(String playerName, String worldName, double amount) { return withdrawPlayer(playerName, amount); }

    @Override public EconomyResponse depositPlayer(String playerName, double amount) {
        OfflinePlayer p = byName(playerName);
        return p == null ? noSuchPlayer(playerName) : depositPlayer(p, amount);
    }

    @Override public EconomyResponse depositPlayer(OfflinePlayer player, String worldName, double amount) { return depositPlayer(player, amount); }

    @Override public EconomyResponse depositPlayer(String playerName, String worldName, double amount) { return depositPlayer(playerName, amount); }
}
