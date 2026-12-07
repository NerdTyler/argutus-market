package com.argutus.market.command;

import com.argutus.market.service.MarketService;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The held-item half of the enchant market (§M15): resolving an
 * enchant reference onto this platform's registry, and reading /
 * writing enchant levels on an item — enchanted books carry
 * theirs in stored enchants, everything else in direct enchants.
 * All money/book judgement stays in MarketService; this class
 * only touches the item.
 */
public final class EnchantItems {

    private EnchantItems() {}

    /**
     * Divinity's enchant shorthand table (§M20 — GAP-21):
     * lower-case typed alias → registry name. The host installs
     * it at enable (Divinity's live enchantAliases.yml when
     * present, else the bundled copy); resolve() consults it
     * after the direct name fails, so {@code effic} and
     * {@code aquaaffin} resolve as Divinity resolved them.
     */
    private static volatile Map<String, String> aliasTable = Map.of();

    public static void setAliasTable(Map<String, String> aliases) {
        aliasTable = aliases == null ? Map.of() : Map.copyOf(aliases);
    }

    /**
     * Resolve any enchant reference — a bare name ("sharpness"),
     * a namespaced key ("minecraft:sharpness", "somemod:rage"),
     * a book key ("enchant:sharpness"), or a Divinity shorthand
     * alias ("effic") — to the platform's enchantment, or null
     * when this server has no such enchant.
     */
    public static Enchantment resolve(String ref) {
        Enchantment direct = resolveDirect(ref);
        if (direct != null) return direct;
        if (ref == null) return null;
        String aliased = aliasTable.get(ref.trim().toLowerCase(Locale.ROOT));
        return aliased == null ? null : resolveDirect(aliased);
    }

    private static Enchantment resolveDirect(String ref) {
        if (ref == null) return null;
        String t = ref.trim().toLowerCase(Locale.ROOT);
        if (t.startsWith(MarketService.ENCHANT_PREFIX)) t = t.substring(MarketService.ENCHANT_PREFIX.length());
        if (t.isEmpty()) return null;
        NamespacedKey key = t.contains(":") ? NamespacedKey.fromString(t) : NamespacedKey.minecraft(t);
        if (key == null) return null;
        return RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT).get(key);
    }

    /** Whether an item's meta carries any enchantment at all (stored enchants for books) — the material-sell refusal check (§M20). */
    public static boolean hasAnyEnchant(ItemMeta meta) {
        if (meta == null) return false;
        if (meta instanceof EnchantmentStorageMeta stored) return stored.hasStoredEnchants();
        return meta.hasEnchants();
    }

    /** The book key of a platform enchantment (the minecraft: namespace folds into the bare path). */
    public static String bookKeyOf(Enchantment ench) {
        NamespacedKey k = ench.getKey();
        return MarketService.ENCHANT_PREFIX
                + (NamespacedKey.MINECRAFT.equals(k.getNamespace()) ? k.getKey() : k.toString());
    }

    /** The level of one enchant on an item (0 when absent, or the item carries no meta). */
    public static int levelOf(ItemStack item, Enchantment ench) {
        if (item == null || ench == null) return 0;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return 0;
        if (meta instanceof EnchantmentStorageMeta stored) return stored.getStoredEnchantLevel(ench);
        return meta.getEnchantLevel(ench);
    }

    /**
     * Set one enchant's level on an item (0 removes it). Level
     * restrictions are ignored — the market's judge has already
     * bounded the level against the enchant's max; this is a
     * market, not an enchanting table.
     */
    public static void setLevel(ItemStack item, Enchantment ench, int level) {
        if (item == null || ench == null) return;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return;
        if (meta instanceof EnchantmentStorageMeta stored) {
            if (level <= 0) stored.removeStoredEnchant(ench);
            else stored.addStoredEnchant(ench, level, true);
        } else {
            if (level <= 0) meta.removeEnchant(ench);
            else meta.addEnchant(ench, level, true);
        }
        item.setItemMeta(meta);
    }

    /** Every enchant on an item, in the item's own order (stored enchants for books). */
    public static Map<Enchantment, Integer> allOf(ItemStack item) {
        Map<Enchantment, Integer> out = new LinkedHashMap<>();
        if (item == null || item.getType() == Material.AIR) return out;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return out;
        if (meta instanceof EnchantmentStorageMeta stored) out.putAll(stored.getStoredEnchants());
        else out.putAll(meta.getEnchants());
        return out;
    }
}
