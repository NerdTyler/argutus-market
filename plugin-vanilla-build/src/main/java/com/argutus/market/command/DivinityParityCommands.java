package com.argutus.market.command;

import com.argutus.market.ArgutusMarket;
import com.argutus.market.logic.AmountWords;
import com.argutus.market.logic.ItemKeys;
import com.argutus.market.logic.XpMath;
import com.argutus.market.service.MarketService;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The DivinityEconomy parity surface (SPEC §M5): Divinity's own
 * command names, aliases, and argument shapes, handled by the
 * same MarketService as /backupmarket — one implementation,
 * every door.
 *
 * COLLISION RULE: while DivinityEconomy is installed, ITS
 * registrations answer the bare names (it is the live economy);
 * these are the understudies — reachable namespaced
 * (/argutusmarket:buy) — and they take over the bare names the
 * moment Divinity is absent, so the takeover is invisible to
 * players. This plugin never fights Divinity for a live name.
 *
 * Argument shapes are Divinity's; item arguments are a superset
 * (Divinity material names for vanilla, full registry keys for
 * modded). The one deliberate divergence is the house two-step
 * confirm on trades — money safety, stated in the SPEC.
 */
public final class DivinityParityCommands implements CommandExecutor, TabCompleter {

    private final ArgutusMarket plugin;
    private final MarketService service;

    private record Pending(String action, String detail, long expiresAtMillis) {}
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();

    public DivinityParityCommands(ArgutusMarket plugin, MarketService service) {
        this.plugin = plugin;
        this.service = service;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String name = command.getName().toLowerCase(Locale.ROOT);
        boolean adminCmd = switch (name) { case "editbal", "setbal", "clearbal", "setvalue", "setstock" -> true; default -> false; };
        if (adminCmd) {
            if (!sender.hasPermission("argutusmarket.admin")) { sender.sendMessage("§cAdmin only."); return true; }
            return admin(sender, name, args);
        }
        if (!(sender instanceof Player p)) { sender.sendMessage("§cThat command is player-only."); return true; }
        switch (name) {
            case "balance" -> balance(p, args);
            case "sendcash" -> sendcash(p, args, label);
            case "listbalances" -> baltop(p, args);
            default -> {
                String gate = service.gateError(plugin.dayIndex());
                if (gate != null) { p.sendMessage(gate); return true; }
                switch (name) {
                    case "buy" -> buy(p, args, label);
                    case "sell" -> sell(p, args, label);
                    case "sellall" -> sellall(p, args, label);
                    case "handbuy" -> hand(p, args, label, true);
                    case "handsell" -> hand(p, args, label, false);
                    case "value" -> value(p, args, false);
                    case "handvalue" -> value(p, args, true);
                    case "information" -> information(p, args, false);
                    case "handinformation" -> information(p, args, true);
                    case "listitems" -> search(p, args);
                    case "xpbuy" -> xp(p, args, label, true);
                    case "xpsell" -> xp(p, args, label, false);
                    case "ebuy" -> ebuy(p, args, label);
                    case "esell" -> esell(p, args, label);
                    case "esellall" -> esellall(p, label);
                    case "evalue" -> evalue(p, args, label);
                    case "einfo" -> einfo(p, args, label);
                    case "ehandvalue" -> ehandvalue(p);
                    default -> p.sendMessage("§cUnknown market command.");
                }
            }
        }
        return true;
    }

    // ------------------------------------------------------------ money doors

    private void balance(Player p, String[] args) {
        if (args.length == 0) {
            p.sendMessage("§6Balance: §f" + fmt(service.displayedBalance(p.getUniqueId())));
            return;
        }
        OfflinePlayer target = Bukkit.getOfflinePlayer(args[0]);
        if (target == null || (!target.hasPlayedBefore() && !target.isOnline())) {
            p.sendMessage("§cNo such player: " + args[0]);
            return;
        }
        p.sendMessage("§6" + nameOf(target) + "'s balance: §f" + fmt(service.displayedBalance(target.getUniqueId())));
    }

    private void baltop(Player p, String[] args) {
        int page = args.length >= 1 ? parseInt(args[0], 1) : 1;
        List<Map.Entry<UUID, Double>> rows = new ArrayList<>();
        for (UUID id : service.store().allPlayerIds()) {
            double v = switch (service.state()) {
                case PROMOTED -> service.store().liveBalance(id);
                case OUTAGE -> service.store().ledgerBalance(id);
                default -> service.store().knownBalance(id);
            };
            if (v > 0) rows.add(Map.entry(id, v));
        }
        rows.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        if (rows.isEmpty()) { p.sendMessage("§eNo balances in the book yet."); return; }
        int pages = (rows.size() + 9) / 10;
        page = Math.max(1, Math.min(page, pages));
        p.sendMessage("§6=== Top balances (page " + page + "/" + pages + ") ===");
        for (int i = (page - 1) * 10; i < Math.min(rows.size(), page * 10); i++) {
            var e = rows.get(i);
            p.sendMessage("§7" + (i + 1) + ". §f" + nameOf(Bukkit.getOfflinePlayer(e.getKey())) + " §7— §f" + fmt(e.getValue()));
        }
        if (service.state() == MarketService.State.MIRRORING) {
            p.sendMessage("§7(from the market's balance book — the last sweep of Divinity balances)");
        }
    }

