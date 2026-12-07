package com.argutus.market.hook;

import com.argutus.market.ArgutusMarket;
import com.argutus.market.command.EnchantItems;
import com.argutus.market.command.SellInspector;
import com.argutus.market.command.VariantItems;
import com.argutus.market.logic.ItemAliases;
import com.argutus.market.logic.ItemKeys;
import com.argutus.market.logic.PlaceholderMath;
import com.argutus.market.service.MarketService;
import com.argutus.market.store.SharedMarketStore;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Divinity's PlaceholderAPI expansion, mirrored (§M20, 0.4.0 —
 * GAP-18): the {@code %de_*%} surface Divinity documents in its
 * config header, registered when PlaceholderAPI is present (a
 * softdepend — its absence costs nothing). PlaceholderAPI IS
 * installed on the Argutus servers, so scoreboards, holograms,
 * tablists and NPC text written against Divinity's names keep
 * rendering after the switchover.
 *
 * The grammar is Divinity's: formatted values by default, the
 * {@code raw_} forms unformatted, {@code balance_math_<op>_<n>}
 * arithmetic, valued material tails split at the LAST
 * underscore (PlaceholderMath). Argutus has no per-world gates
 * (intentional difference I-4), so the world forms answer from
 * the one global door: enabled worlds are all worlds, disabled
 * worlds are none.
 */
public final class DePlaceholderExpansion extends PlaceholderExpansion {

    private final ArgutusMarket plugin;
    private final MarketService service;
    private final ItemAliases aliases;

    public DePlaceholderExpansion(ArgutusMarket plugin, MarketService service, ItemAliases aliases) {
        this.plugin = plugin;
        this.service = service;
        this.aliases = aliases == null ? ItemAliases.empty() : aliases;
    }

    @Override public String getIdentifier() { return "de"; }

    @Override public String getAuthor() { return "Gord (for Argutus Gaming)"; }

    @Override public String getVersion() { return plugin.getDescription().getVersion(); }

    @Override public boolean persist() { return true; }

    @Override
    public String onRequest(OfflinePlayer player, String params) {
        if (params == null) return null;
        String lower = params.toLowerCase(Locale.ROOT);

        // ---- balances
        if (lower.equals("player_balance")) return player == null ? null : fmt(balance(player));
        if (lower.equals("raw_player_balance")) return player == null ? null : raw(balance(player));
        if (lower.startsWith("balance_math_")) {
            if (player == null) return null;
            Double v = PlaceholderMath.balanceMath(balance(player), params.substring("balance_math_".length()));
            return v == null ? "" : fmt(v);
        }
        if (lower.startsWith("raw_balance_math_")) {
            if (player == null) return null;
            Double v = PlaceholderMath.balanceMath(balance(player), params.substring("raw_balance_math_".length()));
            return v == null ? "" : raw(v);
        }
        if (lower.startsWith("format_money_")) {
            Double v = parseDouble(params.substring("format_money_".length()));
            return v == null ? "" : fmt(v);
        }

        // ---- valued material forms: %de_[raw_]material_[SB]Value_<name>_<amount>%
        boolean rawForm = lower.startsWith("raw_material_");
        String rest = rawForm ? params.substring("raw_".length()) : params;
        String restLower = rest.toLowerCase(Locale.ROOT);
        if (restLower.startsWith("material_svalue_") || restLower.startsWith("material_bvalue_")) {
            boolean sell = restLower.startsWith("material_svalue_");
            String[] tail = PlaceholderMath.valuedTail(rest.substring("material_xvalue_".length()));
            if (tail == null) return "";
            String key = resolveItemKey(tail[0]);
            Double unit = sell ? service.sellUnit(key) : service.buyUnit(key);
            if (unit == null) return "";
            double total = unit * Integer.parseInt(tail[1]);
            return rawForm ? raw(total) : fmt(total);
        }
        if (restLower.startsWith("material_stock_")) {
            String key = resolveItemKey(rest.substring("material_stock_".length()));
            return raw(service.store().shadowQty(key));
        }
        if (restLower.startsWith("material_stack_")) {
            String key = resolveItemKey(rest.substring("material_stack_".length()));
            ItemStack probe = VariantItems.create(key, 1);
            return probe == null ? "" : String.valueOf(probe.getMaxStackSize());
        }

        // ---- enchant stock
        if (lower.startsWith("enchant_stock_")) {
            String key = MarketService.enchantKeyOf(params.substring("enchant_stock_".length()));
            return raw(service.store().shadowQty(key));
        }

        // ---- the XP desk
        if (lower.startsWith("exp_svalue_") || lower.startsWith("exp_bvalue_")) {
            boolean sell = lower.startsWith("exp_svalue_");
            Integer amount = parseInt(params.substring("exp_xvalue_".length()));
            if (amount == null) return "";
            Double unit = sell ? service.sellUnit(MarketService.XP_KEY) : service.buyUnit(MarketService.XP_KEY);
            return unit == null ? "" : fmt(unit * amount);
        }

        // ---- the held item
        if (lower.equals("hand_value_total")) return handTotal(player);
        if (lower.equals("hand_value_material")) return handMaterial(player);
        if (lower.equals("hand_value_enchant")) return handEnchant(player);

        // ---- market-wide aggregates
        if (lower.equals("material_inflation")) return raw(inflation(false));
        if (lower.equals("enchant_inflation")) return raw(inflation(true));
        if (lower.equals("material_total_quantity")) return raw(totalQuantity(false));
        if (lower.equals("enchant_total_quantity")) return raw(totalQuantity(true));
        if (lower.equals("material_total__default_quantity")) return raw(defaultQuantity(false));
        if (lower.equals("enchant_total__default_quantity")) return raw(defaultQuantity(true));

        // ---- the doors (no per-world gates exist — I-4)
        if (lower.equals("market_enabled")) return String.valueOf(service.tradingEnabled());
        if (lower.equals("economy_enabled")) return String.valueOf(service.tradingEnabled());
        if (lower.equals("market_enabled_worlds") || lower.equals("economy_enabled_worlds")) return worldNames();
        if (lower.equals("market_disabled_worlds") || lower.equals("economy_disabled_worlds")) return "";
        if (lower.startsWith("market_enabled_world_") || lower.startsWith("economy_enabled_world_")) {
            String world = params.substring(params.lastIndexOf('_') + 1);
            return String.valueOf(service.tradingEnabled() && Bukkit.getWorld(world) != null);
        }
        return null;
    }

