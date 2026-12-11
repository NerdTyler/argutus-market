package com.argutus.market.command;

import com.argutus.market.ArgutusMarket;
import com.argutus.market.logic.AmountWords;
import com.argutus.market.logic.HelpIndex;
import com.argutus.market.logic.ItemAliases;
import com.argutus.market.logic.ItemKeys;
import com.argutus.market.logic.ItemResolve;
import com.argutus.market.logic.SearchOrder;
import com.argutus.market.logic.SellAllList;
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
    private ItemAliases aliases;

    private record Pending(String action, String detail, long expiresAtMillis) {}
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();

    public DivinityParityCommands(ArgutusMarket plugin, MarketService service) {
        this(plugin, service, ItemAliases.empty());
    }

    public DivinityParityCommands(ArgutusMarket plugin, MarketService service, ItemAliases aliases) {
        this.plugin = plugin;
        this.service = service;
        this.aliases = aliases == null ? ItemAliases.empty() : aliases;
    }

    /** Re-point the alias table (§M20): the Divinity import reloads it from Divinity's live files. */
    public void setItemAliases(ItemAliases aliases) { this.aliases = aliases == null ? ItemAliases.empty() : aliases; }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String name = command.getName().toLowerCase(Locale.ROOT);
        boolean adminCmd = switch (name) {
            case "editbal", "setbal", "clearbal", "setvalue", "setstock",
                 "esetvalue", "esetstock", "banitem", "banenchant", "reload", "save" -> true;
            default -> false;
        };
        if (adminCmd) {
            if (!sender.hasPermission("argutusmarket.admin")) { sender.sendMessage("§cAdmin only."); return true; }
            return admin(sender, name, args);
        }
        // /ping answers anyone, in every state (GAP-16): Divinity's PING_PingResponse.
        if (name.equals("ping")) { sender.sendMessage("Pong!"); return true; }
        if (!(sender instanceof Player p)) { sender.sendMessage("§cThat command is player-only."); return true; }
        switch (name) {
            case "balance" -> balance(p, args);
            case "sendcash" -> sendcash(p, args, label);
            case "listbalances" -> baltop(p, args);
            case "ehelp" -> ehelp(p, args);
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
        // §M20 (C-1): Divinity dresses the list with the server total and the
        // reader's own position; Argutus showed the bare page.
        double serverTotal = rows.stream().mapToDouble(Map.Entry::getValue).sum();
        p.sendMessage("§7Server total: §f" + fmt(serverTotal) + "§7 across " + rows.size() + " account(s).");
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).getKey().equals(p.getUniqueId())) {
                p.sendMessage("§7Your position: §f#" + (i + 1) + " §7— §f" + fmt(rows.get(i).getValue()));
                break;
            }
        }
        if (service.state() == MarketService.State.MIRRORING) {
            p.sendMessage("§7(from the market's balance book — the last sweep of Divinity balances)");
        }
    }

    /** /ehelp (GAP-17): Divinity's help browser — pages of the command listing, one command's entry, or a term search. */
    private void ehelp(Player p, String[] args) {
        var entries = HelpIndex.entries();
        if (args.length == 0) { helpPage(p, entries, 1, "Argutus Market — help"); return; }
        Integer pageArg = tryInt(args[0]);
        if (pageArg != null && args.length == 1) { helpPage(p, entries, pageArg, "Argutus Market — help"); return; }
        if (args.length == 1) {
            var entry = HelpIndex.find(entries, args[0]);
            if (entry != null) { helpEntry(p, entry); return; }
            var found = HelpIndex.search(entries, args[0]);
            if (found.isEmpty()) { p.sendMessage("§eNo help matches '" + args[0] + "'. /ehelp lists every command."); return; }
            helpPage(p, found, 1, "Help matching '" + args[0] + "'");
            return;
        }
        // /ehelp <term> <page>
        var found = HelpIndex.search(entries, args[0]);
        Integer pg = tryInt(args[1]);
        if (found.isEmpty()) { p.sendMessage("§eNo help matches '" + args[0] + "'."); return; }
        helpPage(p, found, pg == null ? 1 : pg, "Help matching '" + args[0] + "'");
    }

    private void helpPage(Player p, List<HelpIndex.Entry> entries, int page, String title) {
        int pages = HelpIndex.pageCount(entries.size());
        int pg = Math.max(1, Math.min(page, pages));
        p.sendMessage("§6=== " + title + " (page " + pg + "/" + pages + ") ===");
        for (var e : HelpIndex.page(entries, pg)) {
            p.sendMessage("§f" + e.usage() + "§7 — " + e.blurb());
        }
        p.sendMessage("§7/ehelp <command> for one command, /ehelp <page> to browse.");
    }

    private void helpEntry(Player p, HelpIndex.Entry e) {
        p.sendMessage("§6" + e.name() + "§e — " + e.blurb());
        p.sendMessage("§7Usage: §f" + e.usage());
        if (!e.aliases().isEmpty()) p.sendMessage("§7Aliases: §f" + String.join(", ", e.aliases()));
    }

    private static Integer tryInt(String s) {
        try { return Integer.parseInt(s.trim()); } catch (RuntimeException e) { return null; }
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
        if (args.length < 1) { p.sendMessage("§eUsage: /" + label + " <material> [amount|max]"); return; }
        String key = keyOrRefuse(p, args[0]);
        if (key == null) return;
        // §M20 (GAP-1/GAP-2): a missing amount defaults to 1, Divinity's way;
        // max fills the free inventory space for the item (its getAvailableSpace
        // semantic), then the judge's stock/balance/cap fences apply as always.
        // The echo keeps the typed word so a keyword re-run re-resolves.
        int want;
        String echoAmount;
        if (args.length < 2) { want = 1; echoAmount = "1"; }
        else if (AmountWords.isKeyword(args[1])) { want = VariantItems.freeSpaceFor(p.getInventory(), key); echoAmount = args[1]; }
        else { want = parseInt(args[1], -1); echoAmount = args[1]; }
        if (want <= 0) { p.sendMessage("§cAmount must be a positive number."); return; }
        doBuy(p, key, want, label, "/" + label + " " + args[0] + " " + echoAmount);
    }

    private void sell(Player p, String[] args, String label) {
        if (args.length < 1) { p.sendMessage("§eUsage: /" + label + " <material> [amount|max|all]"); return; }
        String key = keyOrRefuse(p, args[0]);
        if (key == null) return;
        if (VariantItems.create(key, 1) == null && !ItemKeys.isModdedKey(key)) { p.sendMessage("§cUnknown item: " + args[0]); return; }
        // §M20 (GAP-1): a missing amount defaults to 1. §M19: max/all resolve
        // against the held count — since 0.4.0 the ELIGIBLE held count (the
        // sell rules refuse named/enchanted stacks, and a keyword must never
        // promise units that cannot sell).
        String amountWord = args.length < 2 ? "1" : args[1];
        int want;
        if (AmountWords.isKeyword(amountWord)) {
            want = SellInspector.eligibleHeld(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(key), rules());
        } else {
            want = parseInt(amountWord, -1);
        }
        if (want <= 0) { p.sendMessage("§cAmount must be a positive number."); return; }
        doSell(p, key, want, label, "/" + label + " " + args[0] + " " + amountWord);
    }

    private void hand(Player p, String[] args, String label, boolean buying) {
        ItemStack handItem = p.getInventory().getItemInMainHand();
        if (handItem == null || handItem.getType() == Material.AIR) { p.sendMessage("§cYour hand is empty."); return; }
        String key = VariantItems.keyOfItem(handItem);
        // §M20 (GAP-1/GAP-2): bare hand doors default to 1; handbuy max fills
        // the free space for the hand item; handsell max/all take the eligible held.
        String amountWord = args.length < 1 ? "1" : args[0];
        if (buying) {
            int want = AmountWords.isKeyword(amountWord)
                    ? VariantItems.freeSpaceFor(p.getInventory(), key)
                    : parseInt(amountWord, -1);
            if (want <= 0) { p.sendMessage("§cAmount must be a positive number."); return; }
            doBuy(p, key, want, label, "/" + label + " " + amountWord);
        } else {
            int want = AmountWords.isKeyword(amountWord)
                    ? SellInspector.eligibleHeld(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(key), rules())
                    : parseInt(amountWord, -1);
            if (want <= 0) { p.sendMessage("§cAmount must be a positive number."); return; }
            doSell(p, key, want, label, "/" + label + " " + amountWord);
        }
    }

    private void doBuy(Player p, String key, int want, String label, String echo) {
        String gate = service.itemGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        if (VariantItems.create(key, 1) == null) { p.sendMessage("§c" + key + " cannot be held as an item."); return; }
        var tax = plugin.purchaseTaxAt(p); // §M24
        var j = service.judgeBuy(p.getUniqueId(), key, want, tax);
        if (!j.ok()) { p.sendMessage("§c" + j.refusal()); pending.remove(p.getUniqueId()); return; }
        if (!confirmArmed(p, "buy", key + ":" + j.qty())) {
            p.sendMessage("§eBuy " + j.qty() + "× " + key + " for " + fmt(j.total())
                    + (j.tax() > 0 ? " + " + fmt(j.tax()) + " market tax to " + j.taxFactionName() : "")
                    + (j.taxOwed() > 0 ? " (+ " + fmt(j.taxOwed()) + " market tax owed to " + j.taxFactionName()
                            + ", collected when real money returns)" : "")
                    + (j.realMoney() ? "" : " backup credit") + "? Run " + echo + " again to confirm.");
            return;
        }
        pending.remove(p.getUniqueId());
        var out = service.executeBuy(p.getUniqueId(), p.getName(), key, want, plugin.dayIndex(), System.currentTimeMillis(), tax);
        if (!out.ok()) { p.sendMessage("§c" + out.refusal()); return; }
        ItemStack delivery = VariantItems.create(key, out.qty());
        if (delivery != null) {
            var leftover = p.getInventory().addItem(delivery);
            leftover.values().forEach(it -> p.getWorld().dropItemNaturally(p.getLocation(), it));
        }
        p.sendMessage("§aBought " + out.qty() + "× " + key + " for " + fmt(out.total())
                + (out.tax() > 0 ? " + " + fmt(out.tax()) + " market tax to " + out.taxFactionName() : "")
                + (out.taxOwed() > 0 ? " (+ " + fmt(out.taxOwed()) + " market tax owed to " + out.taxFactionName()
                        + ", collected when real money returns)" : "")
                + (out.taxRefunded() ? " (market tax could not be collected — refunded)" : "")
                + ". Balance: " + fmt(out.balanceAfter()) + ".");
    }

    /**
     * The valued sell (§M20 — GAP-19/20/22): the units are
     * valued stack by stack under the sell rules (variant
     * tokens price as themselves; damaged units scale;
     * named/enchanted stacks refuse), judged by the priced
     * judge, consumed in the same inventory order they were
     * valued in, and paid at the consumed units' re-valued
     * total — the money that lands is the consumed items'
     * value, never a stale quote.
     */
    private void doSell(Player p, String key, int want, String label, String echo) {
        String gate = service.itemGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        Double unit = service.sellUnit(key);
        int rawHeld = VariantItems.countKey(p.getInventory(), key);
        if (unit == null || rawHeld <= 0) {
            // Let the flat judge speak its standing refusal (unpriced / you hold none).
            var j0 = service.judgeSell(p.getUniqueId(), key, want, rawHeld, plugin.dayIndex());
            if (!j0.ok()) { p.sendMessage("§c" + j0.refusal()); pending.remove(p.getUniqueId()); }
            return;
        }
        var rules = rules();
        var v = SellInspector.valuate(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(key), unit, rules, want);
        if (v.eligibleQty() <= 0) {
            if (v.firstRefusal() != null) p.sendMessage("§c" + v.firstRefusal());
            else p.sendMessage("§cYou hold no sellable " + key + ".");
            pending.remove(p.getUniqueId());
            return;
        }
        var j = service.judgeSellPriced(p.getUniqueId(), key, v.eligibleQty(), v.totalValue(), plugin.dayIndex());
        if (!j.ok()) { p.sendMessage("§c" + j.refusal()); pending.remove(p.getUniqueId()); return; }
        if (!confirmArmed(p, "sell", key + ":" + j.qty())) {
            p.sendMessage("§eSell " + j.qty() + "× " + key + " for " + fmt(j.total()) + (j.realMoney() ? "" : " backup credit") + "? Run " + echo + " again to confirm.");
            return;
        }
        pending.remove(p.getUniqueId());
        var v2 = SellInspector.valuate(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(key), unit, rules, j.qty());
        if (!SellInspector.consumeValued(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(key), j.qty(), rules)) {
            p.sendMessage("§cCould not take the items — sale cancelled.");
            return;
        }
        var out = service.executeSellPriced(p.getUniqueId(), p.getName(), key, j.qty(), v2.totalValue(), plugin.dayIndex(), System.currentTimeMillis());
        if (!out.ok()) {
            ItemStack back = VariantItems.create(key, j.qty());
            if (back != null) p.getInventory().addItem(back);
            p.sendMessage("§c" + out.refusal());
            return;
        }
        p.sendMessage("§aSold " + out.qty() + "× " + key + " for " + fmt(out.total()) + ". Balance: " + fmt(out.balanceAfter()) + ".");
    }

    private void sellall(Player p, String[] args, String label) {
        if (!service.tradingEnabled()) { p.sendMessage("§c" + MarketService.TRADING_OFF_REFUSAL); return; }
        // §M22: an AMBIGUOUS name in either list stops the sale cold,
        // naming the candidates — a bare path is never silently picked,
        // and in an exclusion list a silent miss would fail to protect
        // the item (GAP-7's lesson, one level up).
        String ambiguous = firstAmbiguousToken(args);
        if (ambiguous != null) { p.sendMessage("§c" + ambiguous); return; }
        // §M20 (GAP-7): the comma grammar — one list argument, a leading !
        // excludes the WHOLE list — parsed by logic/SellAllList, so
        // /sellall !dirt,stone protects dirt and stone. The space form and
        // per-item ! keep working (the parser holds both shapes).
        var parsed = SellAllList.parse(args, this::resolveItemKey);
        List<String> include = parsed.include();
        List<String> exclude = parsed.exclude();
        // Group by book key — variant-aware (§M20): a poison potion is its
        // token's line, not the base material's.
        Map<String, Integer> byKey = new LinkedHashMap<>();
        for (ItemStack it : p.getInventory().getContents()) {
            if (it != null && it.getType() != Material.AIR) byKey.merge(VariantItems.keyOfItem(it), it.getAmount(), Integer::sum);
        }
        var rules = rules();
        StringBuilder manifest = new StringBuilder();
        double total = 0;
        int lines = 0;
        int skippedRefused = 0;
        for (var e : byKey.entrySet()) {
            String key = e.getKey();
            if (MarketService.isXpKey(key) || MarketService.isEnchantKey(key)) continue;
            if (!include.isEmpty() && !include.contains(key)) continue;
            if (exclude.contains(key)) continue;
            if (!service.tradeableNow(key)) continue;
            Double unit = service.sellUnit(key);
            if (unit == null) continue;
            var v = SellInspector.valuate(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(key), unit, rules, e.getValue());
            skippedRefused += v.refusedQty();
            if (v.eligibleQty() <= 0) continue;
            var j = service.judgeSellPriced(p.getUniqueId(), key, v.eligibleQty(), v.totalValue(), plugin.dayIndex());
            if (!j.ok() || j.qty() <= 0) continue;
            if (manifest.length() > 0) manifest.append(';');
            manifest.append(key).append('=').append(j.qty());
            total += j.total();
            lines++;
        }
        if (lines == 0) {
            p.sendMessage("§eNothing tradeable to sell."
                    + (skippedRefused > 0 ? " (§f" + skippedRefused + "§e named/enchanted item(s) don't sell as material.)" : ""));
            return;
        }
        if (!confirmArmed(p, "sellall", manifest.toString())) {
            p.sendMessage("§eSell " + lines + " item type(s) for about " + fmt(total) + "? Run /" + label + (args.length == 0 ? "" : " " + String.join(" ", args)) + " again to confirm."
                    + (skippedRefused > 0 ? " §7(" + skippedRefused + " named/enchanted item(s) stay — they don't sell as material.)" : ""));
            return;
        }
        pending.remove(p.getUniqueId());
        double earned = 0;
        int sold = 0;
        for (String part : manifest.toString().split(";")) {
            int eq = part.indexOf('=');
            String key = part.substring(0, eq);
            int qty = Integer.parseInt(part.substring(eq + 1));
            Double unit = service.sellUnit(key);
            if (unit == null) continue;
            var v2 = SellInspector.valuate(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(key), unit, rules, qty);
            if (!SellInspector.consumeValued(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(key), qty, rules)) continue;
            var out = service.executeSellPriced(p.getUniqueId(), p.getName(), key, qty, v2.totalValue(), plugin.dayIndex(), System.currentTimeMillis());
            if (!out.ok()) {
                ItemStack back = VariantItems.create(key, qty);
                if (back != null) p.getInventory().addItem(back);
                continue;
            }
            earned += out.total();
            sold++;
        }
        p.sendMessage("§aSold " + sold + " item type(s) for " + fmt(earned) + ". Balance: " + fmt(service.displayedBalance(p.getUniqueId())) + "."
                + (skippedRefused > 0 ? " §7Skipped " + skippedRefused + " named/enchanted item(s)." : ""));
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
            key = keyOrRefuse(p, args[0]);
            if (key == null) return;
        }
        String gate = service.itemGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        Double quote = service.bookQuote(key);
        if (quote == null) { p.sendMessage("§cNo book price for " + key + "."); return; }
        p.sendMessage("§6" + key + "§e — book stock §f" + (long) Math.floor(service.store().shadowQty(key))
                + "§e, buy §f" + fmt(service.buyUnit(key)) + "§e, sell §f" + fmt(service.sellUnit(key)) + "§e.");
        String taxNotice = plugin.purchaseTaxNotice(p); // §M24
        if (taxNotice != null) p.sendMessage("§7" + taxNotice);
    }

    private void value(Player p, String[] args, boolean hand) {
        String key;
        int amount;
        if (hand) {
            ItemStack it = p.getInventory().getItemInMainHand();
            if (it == null || it.getType() == Material.AIR) { p.sendMessage("§cYour hand is empty."); return; }
            key = VariantItems.keyOfItem(it);
            // §M20 (GAP-3): bare /handvalue and /handvalue max value the whole
            // held stack, Divinity's HandValue flag — not 1, not an error.
            if (args.length < 1 || AmountWords.isKeyword(args[0])) amount = it.getAmount();
            else amount = parseInt(args[0], -1);
        } else {
            if (args.length < 1) { p.sendMessage("§eUsage: /value <material> [amount]"); return; }
            key = keyOrRefuse(p, args[0]);
            if (key == null) return;
            // §M20 (GAP-4): a missing amount defaults to 1.
            amount = args.length < 2 ? 1 : parseInt(args[1], -1);
        }
        if (amount <= 0) { p.sendMessage("§cAmount must be a positive number."); return; }
        String gate = service.itemGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        Double sell = service.sellUnit(key);
        if (sell == null) { p.sendMessage("§cNo book price for " + key + "."); return; }
        Double buy = service.buyUnit(key);
        // §M20 (C-2): Divinity prints BOTH values; Argutus showed sell only.
        p.sendMessage("§6" + amount + "× " + key + "§e — sell value §f" + fmt(sell * amount) + "§e (" + fmt(sell) + " each)"
                + (buy == null ? "" : "§e, buy value §f" + fmt(buy * amount) + "§e (" + fmt(buy) + " each)") + "§e.");
        String taxNotice = plugin.purchaseTaxNotice(p); // §M24: buy value is pre-tax; say so where a fee applies
        if (taxNotice != null) p.sendMessage("§7" + taxNotice);
    }

    private void search(Player p, String[] args) {
        String needle = args.length >= 1 ? args[0].toUpperCase(Locale.ROOT) : "";
        // §M20 (GAP-8): Divinity's order vocabulary (ALPHABETICAL/ALPHA/A,
        // PRICE/P/VALUE/V, STOCK/S/AMOUNT, +/- direction) — and an unknown
        // order is an ERROR there, never a silent fallback to name order.
        SearchOrder.Order order = args.length >= 2 ? SearchOrder.parse(args[1]) : new SearchOrder.Order(SearchOrder.Field.NAME, true);
        if (order == null) {
            p.sendMessage("§cUnknown order type: " + args[1] + " — use alphabetical, price, or stock (prefix + or - for direction).");
            return;
        }
        int page = args.length >= 3 ? parseInt(args[2], 1) : 1;
        List<String> keys = new ArrayList<>();
        for (String key : service.store().tradeableKeys()) {
            if (MarketService.isXpKey(key)) continue; // the XP key is internal — never an item surface (§M12)
            if (MarketService.isEnchantKey(key)) continue; // enchants have their own desk (§M15)
            if (!needle.isEmpty() && !key.toUpperCase(Locale.ROOT).contains(needle)) continue;
            if (service.bookQuote(key) == null) continue;
            keys.add(key);
        }
        switch (order.field()) {
            case PRICE -> keys.sort((a, b) -> order.ascending()
                    ? Double.compare(service.bookQuote(a), service.bookQuote(b))
                    : Double.compare(service.bookQuote(b), service.bookQuote(a)));
            case STOCK -> keys.sort((a, b) -> order.ascending()
                    ? Double.compare(service.store().shadowQty(a), service.store().shadowQty(b))
                    : Double.compare(service.store().shadowQty(b), service.store().shadowQty(a)));
            case NAME -> { keys.sort(String::compareTo); if (!order.ascending()) java.util.Collections.reverse(keys); }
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
        String taxNotice = plugin.purchaseTaxNotice(p); // §M24
        if (taxNotice != null) p.sendMessage("§7" + taxNotice);
    }

    // ------------------------------------------------------------ the XP market (§M12)

    private void xp(Player p, String[] args, String label, boolean buying) {
        if (!plugin.xpEnabled()) { p.sendMessage("§cThe XP market is disabled on this server."); return; }
        // §M20 (GAP-1/GAP-2): a missing amount defaults to 1, both sides;
        // /xpbuy max is Divinity's getMaxTradableExp — the most the book's
        // stock and the player's balance allow, inside the per-trade cap;
        // /xpsell max/all stay the player's total XP (§M19).
        int amount;
        if (args.length < 1) amount = 1;
        else if (buying && AmountWords.isKeyword(args[0])) amount = maxTradableXp(p);
        else if (buying) amount = parseInt(args[0], -1);
        else amount = AmountWords.parse(args[0], xpOf(p));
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
                String echoWord = args.length < 1 ? "1" : args[0];
                p.sendMessage("§eSell " + j.qty() + " XP for " + fmt(j.total()) + "? Run /" + label + " " + echoWord + " again to confirm.");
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

    /**
     * Divinity's getMaxTradableExp (§M20 — GAP-2), Argutus-shaped:
     * the most XP a buy could fill — the book's XP stock, what
     * the player's balance affords at the buy unit, and the
     * per-trade cap, whichever is smallest. 0 when XP is
     * unpriced or nothing is affordable (the judge then speaks).
     */
    private int maxTradableXp(Player p) {
        Double unit = service.buyUnit(MarketService.XP_KEY);
        if (unit == null || unit <= 0) return 0;
        long stock = (long) Math.floor(service.store().shadowQty(MarketService.XP_KEY));
        long affordable = (long) Math.floor(service.displayedBalance(p.getUniqueId()) / unit);
        long want = Math.min(stock, Math.min(affordable, service.maxQtyPerTrade()));
        return (int) Math.max(0, want);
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
        if (args.length < 1) { p.sendMessage("§eUsage: /" + label + " <enchant> [levels|max] | /" + label + " max"); return; }
        // §M20 (GAP-5): Divinity's one-arg forms — `/esell max` sells EVERY
        // enchant on the held item (its whole-item path), and `/esell
        // <enchant>` with no levels sells 1 level. The two-arg form (with
        // §M19's max/all against the held levels) is unchanged.
        if (args.length == 1 && AmountWords.isKeyword(args[0])) {
            if (heldItem(p) == null) return; // heldItem speaks the empty-hand refusal
            stripEnchants(p, "/" + label + " max", "the held item", true);
            return;
        }
        if (args.length == 1) {
            esellLevels(p, args[0], "1", label);
            return;
        }
        esellLevels(p, args[0], args[1], label);
    }

    private void esellLevels(Player p, String enchantArg, String levelsArg, String label) {
        org.bukkit.enchantments.Enchantment ench = EnchantItems.resolve(enchantArg);
        if (ench == null) { p.sendMessage("§cUnknown enchant: " + enchantArg); return; }
        String key = MarketService.enchantKeyOf(enchantArg);
        ItemStack hand = heldItem(p);
        if (hand == null) return;
        // §M19: max/all resolve against the levels of this enchant the held item carries.
        int levels = AmountWords.parse(levelsArg, EnchantItems.levelOf(hand, ench));
        if (levels <= 0) { p.sendMessage("§cLevels must be a positive number."); return; }
        String gate = service.enchantGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        var j = service.judgeEnchantSell(p.getUniqueId(), key, levels, EnchantItems.levelOf(hand, ench), plugin.dayIndex());
        if (!j.ok()) { p.sendMessage("§c" + j.refusal()); pending.remove(p.getUniqueId()); return; }
        if (!confirmArmed(p, "esell", key + ":" + j.qty())) {
            p.sendMessage("§eSell " + j.qty() + " level(s) of " + MarketService.enchantPathOf(key) + " from the held item for "
                    + fmt(j.total()) + (j.realMoney() ? "" : " backup credit") + "? Run /" + label + " " + enchantArg + " " + levelsArg + " again to confirm.");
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
        // §M20 (GAP-6): Divinity's eSellAll strips the WHOLE inventory
        // (PlayerManager.getInventoryMaterials) — the held-item-only scope
        // 0.3.x shipped was a divergence the SPEC misdescribed as the design.
        stripEnchants(p, "/" + label, "your inventory", false);
    }

    /**
     * The shared strip-all (§M20): aggregate every enchant in scope
     * (the held item alone for /esell max, the whole inventory for
     * /esellall), judge per enchant against its aggregated held
     * levels, confirm on the manifest, then strip slot by slot —
     * money per enchant after its strips land, and a failed
     * payment restores that enchant's levels slot by slot (the
     * items order, per enchant).
     */
    private void stripEnchants(Player p, String echo, String scope, boolean heldOnly) {
        if (!service.tradingEnabled()) { p.sendMessage("§c" + MarketService.TRADING_OFF_REFUSAL); return; }
        var inv = p.getInventory();
        List<Integer> slots = new ArrayList<>();
        if (heldOnly) slots.add(inv.getHeldItemSlot());
        else for (int i = 0; i < inv.getSize(); i++) slots.add(i);
        Map<String, Integer> heldLevels = new LinkedHashMap<>();
        Map<String, org.bukkit.enchantments.Enchantment> byKey = new LinkedHashMap<>();
        for (int slot : slots) {
            for (var e : EnchantItems.allOf(inv.getItem(slot)).entrySet()) {
                String key = EnchantItems.bookKeyOf(e.getKey());
                heldLevels.merge(key, e.getValue(), Integer::sum);
                byKey.putIfAbsent(key, e.getKey());
            }
        }
        if (heldLevels.isEmpty()) {
            p.sendMessage(heldOnly ? "§eThe held item carries no enchants." : "§eNothing in your inventory carries enchants.");
            return;
        }
        StringBuilder manifest = new StringBuilder();
        Map<String, Integer> judged = new LinkedHashMap<>();
        double total = 0;
        for (var e : heldLevels.entrySet()) {
            String key = e.getKey();
            if (service.enchantGateError(key) != null) continue;
            var j = service.judgeEnchantSell(p.getUniqueId(), key, e.getValue(), e.getValue(), plugin.dayIndex());
            if (!j.ok() || j.qty() <= 0) continue;
            if (manifest.length() > 0) manifest.append(';');
            manifest.append(key).append('=').append(j.qty());
            judged.put(key, j.qty());
            total += j.total();
        }
        if (judged.isEmpty()) { p.sendMessage("§eNothing strippable at the book right now."); return; }
        if (!confirmArmed(p, heldOnly ? "esellmax" : "esellall", manifest.toString())) {
            p.sendMessage("§eStrip " + judged.size() + " enchant(s) from " + scope + " for about " + fmt(total) + "? Run " + echo + " again to confirm.");
            return;
        }
        pending.remove(p.getUniqueId());
        double earned = 0;
        int done = 0;
        for (var e : judged.entrySet()) {
            String key = e.getKey();
            var ench = byKey.get(key);
            int remaining = e.getValue();
            List<int[]> strips = new ArrayList<>(); // [slot, priorLevel] — the restore record
            for (int slot : slots) {
                if (remaining <= 0) break;
                ItemStack it = inv.getItem(slot);
                if (it == null) continue;
                int cur = EnchantItems.levelOf(it, ench);
                if (cur <= 0) continue;
                int take = Math.min(cur, remaining);
                EnchantItems.setLevel(it, ench, cur - take);
                inv.setItem(slot, it);
                strips.add(new int[]{slot, cur});
                remaining -= take;
            }
            int stripped = e.getValue() - remaining;
            if (stripped <= 0) continue;
            var out = service.executeEnchantSellMoney(p.getUniqueId(), p.getName(), key, stripped, plugin.dayIndex(), System.currentTimeMillis());
            if (!out.ok()) {
                for (int i = strips.size() - 1; i >= 0; i--) {
                    ItemStack it = inv.getItem(strips.get(i)[0]);
                    if (it == null) continue;
                    EnchantItems.setLevel(it, ench, strips.get(i)[1]);
                    inv.setItem(strips.get(i)[0], it);
                }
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
                String key = keyOrRefuse(sender, args[0]);
                if (key == null) return true;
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
                String key = keyOrRefuse(sender, args[0]);
                if (key == null) return true;
                int qty = parseInt(args[1], -1);
                if (qty < 0) { sender.sendMessage("§cQuantity must be 0 or more."); return true; }
                service.adminSetStock(key, qty, System.currentTimeMillis());
                sender.sendMessage("§aBook stock for " + key + " set to " + qty + ".");
                return true;
            }
            case "esetvalue" -> {
                // §M20 (GAP-10): Divinity's enchant price door — the same
                // book act as /setvalue, aimed at the enchant key.
                if (args.length < 2) { sender.sendMessage("§eUsage: /esetvalue <enchant> <price> (0 clears an override)"); return true; }
                String key = MarketService.enchantKeyOf(args[0]);
                double price = parseDouble(args[1], -1);
                if (price < 0) { sender.sendMessage("§cPrice must be a number (0 clears)."); return true; }
                service.adminSetValue(key, price, System.currentTimeMillis());
                sender.sendMessage(price > 0
                        ? "§a" + key + " re-anchored at " + fmt(price) + " in the book."
                        : "§aPrice override for " + key + " cleared.");
                return true;
            }
            case "esetstock" -> {
                if (args.length < 2) { sender.sendMessage("§eUsage: /esetstock <enchant> <qty>"); return true; }
                String key = MarketService.enchantKeyOf(args[0]);
                int qty = parseInt(args[1], -1);
                if (qty < 0) { sender.sendMessage("§cQuantity must be 0 or more."); return true; }
                service.adminSetStock(key, qty, System.currentTimeMillis());
                sender.sendMessage("§aBook stock for " + key + " set to " + qty + ".");
                return true;
            }
            case "banitem", "banenchant" -> {
                // §M20 (GAP-11): Divinity's ALLOWED toggle. Two-step for
                // players (the house law); console executes directly.
                if (args.length < 2) { sender.sendMessage("§eUsage: /" + name + " <" + (name.equals("banitem") ? "item" : "enchant") + "> <true|false>"); return true; }
                String key;
                if (name.equals("banitem")) {
                    key = keyOrRefuse(sender, args[0]);
                    if (key == null) return true;
                } else {
                    key = MarketService.enchantKeyOf(args[0]);
                }
                Boolean banned = parseBool(args[1]);
                if (banned == null) { sender.sendMessage("§cBan status must be true or false."); return true; }
                if (sender instanceof Player sp) {
                    String detail = name + ":" + key + ":" + banned;
                    if (!confirmArmed(sp, "adminban", detail)) {
                        sender.sendMessage("§e" + (banned ? "Ban" : "Unban") + " " + key + "? A banned key keeps its book line but does not trade. Run the command again to confirm.");
                        return true;
                    }
                    pending.remove(sp.getUniqueId());
                }
                service.adminSetBanned(key, banned, System.currentTimeMillis());
                sender.sendMessage("§a" + key + (banned ? " is now BANNED — it does not trade." : " is unbanned — it trades again."));
                return true;
            }
            case "reload", "save" -> {
                // §M20 (GAP-12): Divinity's typed data doors. Argutus keeps
                // one book: the market types (materials, enchants, potions,
                // entities, experience) all name slices of it; config names
                // the plugin config. Save flushes, reload re-reads.
                String type = args.length >= 1 ? args[0].toLowerCase(Locale.ROOT) : "";
                switch (type) {
                    case "materials", "enchants", "potions", "entities", "experience", "all", "config" -> {}
                    default -> { sender.sendMessage("§eUsage: /" + name + " <materials|enchants|potions|entities|experience|config|all>"); return true; }
                }
                boolean bookSide = !type.equals("config");
                boolean configSide = type.equals("config") || type.equals("all");
                if (name.equals("save")) {
                    if (bookSide) service.saveBook();
                    if (configSide) plugin.saveConfig();
                    sender.sendMessage("§aSaved: " + (type.equals("all") ? "market book + config" : type) + ".");
                } else {
                    if (bookSide) service.reloadBook();
                    if (configSide) plugin.reloadMarketConfig();
                    sender.sendMessage("§aReloaded: " + (type.equals("all") ? "market book + config" : type) + ".");
                }
                return true;
            }
            case "setbal", "editbal", "clearbal" -> {
                // §M20 (GAP-13): Divinity's shapes — a PLAYER may omit the
                // target (the act lands on themselves: /editbal <amount>,
                // /setbal <amount>, bare /clearbal); CONSOLE must name a
                // target and executes directly (it has no confirm partner).
                // Player acts keep the house two-step confirm either way.
                String mode = service.adminBalanceMode();
                if (mode == null) {
                    sender.sendMessage("§cDivinityEconomy is live and owns balances — use its admin tools. Balance admin here applies in outage (ledger) and forever (promoted) modes.");
                    return true;
                }
                boolean selfForm = sender instanceof Player
                        && (name.equals("clearbal") ? args.length == 0 : args.length == 1);
                OfflinePlayer target;
                String amountArg;
                if (selfForm) {
                    target = (OfflinePlayer) sender;
                    amountArg = name.equals("clearbal") ? null : args[0];
                } else {
                    if (args.length < 1 || (!name.equals("clearbal") && args.length < 2)) {
                        sender.sendMessage("§eUsage: /" + name + (sender instanceof Player ? " [player]" : " <player>") + (name.equals("clearbal") ? "" : " <amount>"));
                        return true;
                    }
                    target = Bukkit.getOfflinePlayer(args[0]);
                    if (target == null || (!target.hasPlayedBefore() && !target.isOnline())) { sender.sendMessage("§cNo such player: " + args[0]); return true; }
                    amountArg = name.equals("clearbal") ? null : args[1];
                }
                double current = service.adminBalance(target.getUniqueId());
                double next = switch (name) {
                    case "clearbal" -> 0.0;
                    case "setbal" -> parseDouble(amountArg, -1);
                    default -> current + parseDouble(amountArg, Double.NaN);
                };
                if (Double.isNaN(next) || next < 0) { sender.sendMessage("§cAmount must be a number that keeps the balance at 0 or more."); return true; }
                if (sender instanceof Player sp) {
                    String detail = name + ":" + target.getUniqueId() + ":" + next;
                    if (!confirmArmed(sp, "adminbal", detail)) {
                        sender.sendMessage("§eSet " + nameOf(target) + "'s " + mode + " balance from " + fmt(current) + " to " + fmt(next) + "? Run the command again to confirm.");
                        return true;
                    }
                    pending.remove(sp.getUniqueId());
                }
                boolean ok = service.adminSetBalance(target.getUniqueId(), next, System.currentTimeMillis());
                sender.sendMessage(ok ? "§a" + nameOf(target) + "'s " + mode + " balance is now " + fmt(next) + "." : "§cThe act failed.");
                return true;
            }
            default -> { return true; }
        }
    }

    private static Boolean parseBool(String s) {
        if (s == null) return null;
        if (s.equalsIgnoreCase("true")) return Boolean.TRUE;
        if (s.equalsIgnoreCase("false")) return Boolean.FALSE;
        return null;
    }

    // ------------------------------------------------------------ plumbing

    private boolean confirmArmed(Player p, String action, String detail) {
        Pending prev = pending.get(p.getUniqueId());
        long now = System.currentTimeMillis();
        if (prev != null && prev.expiresAtMillis() > now && prev.action().equals(action) && prev.detail().equals(detail)) return true;
        pending.put(p.getUniqueId(), new Pending(action, detail, now + 30_000));
        return false;
    }

    /**
     * Resolve a typed item argument (§M20 — GAP-21; §M22):
     * the canonical full key first (ItemKeys.keyOf, when it
     * names something real — a material, a variant token this
     * platform can make, a priced book line, a modded key),
     * Divinity's alias table second, the BARE PATH last
     * (logic/ItemResolve): a modded item answers to its path
     * alone — "gear" finds "neomod:gear" — and an ambiguous
     * path refuses, naming the candidates, never a silent
     * pick. An alias never shadows a canonical name, and a
     * bare path never shadows an alias.
     */
    ItemResolve.Resolution resolveItem(String arg) {
        String key = ItemKeys.keyOf(arg);
        boolean known = isKnownKey(key);
        String aliased = known ? null : aliases.resolveItemKey(arg);
        return ItemResolve.resolve(arg, key, known, aliased, itemCandidateKeys());
    }

    /** The bare-path candidate set: the book's keys, minus the XP and enchant keys (other desks' items, never this door's). */
    private List<String> itemCandidateKeys() {
        List<String> out = new ArrayList<>();
        for (String key : service.store().tradeableKeys()) {
            if (MarketService.isXpKey(key) || MarketService.isEnchantKey(key)) continue;
            out.add(key);
        }
        return out;
    }

    String resolveItemKey(String arg) {
        var r = resolveItem(arg);
        return r.resolved() ? r.key() : ItemKeys.keyOf(arg);
    }

    /** A door's key: the resolved key, or null after sending the ambiguity refusal. An unknown token keeps today's shape (the keyOf form, refused downstream as before). */
    private String keyOrRefuse(CommandSender sender, String arg) {
        var r = resolveItem(arg);
        if (r.ambiguous()) {
            sender.sendMessage("§c" + ItemResolve.ambiguityText(arg, r.candidates()));
            return null;
        }
        return r.resolved() ? r.key() : ItemKeys.keyOf(arg);
    }

    /** The first ambiguous token's refusal text in a /sellall list (SellAllList's tokenisation: comma parts, one leading ! per argument), or null when every name resolves or is plainly unknown. */
    private String firstAmbiguousToken(String[] args) {
        if (args == null) return null;
        for (String arg : args) {
            if (arg == null) continue;
            String a = arg.trim();
            if (a.startsWith("!")) a = a.substring(1);
            for (String part : a.split(",")) {
                String name = part.trim();
                if (name.isEmpty()) continue;
                var r = resolveItem(name);
                if (r.ambiguous()) return ItemResolve.ambiguityText(name, r.candidates());
            }
        }
        return null;
    }

    private boolean isKnownKey(String key) {
        if (key == null || key.isEmpty()) return false;
        if (ItemKeys.isModdedKey(key)) return true;
        if (VariantItems.create(key, 1) != null) return true;
        return service.bookQuote(key) != null;
    }

    /** The sell rules (§M20) as the host configures them. */
    SellInspector.Rules rules() { return plugin.sellRules(); }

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
                case "buy", "sell", "value", "information", "setvalue", "setstock", "banitem" -> {
                    boolean mirroring = service.state() == MarketService.State.MIRRORING;
                    for (String key : service.store().tradeableKeys()) {
                        if (MarketService.isXpKey(key)) continue;
                        if (MarketService.isEnchantKey(key)) continue;
                        if (mirroring && !ItemKeys.isModdedKey(key) && name.equals("buy")) continue;
                        // §M22: a prefix of the full key OR of its bare path completes; the FULL key is what's inserted.
                        if (ItemResolve.completes(args[0], key)) out.add(key);
                    }
                }
                case "sellall" -> {
                    for (String key : service.store().tradeableKeys()) {
                        if (MarketService.isXpKey(key)) continue;
                        if (MarketService.isEnchantKey(key)) continue;
                        if (ItemResolve.completes(args[0], key)) { out.add(key); out.add("!" + key); }
                    }
                }
                case "ebuy", "esell", "evalue", "einfo", "esetvalue", "esetstock", "banenchant" -> {
                    String pre = args[0].toLowerCase(Locale.ROOT);
                    for (String key : service.knownEnchantKeys()) {
                        String path = MarketService.enchantPathOf(key);
                        if (path.startsWith(pre)) out.add(path);
                    }
                    if (name.equals("esell") && "max".startsWith(pre)) out.add("max");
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
                        if (ItemResolve.completes(args[0], key)) out.add(key);
                    }
                }
                // §M20 (C-6): the amount words complete at amount positions —
                // for the one-argument doors the amount IS the first argument.
                case "handbuy", "xpbuy" -> {
                    if ("max".startsWith(args[0].toLowerCase(Locale.ROOT))) out.add("max");
                }
                case "handsell", "xpsell", "handvalue" -> {
                    for (String w : List.of("max", "all")) if (w.startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(w);
                }
                case "reload", "save" -> {
                    for (String t : List.of("materials", "enchants", "potions", "entities", "experience", "config", "all"))
                        if (t.startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(t);
                }
                case "ehelp" -> {
                    for (var e : HelpIndex.entries()) if (e.name().startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(e.name());
                }
                default -> {}
            }
        } else if (args.length == 2) {
            // §M20 (C-6): second-argument positions — the search order
            // vocabulary, the amount words, the ban booleans.
            switch (name) {
                case "listitems" -> {
                    for (String o : SearchOrder.vocabulary()) if (o.startsWith(args[1].toLowerCase(Locale.ROOT))) out.add(o);
                }
                case "buy" -> {
                    if ("max".startsWith(args[1].toLowerCase(Locale.ROOT))) out.add("max");
                }
                case "sell", "esell" -> {
                    for (String w : List.of("max", "all")) if (w.startsWith(args[1].toLowerCase(Locale.ROOT))) out.add(w);
                }
                case "banitem", "banenchant" -> {
                    for (String b : List.of("true", "false")) if (b.startsWith(args[1].toLowerCase(Locale.ROOT))) out.add(b);
                }
                default -> {}
            }
        }
        return out;
    }
}