    private void sendcash(Player p, String[] args, String label) {
        if (args.length < 2) { p.sendMessage("§eUsage: /" + label + " <player> <amount>"); return; }
        if (!service.tradingEnabled()) { p.sendMessage("§c" + MarketService.TRADING_OFF_REFUSAL); return; }
        if (service.state() == MarketService.State.CLOSED) { p.sendMessage("§cThe market is closed — no economy is running."); return; }
        OfflinePlayer target = Bukkit.getOfflinePlayer(args[0]);
        if (target == null || (!target.hasPlayedBefore() && !target.isOnline())) { p.sendMessage("§cNo such player: " + args[0]); return; }
        double amount = parseDouble(args[1], -1);
        if (amount <= 0) { p.sendMessage("§cAmount must be a positive number."); return; }
        String detail = target.getUniqueId() + ":" + amount;
        if (!confirmArmed(p, "sendcash", detail)) {
            p.sendMessage("§ePay " + fmt(amount) + " to " + nameOf(target) + "? Run /" + label + " " + args[0] + " " + args[1] + " again to confirm.");
            return;
        }
        pending.remove(p.getUniqueId());
        var res = service.transfer(p.getUniqueId(), p.getName(), target.getUniqueId(), nameOf(target), amount, plugin.dayIndex(), System.currentTimeMillis());
        if (!res.ok()) { p.sendMessage("§c" + res.refusal()); return; }
        p.sendMessage("§aPaid " + fmt(amount) + " to " + nameOf(target) + ". Your balance: " + fmt(res.fromAfter()) + ".");
        Player online = target.getPlayer();
        if (online != null) online.sendMessage("§aYou received " + fmt(amount) + " from " + p.getName() + ".");
    }

    // ------------------------------------------------------------ trade doors

    private void buy(Player p, String[] args, String label) {
        if (args.length < 2) { p.sendMessage("§eUsage: /" + label + " <material> <amount>"); return; }
        String key = ItemKeys.keyOf(args[0]);
        int want = parseInt(args[1], -1);
        if (want <= 0) { p.sendMessage("§cAmount must be a positive number."); return; }
        doBuy(p, key, want, label, "/" + label + " " + args[0] + " " + want);
    }

    private void sell(Player p, String[] args, String label) {
        if (args.length < 2) { p.sendMessage("§eUsage: /" + label + " <material> <amount>"); return; }
        Material mat = Material.matchMaterial(ItemKeys.keyOf(args[0]));
        if (mat == null) { p.sendMessage("§cUnknown item: " + args[0]); return; }
        // §M19: max/all resolve against the held count; the echo keeps the typed
        // word so the confirm re-run re-judges against the held count at that moment.
        int want = AmountWords.parse(args[1], heldOf(p, mat));
        if (want <= 0) { p.sendMessage("§cAmount must be a positive number."); return; }
        doSell(p, mat, want, label, "/" + label + " " + args[0] + " " + args[1]);
    }

    private void hand(Player p, String[] args, String label, boolean buying) {
        ItemStack handItem = p.getInventory().getItemInMainHand();
        if (handItem == null || handItem.getType() == Material.AIR) { p.sendMessage("§cYour hand is empty."); return; }
        if (args.length < 1) { p.sendMessage("§eUsage: /" + label + " <amount>"); return; }
        if (buying) {
            // The buy side stays numeric-only (§M19): a buy-max semantic is the owner's call, not this port's.
            int want = parseInt(args[0], -1);
            if (want <= 0) { p.sendMessage("§cAmount must be a positive number."); return; }
            String key = ItemKeys.keyOf(handItem.getType().getKey().toString());
            doBuy(p, key, want, label, "/" + label + " " + want);
        } else {
            int want = AmountWords.parse(args[0], heldOf(p, handItem.getType()));
            if (want <= 0) { p.sendMessage("§cAmount must be a positive number."); return; }
            doSell(p, handItem.getType(), want, label, "/" + label + " " + args[0]);
        }
    }

