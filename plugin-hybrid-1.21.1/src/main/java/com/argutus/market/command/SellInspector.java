package com.argutus.market.command;

import com.argutus.market.logic.DurabilityMath;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.function.Predicate;

/**
 * The sell-side item rules (§M20, 0.4.0 — GAP-22), shared by
 * every sell door (the parity commands, /backupmarket, the
 * GUI hub): Divinity's live config governs material sells —
 *
 *   Item Damage Scaling: true   — a damaged item sells
 *     pro-rata to its remaining durability;
 *   Ignore Named Items: true    — a named or lored item is
 *     REFUSED on a material sell ("… is named or lored.");
 *   enchanted items are refused too ("… is enchanted.") —
 *     their value belongs to the enchant desk, and eating
 *     them at the plain material price destroys it.
 *
 * The three switches are config (sell-rules.*), defaulting
 * to Divinity's live values. Valuation and consumption walk
 * the inventory in the SAME order, so the units a judge
 * valued are the units the execute consumes.
 */
public final class SellInspector {

    private SellInspector() {}

    /** The operator's sell rules (config sell-rules.* — Divinity's live values are the defaults). */
    public record Rules(boolean damageScaling, boolean ignoreNamed, boolean refuseEnchanted) {
        public static Rules divinityLive() { return new Rules(true, true, true); }
    }

    /**
     * The outcome of valuing an inventory against one flat
     * unit price: the eligible units and their total value
     * (durability fractions applied), plus the refused count
     * and the first refusal's text when everything refused.
     */
    public record Valuation(int eligibleQty, double totalValue, int refusedQty, String firstRefusal) {}

    /** The refusal text for one stack under the rules, or null when the stack may sell. Divinity's locale shapes: "%s is enchanted." / "%s is named or lored." */
    public static String refusalOf(ItemStack stack, Rules rules) {
        if (stack == null || stack.getType() == Material.AIR) return null;
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) return null;
        String name = stack.getType().name();
        if (rules.refuseEnchanted() && EnchantItems.hasAnyEnchant(meta)) return name + " is enchanted.";
        if (rules.ignoreNamed() && (meta.hasDisplayName() || meta.hasLore())) return name + " is named or lored.";
        return null;
    }

    /** One unit's value from one stack: the flat unit scaled by the stack's remaining durability (when the rule is on). */
    public static double unitValue(ItemStack stack, double flatUnit, Rules rules) {
        if (!rules.damageScaling()) return flatUnit;
        ItemMeta meta = stack.getItemMeta();
        int damage = meta instanceof Damageable d ? d.getDamage() : 0;
        return DurabilityMath.scaledUnit(flatUnit, damage, stack.getType().getMaxDurability(), true);
    }

    /**
     * Value up to {@code limit} eligible units matching
     * {@code match}, in inventory order. Refused matching
     * stacks are counted in full (the caller's "skipped"
     * report), never valued, never consumed.
     */
    public static Valuation valuate(Inventory inv, Predicate<ItemStack> match, double flatUnit, Rules rules, int limit) {
        int eligible = 0;
        int refused = 0;
        double total = 0;
        String firstRefusal = null;
        for (ItemStack it : inv.getContents()) {
            if (it == null || it.getType() == Material.AIR || !match.test(it)) continue;
            String refusal = refusalOf(it, rules);
            if (refusal != null) {
                refused += it.getAmount();
                if (firstRefusal == null) firstRefusal = refusal;
                continue;
            }
            int take = Math.min(it.getAmount(), Math.max(0, limit - eligible));
            if (take > 0) {
                total += unitValue(it, flatUnit, rules) * take;
                eligible += take;
            }
        }
        return new Valuation(eligible, total, refused, firstRefusal);
    }

    /** The total eligible held count matching (no limit): what a max/all amount resolves against. */
    public static int eligibleHeld(Inventory inv, Predicate<ItemStack> match, Rules rules) {
        return valuate(inv, match, 0, rules, Integer.MAX_VALUE).eligibleQty();
    }

    /**
     * Take exactly {@code qty} eligible units matching, in
     * the same inventory order valuate() walked; false
     * (nothing taken) when fewer eligible units are held.
     * Refused stacks are never touched.
     */
    public static boolean consumeValued(Inventory inv, Predicate<ItemStack> match, int qty, Rules rules) {
        int held = 0;
        for (ItemStack it : inv.getContents()) {
            if (it != null && it.getType() != Material.AIR && match.test(it) && refusalOf(it, rules) == null) held += it.getAmount();
        }
        if (held < qty) return false;
        int left = qty;
        ItemStack[] contents = inv.getContents();
        for (int i = 0; i < contents.length && left > 0; i++) {
            ItemStack it = contents[i];
            if (it == null || it.getType() == Material.AIR || !match.test(it) || refusalOf(it, rules) != null) continue;
            int take = Math.min(left, it.getAmount());
            it.setAmount(it.getAmount() - take);
            left -= take;
            if (it.getAmount() <= 0) contents[i] = null;
        }
        inv.setContents(contents);
        return left == 0;
    }
}