    private double balance(OfflinePlayer player) {
        return service.displayedBalance(player.getUniqueId());
    }

    private String resolveItemKey(String typed) {
        String key = ItemKeys.keyOf(typed);
        if (VariantItems.create(key, 1) != null || ItemKeys.isModdedKey(key) || service.bookQuote(key) != null) return key;
        String aliased = aliases.resolveItemKey(typed);
        return aliased != null ? aliased : key;
    }

    private ItemStack handOf(OfflinePlayer player) {
        Player online = player == null ? null : player.getPlayer();
        if (online == null) return null;
        ItemStack hand = online.getInventory().getItemInMainHand();
        return hand == null || hand.getType().isAir() ? null : hand;
    }

    private String handTotal(OfflinePlayer player) {
        ItemStack hand = handOf(player);
        if (hand == null) return fmt(0);
        String key = VariantItems.keyOfItem(hand);
        Double unit = service.sellUnit(key);
        if (unit == null) return fmt(0);
        var rules = plugin.sellRules();
        if (SellInspector.refusalOf(hand, rules) != null) return fmt(0);
        return fmt(SellInspector.unitValue(hand, unit, rules) * hand.getAmount());
    }

    private String handMaterial(OfflinePlayer player) {
        ItemStack hand = handOf(player);
        return hand == null ? "" : VariantItems.keyOfItem(hand);
    }

    private String handEnchant(OfflinePlayer player) {
        ItemStack hand = handOf(player);
        if (hand == null) return fmt(0);
        double total = 0;
        for (var e : EnchantItems.allOf(hand).entrySet()) {
            Double unit = service.sellUnit(EnchantItems.bookKeyOf(e.getKey()));
            if (unit != null) total += unit * e.getValue();
        }
        return fmt(total);
    }

    /** Mean current/anchor ratio over one commodity class (1.0 when the book holds no anchors for it). */
    private double inflation(boolean enchants) {
        double sum = 0;
        int n = 0;
        if (enchants) {
            for (String key : service.knownEnchantKeys()) {
                Double anchor = service.store().referenceBasis(key);
                Double current = service.bookQuote(key);
                if (anchor == null || anchor <= 0 || current == null) continue;
                sum += current / anchor;
                n++;
            }
        } else {
            var snap = service.store().latest();
            if (snap == null) return 1.0;
            for (var e : snap.entries().entrySet()) {
                String key = e.getKey();
                if (MarketService.isEnchantKey(key) || MarketService.isXpKey(key)) continue;
                Double current = service.bookQuote(key);
                if (current == null || e.getValue().price() <= 0) continue;
                sum += current / e.getValue().price();
                n++;
            }
        }
        return n == 0 ? 1.0 : sum / n;
    }

    private double totalQuantity(boolean enchants) {
        double total = 0;
        if (enchants) {
            for (String key : service.knownEnchantKeys()) total += service.store().shadowQty(key);
        } else {
            for (String key : service.store().tradeableKeys()) {
                if (MarketService.isEnchantKey(key) || MarketService.isXpKey(key)) continue;
                total += service.store().shadowQty(key);
            }
        }
        return total;
    }

    private double defaultQuantity(boolean enchants) {
        if (enchants) return SharedMarketStore.REFERENCE_SEED_QTY * service.knownEnchantKeys().size();
        var snap = service.store().latest();
        if (snap == null) return 0;
        double total = 0;
        for (var e : snap.entries().entrySet()) {
            if (MarketService.isEnchantKey(e.getKey()) || MarketService.isXpKey(e.getKey())) continue;
            total += e.getValue().quantity();
        }
        return total;
    }

    private String worldNames() {
        List<String> names = new ArrayList<>();
        for (World w : Bukkit.getWorlds()) names.add(w.getName());
        return String.join(", ", names);
    }

    private static String fmt(double v) {
        return String.format(Locale.US, "%,.2f", v);
    }

    private static String raw(double v) {
        if (!Double.isFinite(v)) return "0";
        return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
    }

    private static Double parseDouble(String s) {
        try { return Double.parseDouble(s.trim()); }
        catch (RuntimeException e) { return null; }
    }

    private static Integer parseInt(String s) {
        try { return Integer.parseInt(s.trim()); }
        catch (RuntimeException e) { return null; }
    }
}