    private void doBuy(Player p, String key, int want, String label, String echo) {
        String gate = service.itemGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        Material mat = Material.matchMaterial(key);
        if (mat == null) { p.sendMessage("§c" + key + " cannot be held as an item."); return; }
        var j = service.judgeBuy(p.getUniqueId(), key, want);
        if (!j.ok()) { p.sendMessage("§c" + j.refusal()); pending.remove(p.getUniqueId()); return; }
        if (!confirmArmed(p, "buy", key + ":" + j.qty())) {
            p.sendMessage("§eBuy " + j.qty() + "× " + key + " for " + fmt(j.total()) + (j.realMoney() ? "" : " backup credit") + "? Run " + echo + " again to confirm.");
            return;
        }
        pending.remove(p.getUniqueId());
        var out = service.executeBuy(p.getUniqueId(), p.getName(), key, want, plugin.dayIndex(), System.currentTimeMillis());
        if (!out.ok()) { p.sendMessage("§c" + out.refusal()); return; }
        var leftover = p.getInventory().addItem(new ItemStack(mat, out.qty()));
        leftover.values().forEach(it -> p.getWorld().dropItemNaturally(p.getLocation(), it));
        p.sendMessage("§aBought " + out.qty() + "× " + key + " for " + fmt(out.total()) + ". Balance: " + fmt(out.balanceAfter()) + ".");
    }

    private void doSell(Player p, Material mat, int want, String label, String echo) {
        String key = ItemKeys.keyOf(mat.getKey().toString());
        String gate = service.itemGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        int held = heldOf(p, mat);
        var j = service.judgeSell(p.getUniqueId(), key, want, held, plugin.dayIndex());
        if (!j.ok()) { p.sendMessage("§c" + j.refusal()); pending.remove(p.getUniqueId()); return; }
        if (!confirmArmed(p, "sell", key + ":" + j.qty())) {
            p.sendMessage("§eSell " + j.qty() + "× " + key + " for " + fmt(j.total()) + (j.realMoney() ? "" : " backup credit") + "? Run " + echo + " again to confirm.");
            return;
        }
        pending.remove(p.getUniqueId());
        if (!MarketCommands.consume(p.getInventory(), mat, j.qty())) { p.sendMessage("§cCould not take the items — sale cancelled."); return; }
        var out = service.executeSellMoney(p.getUniqueId(), p.getName(), key, j.qty(), plugin.dayIndex(), System.currentTimeMillis());
        if (!out.ok()) {
            p.getInventory().addItem(new ItemStack(mat, j.qty()));
            p.sendMessage("§c" + out.refusal());
            return;
        }
        p.sendMessage("§aSold " + out.qty() + "× " + key + " for " + fmt(out.total()) + ". Balance: " + fmt(out.balanceAfter()) + ".");
    }

    private void sellall(Player p, String[] args, String label) {
        if (!service.tradingEnabled()) { p.sendMessage("§c" + MarketService.TRADING_OFF_REFUSAL); return; }
        List<String> include = new ArrayList<>();
        List<String> exclude = new ArrayList<>();
        for (String a : args) {
            if (a.startsWith("!")) exclude.add(ItemKeys.keyOf(a.substring(1)));
            else include.add(ItemKeys.keyOf(a));
        }
        Map<Material, Integer> byMat = new LinkedHashMap<>();
        for (ItemStack it : p.getInventory().getContents()) {
            if (it != null && it.getType() != Material.AIR) byMat.merge(it.getType(), it.getAmount(), Integer::sum);
        }
        StringBuilder manifest = new StringBuilder();
        double total = 0;
        int lines = 0;
        for (var e : byMat.entrySet()) {
            String key = ItemKeys.keyOf(e.getKey().getKey().toString());
            if (MarketService.isXpKey(key)) continue;
            if (!include.isEmpty() && !include.contains(key)) continue;
            if (exclude.contains(key)) continue;
            if (!service.tradeableNow(key)) continue;
            var j = service.judgeSell(p.getUniqueId(), key, e.getValue(), e.getValue(), plugin.dayIndex());
            if (!j.ok() || j.qty() <= 0) continue;
            if (manifest.length() > 0) manifest.append(';');
            manifest.append(key).append('=').append(j.qty());
            total += j.total();
            lines++;
        }
        if (lines == 0) { p.sendMessage("§eNothing tradeable to sell."); return; }
        if (!confirmArmed(p, "sellall", manifest.toString())) {
            p.sendMessage("§eSell " + lines + " item type(s) for about " + fmt(total) + "? Run /" + label + (args.length == 0 ? "" : " " + String.join(" ", args)) + " again to confirm.");
            return;
        }
        pending.remove(p.getUniqueId());
        double earned = 0;
        int sold = 0;
        for (String part : manifest.toString().split(";")) {
            int eq = part.indexOf('=');
            String key = part.substring(0, eq);
            int qty = Integer.parseInt(part.substring(eq + 1));
            Material mat = Material.matchMaterial(key);
            if (mat == null) continue;
            if (!MarketCommands.consume(p.getInventory(), mat, qty)) continue;
            var out = service.executeSellMoney(p.getUniqueId(), p.getName(), key, qty, plugin.dayIndex(), System.currentTimeMillis());
            if (!out.ok()) {
                p.getInventory().addItem(new ItemStack(mat, qty));
                continue;
            }
            earned += out.total();
            sold++;
        }
        p.sendMessage("§aSold " + sold + " item type(s) for " + fmt(earned) + ". Balance: " + fmt(service.displayedBalance(p.getUniqueId())) + ".");
    }

