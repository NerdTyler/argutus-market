package com.argutus.market.command;

import com.argutus.market.logic.ItemKeys;
import com.argutus.market.logic.VariantTokens;
import org.bukkit.Material;
import org.bukkit.block.BlockState;
import org.bukkit.block.CreatureSpawner;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.potion.PotionType;

/**
 * The physical half of the variant tokens (§M20, 0.4.0 —
 * GAP-19 / GAP-20): Divinity prices potion variants and
 * entity spawners as their own book tokens, so the market
 * must read a held item's token, count and make room by
 * token, and MATERIALIZE a token on a buy.
 *
 * The rule: an item carrying variant data trades AS its
 * variant — a poison potion is POISON_POTION, never the
 * base POTION — and an item carrying none trades as its
 * plain material. A variant the book doesn't price refuses
 * at the quote, exactly as Divinity's ALLOWED=false did;
 * it never silently falls back to the base price.
 */
public final class VariantItems {

    private VariantItems() {}

    /** The book key one physical stack trades under: its variant token when it carries variant data, else its material key. */
    public static String keyOfItem(ItemStack stack) {
        if (stack == null || stack.getType() == Material.AIR) return "";
        Material mat = stack.getType();
        ItemMeta meta = stack.getItemMeta();
        if (meta instanceof PotionMeta potion && potion.getBasePotionType() != null) {
            return VariantTokens.potionToken(potion.getBasePotionType().name(), mat.name());
        }
        if (mat == Material.SPAWNER && meta instanceof BlockStateMeta bsm) {
            BlockState state = bsm.getBlockState();
            if (state instanceof CreatureSpawner spawner && spawner.getSpawnedType() != null) {
                return VariantTokens.spawnerToken(spawner.getSpawnedType().name());
            }
        }
        return ItemKeys.keyOf(mat.getKey().toString());
    }

    /**
     * Materialize {@code qty} of a book key: a variant token
     * becomes its physical variant (the potion type set, the
     * spawner type set), a plain key its material stack.
     * Null when the key cannot exist as an item on this
     * platform (an unknown token type, a modded key on a
     * server without the mod) — the buy doors refuse there,
     * as they always have for unholdable keys.
     */
    public static ItemStack create(String key, int qty) {
        if (key == null || qty <= 0) return null;
        var potion = VariantTokens.parsePotionToken(key);
        if (potion != null) {
            try {
                PotionType type = PotionType.valueOf(potion.potionType());
                Material mat = Material.valueOf(potion.material());
                ItemStack stack = new ItemStack(mat, qty);
                ItemMeta meta = stack.getItemMeta();
                if (meta instanceof PotionMeta pm) {
                    pm.setBasePotionType(type);
                    stack.setItemMeta(pm);
                }
                return stack;
            } catch (IllegalArgumentException notOnThisPlatform) {
                return null;
            }
        }
        String entity = VariantTokens.spawnerEntity(key);
        if (entity != null) {
            try {
                EntityType type = EntityType.valueOf(entity);
                ItemStack stack = new ItemStack(Material.SPAWNER, qty);
                ItemMeta meta = stack.getItemMeta();
                if (meta instanceof BlockStateMeta bsm) {
                    BlockState state = bsm.getBlockState();
                    if (state instanceof CreatureSpawner spawner) {
                        spawner.setSpawnedType(type);
                        bsm.setBlockState(state);
                        stack.setItemMeta(bsm);
                    }
                }
                return stack;
            } catch (IllegalArgumentException notOnThisPlatform) {
                return null;
            }
        }
        Material mat = Material.matchMaterial(key);
        return mat == null ? null : new ItemStack(mat, qty);
    }

    /** How many units of one book key an inventory holds (variant-aware: stacks count under their own token). */
    public static int countKey(Inventory inv, String key) {
        int held = 0;
        for (ItemStack it : inv.getContents()) {
            if (it != null && it.getType() != Material.AIR && keyOfItem(it).equals(key)) held += it.getAmount();
        }
        return held;
    }

    /**
     * Divinity's getAvailableSpace (§M20 — GAP-2): the free
     * inventory space FOR one key — empty slots count a full
     * stack of it, half-full stacks of the same key count
     * their remainder, everything else counts nothing.
     */
    public static int freeSpaceFor(Inventory inv, String key) {
        ItemStack probe = create(key, 1);
        if (probe == null) return 0;
        int max = probe.getMaxStackSize();
        int space = 0;
        for (ItemStack it : inv.getStorageContents()) {
            if (it == null || it.getType() == Material.AIR) { space += max; continue; }
            if (keyOfItem(it).equals(key)) space += Math.max(0, max - it.getAmount());
        }
        return space;
    }
}