    // ------------------------------------------------------------ quote doors

    private void information(Player p, String[] args, boolean hand) {
        String key;
        if (hand) {
            ItemStack it = p.getInventory().getItemInMainHand();
            if (it == null || it.getType() == Material.AIR) { p.sendMessage("§cYour hand is empty."); return; }
            key = ItemKeys.keyOf(it.getType().getKey().toString());
        } else {
            if (args.length < 1) { p.sendMessage("§eUsage: /information <material>"); return; }
            key = ItemKeys.keyOf(args[0]);
        }
        String gate = service.itemGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        Double quote = service.bookQuote(key);
        if (quote == null) { p.sendMessage("§cNo book price for " + key + "."); return; }
        p.sendMessage("§6" + key + "§e — book stock §f" + (long) Math.floor(service.store().shadowQty(key))
                + "§e, buy §f" + fmt(service.buyUnit(key)) + "§e, sell §f" + fmt(service.sellUnit(key)) + "§e.");
    }

    private void value(Player p, String[] args, boolean hand) {
        String key;
        int amount;
        if (hand) {
            ItemStack it = p.getInventory().getItemInMainHand();
            if (it == null || it.getType() == Material.AIR) { p.sendMessage("§cYour hand is empty."); return; }
            key = ItemKeys.keyOf(it.getType().getKey().toString());
            if (args.length < 1) { p.sendMessage("§eUsage: /handvalue <amount>"); return; }
            amount = parseInt(args[0], -1);
        } else {
            if (args.length < 2) { p.sendMessage("§eUsage: /value <material> <amount>"); return; }
            key = ItemKeys.keyOf(args[0]);
            amount = parseInt(args[1], -1);
        }
        if (amount <= 0) { p.sendMessage("§cAmount must be a positive number."); return; }
        String gate = service.itemGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        Double unit = service.sellUnit(key);
        if (unit == null) { p.sendMessage("§cNo book price for " + key + "."); return; }
        p.sendMessage("§6" + amount + "× " + key + "§e is worth §f" + fmt(unit * amount) + "§e at the book's sell price (" + fmt(unit) + " each).");
    }

    private void search(Player p, String[] args) {
        String needle = args.length >= 1 ? args[0].toUpperCase(Locale.ROOT) : "";
        String order = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "name";
        int page = args.length >= 3 ? parseInt(args[2], 1) : 1;
        List<String> keys = new ArrayList<>();
        for (String key : service.store().tradeableKeys()) {
            if (MarketService.isXpKey(key)) continue; // the XP key is internal — never an item surface (§M12)
            if (MarketService.isEnchantKey(key)) continue; // enchants have their own desk (§M15)
            if (!needle.isEmpty() && !key.toUpperCase(Locale.ROOT).contains(needle)) continue;
            if (service.bookQuote(key) == null) continue;
            keys.add(key);
        }
        switch (order) {
            case "price" -> keys.sort((a, b) -> Double.compare(service.bookQuote(b), service.bookQuote(a)));
            case "stock" -> keys.sort((a, b) -> Double.compare(service.store().shadowQty(b), service.store().shadowQty(a)));
            default -> keys.sort(String::compareTo);
        }
        if (keys.isEmpty()) { p.sendMessage("§eNo items match."); return; }
        int pages = (keys.size() + 9) / 10;
        page = Math.max(1, Math.min(page, pages));
        p.sendMessage("§6=== Items (page " + page + "/" + pages + ") ===");
        for (int i = (page - 1) * 10; i < Math.min(keys.size(), page * 10); i++) {
            String key = keys.get(i);
            p.sendMessage("§f" + key + " §7— buy §f" + fmt(service.buyUnit(key)) + "§7, sell §f" + fmt(service.sellUnit(key))
                    + "§7, stock §f" + (long) Math.floor(service.store().shadowQty(key)));
        }
    }

    // ------------------------------------------------------------ the XP market (§M12)

    private void xp(Player p, String[] args, String label, boolean buying) {
        if (!plugin.xpEnabled()) { p.sendMessage("§cThe XP market is disabled on this server."); return; }
        if (args.length < 1) { p.sendMessage("§eUsage: /" + label + " <amount>"); return; }
        // §M19: the sell side resolves max/all against the player's total XP; xpbuy stays numeric-only.
        int amount = buying ? parseInt(args[0], -1) : AmountWords.parse(args[0], xpOf(p));
        if (amount <= 0) { p.sendMessage("§cAmount must be a positive number."); return; }
        long now = System.currentTimeMillis();
        if (buying) {
            var j = service.judgeXpBuy(p.getUniqueId(), amount);
            if (!j.ok()) { p.sendMessage("§c" + j.refusal()); pending.remove(p.getUniqueId()); return; }
            if (!confirmArmed(p, "xpbuy", String.valueOf(j.qty()))) {
                p.sendMessage("§eBuy " + j.qty() + " XP for " + fmt(j.total()) + "? Run /" + label + " " + j.qty() + " again to confirm.");
                return;
            }
            pending.remove(p.getUniqueId());
            var out = service.executeXpBuy(p.getUniqueId(), p.getName(), amount, plugin.dayIndex(), now);
            if (!out.ok()) { p.sendMessage("§c" + out.refusal()); return; }
            setXp(p, xpOf(p) + out.qty());
            p.sendMessage("§aBought " + out.qty() + " XP for " + fmt(out.total()) + ". Balance: " + fmt(out.balanceAfter()) + ".");
        } else {
            int mine = xpOf(p);
            var j = service.judgeXpSell(p.getUniqueId(), amount, mine, plugin.dayIndex());
            if (!j.ok()) { p.sendMessage("§c" + j.refusal()); pending.remove(p.getUniqueId()); return; }
            if (!confirmArmed(p, "xpsell", String.valueOf(j.qty()))) {
                // The echo keeps the typed word (§M19): a keyword re-run re-judges against the XP held then.
                p.sendMessage("§eSell " + j.qty() + " XP for " + fmt(j.total()) + "? Run /" + label + " " + args[0] + " again to confirm.");
                return;
            }
            pending.remove(p.getUniqueId());
            setXp(p, mine - j.qty());
            var out = service.executeXpSellMoney(p.getUniqueId(), p.getName(), j.qty(), plugin.dayIndex(), now);
            if (!out.ok()) {
                setXp(p, mine); // the payment failed — the points go straight back (the items order)
                p.sendMessage("§c" + out.refusal());
                return;
            }
            p.sendMessage("§aSold " + out.qty() + " XP for " + fmt(out.total()) + ". Balance: " + fmt(out.balanceAfter()) + ".");
        }
    }

    /** A player's total XP points, from the vanilla curve (level + progress). Public: the GUI hub trades XP through the same helpers. */
    public static int xpOf(Player p) {
        int progress = (int) Math.round(p.getExp() * (double) XpMath.pointsToNext(p.getLevel()));
        return XpMath.totalPoints(p.getLevel(), progress);
    }

    public static void setXp(Player p, int totalPoints) {
        XpMath.LevelProgress lp = XpMath.fromTotal(Math.max(0, totalPoints));
        p.setLevel(lp.level());
        p.setExp(lp.pointsToNext() == 0 ? 0f : (float) lp.pointsIntoLevel() / (float) lp.pointsToNext());
        p.setTotalExperience(Math.max(0, totalPoints));
    }

    // ------------------------------------------------------------ the enchant market (§M15)

    /**
     * Divinity's enchant desk, on the held-item model: /ebuy adds
     * levels to the held item, /esell strips them for money,
     * /esellall strips everything, /evalue and /einfo quote,
     * /ehandvalue values the held item's enchants. Same
     * collision rule, same two-step confirm, same trading gate
     * (the service's judges enforce it) as every trade door.
     * While Divinity lives its own desk answers and this surface
     * is the understudy — enchantGateError carries that refusal.
     */

    private void ebuy(Player p, String[] args, String label) {
        if (args.length < 2) { p.sendMessage("§eUsage: /" + label + " <enchant> <levels>"); return; }
        int levels = parseInt(args[1], -1);
        if (levels <= 0) { p.sendMessage("§cLevels must be a positive number."); return; }
        org.bukkit.enchantments.Enchantment ench = EnchantItems.resolve(args[0]);
        if (ench == null) { p.sendMessage("§cUnknown enchant: " + args[0]); return; }
        String key = MarketService.enchantKeyOf(args[0]);
        ItemStack hand = heldItem(p);
        if (hand == null) return;
        String gate = service.enchantGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        var j = service.judgeEnchantBuy(p.getUniqueId(), key, levels, EnchantItems.levelOf(hand, ench), ench.getMaxLevel());
        if (!j.ok()) { p.sendMessage("§c" + j.refusal()); pending.remove(p.getUniqueId()); return; }
        if (!confirmArmed(p, "ebuy", key + ":" + j.qty())) {
            p.sendMessage("§eBuy " + j.qty() + " level(s) of " + MarketService.enchantPathOf(key) + " onto the held item for "
                    + fmt(j.total()) + (j.realMoney() ? "" : " backup credit") + "? Run /" + label + " " + args[0] + " " + j.qty() + " again to confirm.");
            return;
        }
        pending.remove(p.getUniqueId());
        ItemStack now = heldItem(p);
        if (now == null) return;
        int cur = EnchantItems.levelOf(now, ench);
        var out = service.executeEnchantBuy(p.getUniqueId(), p.getName(), key, levels, cur, ench.getMaxLevel(), plugin.dayIndex(), System.currentTimeMillis());
        if (!out.ok()) { p.sendMessage("§c" + out.refusal()); return; }
        EnchantItems.setLevel(now, ench, cur + out.qty());
        p.getInventory().setItemInMainHand(now);
        p.sendMessage("§aBought " + out.qty() + " level(s) of " + MarketService.enchantPathOf(key) + " for " + fmt(out.total()) + ". Balance: " + fmt(out.balanceAfter()) + ".");
    }

    private void esell(Player p, String[] args, String label) {
        if (args.length < 2) { p.sendMessage("§eUsage: /" + label + " <enchant> <levels>"); return; }
        org.bukkit.enchantments.Enchantment ench = EnchantItems.resolve(args[0]);
        if (ench == null) { p.sendMessage("§cUnknown enchant: " + args[0]); return; }
        String key = MarketService.enchantKeyOf(args[0]);
        ItemStack hand = heldItem(p);
        if (hand == null) return;
        // §M19: max/all resolve against the levels of this enchant the held item carries.
        int levels = AmountWords.parse(args[1], EnchantItems.levelOf(hand, ench));
        if (levels <= 0) { p.sendMessage("§cLevels must be a positive number."); return; }
        String gate = service.enchantGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        var j = service.judgeEnchantSell(p.getUniqueId(), key, levels, EnchantItems.levelOf(hand, ench), plugin.dayIndex());
        if (!j.ok()) { p.sendMessage("§c" + j.refusal()); pending.remove(p.getUniqueId()); return; }
        if (!confirmArmed(p, "esell", key + ":" + j.qty())) {
            p.sendMessage("§eSell " + j.qty() + " level(s) of " + MarketService.enchantPathOf(key) + " from the held item for "
                    + fmt(j.total()) + (j.realMoney() ? "" : " backup credit") + "? Run /" + label + " " + args[0] + " " + args[1] + " again to confirm.");
            return;
        }
        pending.remove(p.getUniqueId());
        ItemStack now = heldItem(p);
        if (now == null) return;
        int cur = EnchantItems.levelOf(now, ench);
        var j2 = service.judgeEnchantSell(p.getUniqueId(), key, j.qty(), cur, plugin.dayIndex());
        if (!j2.ok()) { p.sendMessage("§c" + j2.refusal()); return; }
        // Strip first, money second — on a failed payment the levels go straight back (the items order).
        EnchantItems.setLevel(now, ench, cur - j2.qty());
        p.getInventory().setItemInMainHand(now);
        var out = service.executeEnchantSellMoney(p.getUniqueId(), p.getName(), key, j2.qty(), plugin.dayIndex(), System.currentTimeMillis());
        if (!out.ok()) {
            EnchantItems.setLevel(now, ench, cur);
            p.getInventory().setItemInMainHand(now);
            p.sendMessage("§c" + out.refusal());
            return;
        }
        p.sendMessage("§aSold " + out.qty() + " level(s) of " + MarketService.enchantPathOf(key) + " for " + fmt(out.total()) + ". Balance: " + fmt(out.balanceAfter()) + ".");
    }

    private void esellall(Player p, String label) {
        if (!service.tradingEnabled()) { p.sendMessage("§c" + MarketService.TRADING_OFF_REFUSAL); return; }
        ItemStack hand = heldItem(p);
        if (hand == null) return;
        var all = EnchantItems.allOf(hand);
        if (all.isEmpty()) { p.sendMessage("§eThe held item carries no enchants."); return; }
        StringBuilder manifest = new StringBuilder();
        double total = 0;
        int lines = 0;
        for (var e : all.entrySet()) {
            String key = EnchantItems.bookKeyOf(e.getKey());
            if (service.enchantGateError(key) != null) continue;
            var j = service.judgeEnchantSell(p.getUniqueId(), key, e.getValue(), e.getValue(), plugin.dayIndex());
            if (!j.ok() || j.qty() <= 0) continue;
            if (manifest.length() > 0) manifest.append(';');
            manifest.append(key).append('=').append(j.qty());
            total += j.total();
            lines++;
        }
        if (lines == 0) { p.sendMessage("§eNothing strippable at the book right now."); return; }
        if (!confirmArmed(p, "esellall", manifest.toString())) {
            p.sendMessage("§eStrip " + lines + " enchant(s) from the held item for about " + fmt(total) + "? Run /" + label + " again to confirm.");
            return;
        }
        pending.remove(p.getUniqueId());
        double earned = 0;
        int done = 0;
        for (String part : manifest.toString().split(";")) {
            int eq = part.indexOf('=');
            String key = part.substring(0, eq);
            int qty = Integer.parseInt(part.substring(eq + 1));
            org.bukkit.enchantments.Enchantment ench = EnchantItems.resolve(key);
            ItemStack now = heldItem(p);
            if (ench == null || now == null) continue;
            int cur = EnchantItems.levelOf(now, ench);
            if (cur < qty) continue;
            EnchantItems.setLevel(now, ench, cur - qty);
            p.getInventory().setItemInMainHand(now);
            var out = service.executeEnchantSellMoney(p.getUniqueId(), p.getName(), key, qty, plugin.dayIndex(), System.currentTimeMillis());
            if (!out.ok()) {
                EnchantItems.setLevel(now, ench, cur);
                p.getInventory().setItemInMainHand(now);
                continue;
            }
            earned += out.total();
            done++;
        }
        p.sendMessage("§aStripped " + done + " enchant(s) for " + fmt(earned) + ". Balance: " + fmt(service.displayedBalance(p.getUniqueId())) + ".");
    }

    private void evalue(Player p, String[] args, String label) {
        if (args.length < 2) { p.sendMessage("§eUsage: /" + label + " <enchant> <levels>"); return; }
        int levels = parseInt(args[1], -1);
        if (levels <= 0) { p.sendMessage("§cLevels must be a positive number."); return; }
        String key = MarketService.enchantKeyOf(args[0]);
        String gate = service.enchantGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        Double unit = service.sellUnit(key);
        if (unit == null) { p.sendMessage("§cNo book price for " + key + "."); return; }
        p.sendMessage("§6" + levels + " level(s) of " + MarketService.enchantPathOf(key) + "§e is worth §f" + fmt(unit * levels)
                + "§e at the book's sell price (" + fmt(unit) + " per level).");
    }

    private void einfo(Player p, String[] args, String label) {
        if (args.length < 1) { p.sendMessage("§eUsage: /" + label + " <enchant>"); return; }
        String key = MarketService.enchantKeyOf(args[0]);
        String gate = service.enchantGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        Double quote = service.bookQuote(key);
        if (quote == null) { p.sendMessage("§cNo book price for " + key + "."); return; }
        p.sendMessage("§6" + MarketService.enchantPathOf(key) + "§e — book stock §f" + (long) Math.floor(service.store().shadowQty(key))
                + " levels§e, buy §f" + fmt(service.buyUnit(key)) + "§e, sell §f" + fmt(service.sellUnit(key)) + "§e per level.");
    }

    private void ehandvalue(Player p) {
        ItemStack hand = heldItem(p);
        if (hand == null) return;
        var all = EnchantItems.allOf(hand);
        if (all.isEmpty()) { p.sendMessage("§eThe held item carries no enchants."); return; }
        double total = 0;
        int valued = 0;
        for (var e : all.entrySet()) {
            String key = EnchantItems.bookKeyOf(e.getKey());
            if (service.enchantGateError(key) != null) continue;
            Double unit = service.sellUnit(key);
            if (unit == null) continue;
            double v = unit * e.getValue();
            p.sendMessage("§7" + MarketService.enchantPathOf(key) + " " + e.getValue() + " — §f" + fmt(v));
            total += v;
            valued++;
        }
        if (valued == 0) { p.sendMessage("§eNone of the held item's enchants trade at the book right now."); return; }
        p.sendMessage("§6Held enchants total: §f" + fmt(total) + "§6 at the book's sell prices.");
    }

    /** The main-hand item, or null (with the message sent) when the hand is empty. */
    private ItemStack heldItem(Player p) {
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand == null || hand.getType() == Material.AIR) { p.sendMessage("§cYour hand is empty."); return null; }
        return hand;
    }

    // ------------------------------------------------------------ admin

    private boolean admin(CommandSender sender, String name, String[] args) {
        switch (name) {
            case "setvalue" -> {
                if (args.length < 2) { sender.sendMessage("§eUsage: /setvalue <item> <price> (0 clears an override)"); return true; }
                String key = ItemKeys.keyOf(args[0]);
                double price = parseDouble(args[1], -1);
                if (price < 0) { sender.sendMessage("§cPrice must be a number (0 clears)."); return true; }
                service.adminSetValue(key, price, System.currentTimeMillis());
                sender.sendMessage(price > 0
                        ? "§a" + key + " re-anchored at " + fmt(price) + " in the book (the curve learns from there)."
                        : "§aPrice override for " + key + " cleared.");
                return true;
            }
            case "setstock" -> {
                if (args.length < 2) { sender.sendMessage("§eUsage: /setstock <item> <qty>"); return true; }
                String key = ItemKeys.keyOf(args[0]);
                int qty = parseInt(args[1], -1);
                if (qty < 0) { sender.sendMessage("§cQuantity must be 0 or more."); return true; }
                service.adminSetStock(key, qty, System.currentTimeMillis());
                sender.sendMessage("§aBook stock for " + key + " set to " + qty + ".");
                return true;
            }
            case "setbal", "editbal", "clearbal" -> {
                if (args.length < 1) { sender.sendMessage("§eUsage: /" + name + " <player>" + (name.equals("clearbal") ? "" : " <amount>")); return true; }
                String mode = service.adminBalanceMode();
                if (mode == null) {
                    sender.sendMessage("§cDivinityEconomy is live and owns balances — use its admin tools. Balance admin here applies in outage (ledger) and forever (promoted) modes.");
                    return true;
                }
                OfflinePlayer target = Bukkit.getOfflinePlayer(args[0]);
                if (target == null || (!target.hasPlayedBefore() && !target.isOnline())) { sender.sendMessage("§cNo such player: " + args[0]); return true; }
                double current = service.adminBalance(target.getUniqueId());
                double next = switch (name) {
                    case "clearbal" -> 0.0;
                    case "setbal" -> args.length >= 2 ? parseDouble(args[1], -1) : -1;
                    default -> current + (args.length >= 2 ? parseDouble(args[1], Double.NaN) : Double.NaN);
                };
                if (Double.isNaN(next) || next < 0) { sender.sendMessage("§cAmount must be a number that keeps the balance at 0 or more."); return true; }
                if (!(sender instanceof Player sp)) { sender.sendMessage("§cBalance admin is player-run (two-step confirm)."); return true; }
                String detail = name + ":" + target.getUniqueId() + ":" + next;
                if (!confirmArmed(sp, "adminbal", detail)) {
                    sender.sendMessage("§eSet " + nameOf(target) + "'s " + mode + " balance from " + fmt(current) + " to " + fmt(next) + "? Run the command again to confirm.");
                    return true;
                }
                pending.remove(sp.getUniqueId());
                boolean ok = service.adminSetBalance(target.getUniqueId(), next, System.currentTimeMillis());
                sender.sendMessage(ok ? "§a" + nameOf(target) + "'s " + mode + " balance is now " + fmt(next) + "." : "§cThe act failed.");
                return true;
            }
            default -> { return true; }
        }
    }

    // ------------------------------------------------------------ plumbing

    private boolean confirmArmed(Player p, String action, String detail) {
        Pending prev = pending.get(p.getUniqueId());
        long now = System.currentTimeMillis();
        if (prev != null && prev.expiresAtMillis() > now && prev.action().equals(action) && prev.detail().equals(detail)) return true;
        pending.put(p.getUniqueId(), new Pending(action, detail, now + 30_000));
        return false;
    }

    private static int heldOf(Player p, Material mat) {
        int held = 0;
        for (ItemStack it : p.getInventory().getContents()) if (it != null && it.getType() == mat) held += it.getAmount();
        return held;
    }

    private static String nameOf(OfflinePlayer p) {
        String n = p.getName();
        return n == null ? p.getUniqueId().toString() : n;
    }

    private static int parseInt(String s, int fallback) {
        try { return Integer.parseInt(s.trim()); } catch (RuntimeException e) { return fallback; }
    }

    private static double parseDouble(String s, double fallback) {
        try { return Double.parseDouble(s.trim()); } catch (RuntimeException e) { return fallback; }
    }

    private static String fmt(double v) { return String.valueOf(Math.round(v * 100.0) / 100.0); }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        String name = command.getName().toLowerCase(Locale.ROOT);
        if (args.length == 1) {
            switch (name) {
                case "buy", "sell", "value", "information", "setvalue", "setstock" -> {
                    boolean mirroring = service.state() == MarketService.State.MIRRORING;
                    String pre = args[0].toUpperCase(Locale.ROOT);
                    for (String key : service.store().tradeableKeys()) {
                        if (MarketService.isXpKey(key)) continue;
                        if (MarketService.isEnchantKey(key)) continue;
                        if (mirroring && !ItemKeys.isModdedKey(key) && name.equals("buy")) continue;
                        if (key.toUpperCase(Locale.ROOT).startsWith(pre)) out.add(key);
                    }
                }
                case "sellall" -> {
                    String pre = args[0].toUpperCase(Locale.ROOT);
                    for (String key : service.store().tradeableKeys()) {
                        if (MarketService.isXpKey(key)) continue;
                        if (MarketService.isEnchantKey(key)) continue;
                        if (key.toUpperCase(Locale.ROOT).startsWith(pre)) { out.add(key); out.add("!" + key); }
                    }
                }
                case "ebuy", "esell", "evalue", "einfo" -> {
                    String pre = args[0].toLowerCase(Locale.ROOT);
                    for (String key : service.knownEnchantKeys()) {
                        String path = MarketService.enchantPathOf(key);
                        if (path.startsWith(pre)) out.add(path);
                    }
                }
                case "balance", "sendcash", "setbal", "editbal", "clearbal" -> {
                    for (Player online : Bukkit.getOnlinePlayers()) {
                        if (online.getName().toLowerCase(Locale.ROOT).startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(online.getName());
                    }
                }
                case "listitems" -> {
                    for (String key : service.store().tradeableKeys()) {
                        if (MarketService.isXpKey(key)) continue;
                        if (MarketService.isEnchantKey(key)) continue;
                        if (key.toUpperCase(Locale.ROOT).startsWith(args[0].toUpperCase(Locale.ROOT))) out.add(key);
                    }
                }
                default -> {}
            }
        } else if (args.length == 2 && name.equals("listitems")) {
            for (String o : List.of("name", "price", "stock")) if (o.startsWith(args[1].toLowerCase(Locale.ROOT))) out.add(o);
        }
        return out;
    }
}
