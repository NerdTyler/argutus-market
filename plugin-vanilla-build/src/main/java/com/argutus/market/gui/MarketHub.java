package com.argutus.market.gui;

import com.argutus.market.ArgutusMarket;
import com.argutus.market.command.DivinityParityCommands;
import com.argutus.market.command.EnchantItems;
import com.argutus.market.command.SellInspector;
import com.argutus.market.command.VariantItems;
import com.argutus.market.logic.HubGrid;
import com.argutus.market.logic.ItemKeys;
import com.argutus.market.service.MarketService;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The GUI market hub (§M13) — the thin Bukkit layer over
 * logic/HubGrid. It renders HubGrid views into chest inventories,
 * translates clicks through HubGrid.parseAction, and runs every
 * trade through MarketService's judge/execute paths under the
 * SAME two-step confirm law as the text doors: a quantity click
 * judges and arms (the confirm tile appears), the confirm click
 * executes. The trading gate binds exactly as it binds commands:
 * gate off, the hub opens browse-only and every trade click
 * answers with the mirror-mode refusal.
 */
public final class MarketHub implements Listener {

    private final ArgutusMarket plugin;
    private final MarketService service;
    private final ChatPrompt prompts;
    private final HubSession sessions = new HubSession();

    public MarketHub(ArgutusMarket plugin, MarketService service, ChatPrompt prompts) {
        this.plugin = plugin;
        this.service = service;
        this.prompts = prompts;
    }

    public HubSession sessions() { return sessions; }

    // ------------------------------------------------------------ opening views

    /** The board: the door gate first (the NPCs hub's rule) — a closed market opens nothing. */
    public void openBoard(Player p) {
        String door = service.gateError(plugin.dayIndex());
        if (door != null) { p.sendMessage(door); return; }
        HubSession.State s = sessions.of(p.getUniqueId());
        s.view("board");
        HubGrid.View v = HubGrid.board(boardEntries(), s.page("board"),
                balanceName(), balanceLore(p), xpEntry(), true, emptyText());
        s.page("board", v.page());
        render(p, HubGrid.BOARD_TITLE, 54, v);
    }

    public void openQuantities(Player p, String key) {
        if (!doorOpen(p)) return;
        Double quote = service.bookQuote(key);
        if (quote == null) { p.sendMessage("§c" + key + " is not traded here."); openBoard(p); return; }
        HubSession.State s = sessions.of(p.getUniqueId());
        s.view("item");
        s.selectedKey(key);
        ItemStack iconProbe = VariantItems.create(key, 1);
        HubGrid.Entry e = new HubGrid.Entry(key, iconProbe == null ? null : iconProbe.getType().name(),
                service.store().shadowQty(key), service.buyUnit(key), service.sellUnit(key));
        render(p, HubGrid.itemTitle(key), 45,
                HubGrid.quantities(e, balanceLine(p), liveArm(s), service.tradingEnabled(), noticeLore(p)));
    }

    public void openXp(Player p) {
        if (!doorOpen(p)) return;
        HubGrid.Entry xp = xpEntry();
        if (xp == null) { p.sendMessage("§cThe XP market is not available."); openBoard(p); return; }
        HubSession.State s = sessions.of(p.getUniqueId());
        s.view("xp");
        s.selectedKey(MarketService.XP_KEY);
        render(p, HubGrid.XP_TITLE, 45,
                HubGrid.xpView(xp, DivinityParityCommands.xpOf(p), balanceLine(p), liveArm(s), service.tradingEnabled(), noticeLore(p)));
    }

    public void openEnchants(Player p) {
        if (!doorOpen(p)) return;
        HubSession.State s = sessions.of(p.getUniqueId());
        s.view("enchants");
        HubGrid.View v = HubGrid.enchantBoard(enchantEntries(), s.page("ench"), heldTile(p));
        s.page("ench", v.page());
        render(p, HubGrid.ENCHANTS_TITLE, 54, v);
    }

    public void openEnchantQuantities(Player p, String key) {
        if (!doorOpen(p)) return;
        if (service.bookQuote(key) == null) { p.sendMessage("§c" + key + " is not traded here."); openEnchants(p); return; }
        HubSession.State s = sessions.of(p.getUniqueId());
        s.view("enchant");
        s.selectedKey(key);
        Enchantment ench = EnchantItems.resolve(key);
        ItemStack hand = p.getInventory().getItemInMainHand();
        int held = ench == null ? 0 : EnchantItems.levelOf(hand, ench);
        int max = ench == null ? 0 : ench.getMaxLevel();
        HubGrid.Entry e = new HubGrid.Entry(key, ench == null ? null : "ENCHANTED_BOOK",
                service.store().shadowQty(key), service.buyUnit(key), service.sellUnit(key));
        render(p, HubGrid.enchantTitle(key), 45,
                HubGrid.enchantQuantities(e, held, max, balanceLine(p), liveArm(s), service.tradingEnabled(), noticeLore(p)));
    }

    private boolean doorOpen(Player p) {
        String door = service.gateError(plugin.dayIndex());
        if (door == null) return true;
        p.sendMessage(door);
        return false;
    }

    private void reopenCurrent(Player p) {
        HubSession.State s = sessions.of(p.getUniqueId());
        switch (s.view()) {
            case "item" -> { if (s.selectedKey() != null) openQuantities(p, s.selectedKey()); else openBoard(p); }
            case "xp" -> openXp(p);
            case "enchant" -> { if (s.selectedKey() != null) openEnchantQuantities(p, s.selectedKey()); else openEnchants(p); }
            case "enchants" -> openEnchants(p);
            default -> openBoard(p);
        }
    }

    // ------------------------------------------------------------ view data

    private List<HubGrid.Entry> boardEntries() {
        List<HubGrid.Entry> out = new ArrayList<>();
        for (String key : service.store().tradeableKeys()) {
            if (MarketService.isXpKey(key) || MarketService.isEnchantKey(key)) continue;
            if (!service.tradeableNow(key)) continue;
            if (service.bookQuote(key) == null) continue;
            ItemStack probe = VariantItems.create(key, 1);
            out.add(new HubGrid.Entry(key, probe == null ? null : probe.getType().name(),
                    service.store().shadowQty(key), service.buyUnit(key), service.sellUnit(key)));
        }
        out.sort(Comparator.comparing(HubGrid.Entry::key));
        return out;
    }

    private List<HubGrid.Entry> enchantEntries() {
        List<HubGrid.Entry> out = new ArrayList<>();
        for (String key : service.knownEnchantKeys()) {
            if (service.bookQuote(key) == null) continue;
            out.add(new HubGrid.Entry(key, EnchantItems.resolve(key) == null ? null : "ENCHANTED_BOOK",
                    service.store().shadowQty(key), service.buyUnit(key), service.sellUnit(key)));
        }
        return out;
    }

    private HubGrid.Entry xpEntry() {
        if (!plugin.xpEnabled() || service.xpQuote() == null) return null;
        return new HubGrid.Entry(MarketService.XP_KEY, "EXPERIENCE_BOTTLE",
                service.store().shadowQty(MarketService.XP_KEY), service.buyUnit(MarketService.XP_KEY), service.sellUnit(MarketService.XP_KEY));
    }

    private HubGrid.Tile heldTile(Player p) {
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand == null || hand.getType() == Material.AIR) {
            return new HubGrid.Tile(4, "BARRIER", "§7Your hand is empty",
                    List.of("§7Hold an item to trade its enchants"));
        }
        List<String> lore = new ArrayList<>();
        Map<Enchantment, Integer> all = EnchantItems.allOf(hand);
        if (all.isEmpty()) lore.add("§7No enchants on it");
        else all.forEach((e, lvl) -> lore.add("§7" + MarketService.enchantPathOf(EnchantItems.bookKeyOf(e)) + " §f" + lvl));
        lore.add("§7Buy adds levels, sell strips them — at the book");
        return new HubGrid.Tile(4, hand.getType().name(), "§e" + hand.getType().name(), List.copyOf(lore));
    }

    private String balanceName() {
        return service.state() == MarketService.State.OUTAGE ? "§6Backup balance" : "§6Your balance";
    }

    private List<String> balanceLore(Player p) {
        List<String> lore = new ArrayList<>();
        lore.add("§7Balance §f" + HubGrid.fmt(service.displayedBalance(p.getUniqueId()))
                + (service.state() == MarketService.State.OUTAGE ? " §7backup credit" : ""));
        switch (service.state()) {
            case MIRRORING -> lore.add("§7DivinityEconomy is live — vanilla trades run there; modded items trade here in real money.");
            case OUTAGE -> lore.add("§7DivinityEconomy is down — the backup market is open; trades settle into Divinity when it returns.");
            case PROMOTED -> lore.add("§7Argutus Market is now the server economy.");
            case CLOSED -> { }
        }
        lore.add("§7Reserve fund §f" + HubGrid.fmt(service.reserveBalance(service.state() != MarketService.State.OUTAGE))
                + " §7(buys credit it, sells debit it)");
        if (!service.tradingEnabled()) lore.add("§cTrading is OFF (mirror mode) — browsing only; trades still run through the live market.");
        return List.copyOf(lore);
    }

    private String balanceLine(Player p) {
        return "§7Your balance §f" + HubGrid.fmt(service.displayedBalance(p.getUniqueId()))
                + (service.state() == MarketService.State.OUTAGE ? " §7backup credit" : "");
    }

    private List<String> noticeLore(Player p) {
        java.util.List<String> lore = new ArrayList<>();
        if (!service.tradingEnabled()) lore.add("§cTrading is OFF (mirror mode) — browsing only");
        String taxNotice = plugin.purchaseTaxNotice(p); // §M24: board/quantity quotes must not hide the fee
        if (taxNotice != null) lore.add("§7" + taxNotice);
        return List.copyOf(lore);
    }

    private String emptyText() {
        return service.state() == MarketService.State.MIRRORING
                ? "Only modded items trade here while DivinityEconomy is live — and the book knows none yet"
                : "The book is empty";
    }

    private HubGrid.Arm liveArm(HubSession.State s) {
        HubGrid.Arm arm = s.arm();
        return HubGrid.armLive(arm, System.currentTimeMillis()) ? arm : null;
    }

    // ------------------------------------------------------------ rendering

    private void render(Player p, String title, int size, HubGrid.View view) {
        Inventory inv = Bukkit.createInventory(null, size, title);
        for (HubGrid.Tile t : view.tiles()) {
            inv.setItem(t.slot(), renderTile(t));
        }
        p.openInventory(inv);
    }

    private ItemStack renderTile(HubGrid.Tile t) {
        Material m;
        try {
            m = t.icon() == null ? Material.PAPER : Material.valueOf(t.icon());
        } catch (IllegalArgumentException unknown) {
            m = Material.PAPER;
        }
        ItemStack stack = new ItemStack(m);
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(t.name());
            if (t.lore() != null && !t.lore().isEmpty()) meta.setLore(t.lore());
            stack.setItemMeta(meta);
        }
        return stack;
    }

    // ------------------------------------------------------------ clicks

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        String title = e.getView().getTitle();
        if (!title.startsWith(HubGrid.TITLE_PREFIX)) return;
        e.setCancelled(true);
        if (e.getClickedInventory() == null || e.getClickedInventory() != e.getView().getTopInventory()) return;
        ItemStack cur = e.getCurrentItem();
        if (cur == null || cur.getItemMeta() == null || cur.getItemMeta().getLore() == null) return;
        dispatch(p, title, HubGrid.parseAction(cur.getItemMeta().getLore()));
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTitle().startsWith(HubGrid.TITLE_PREFIX)) e.setCancelled(true);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        sessions.clear(e.getPlayer().getUniqueId());
    }

    private void dispatch(Player p, String title, HubGrid.Action a) {
        HubSession.State s = sessions.of(p.getUniqueId());
        if (title.equals(HubGrid.BOARD_TITLE)) { boardClick(p, s, a); return; }
        if (title.equals(HubGrid.XP_TITLE)) { xpClick(p, s, a); return; }
        if (title.equals(HubGrid.ENCHANTS_TITLE)) { enchantBoardClick(p, s, a); return; }
        if (s.view().equals("item")) { itemClick(p, s, a); return; }
        if (s.view().equals("enchant")) { enchantQtyClick(p, s, a); }
    }

    private void boardClick(Player p, HubSession.State s, HubGrid.Action a) {
        switch (a.kind()) {
            case OPEN_ITEM -> openQuantities(p, a.key());
            case OPEN_XP -> openXp(p);
            case OPEN_ENCHANTS -> openEnchants(p);
            case PAGE -> { s.page("board", Math.max(0, s.page("board") + a.delta())); openBoard(p); }
            case SELL_HAND -> doSellHand(p);
            case SELL_ALL -> doSellAll(p);
            case BACK -> p.closeInventory();
            default -> { }
        }
    }

    private void itemClick(Player p, HubSession.State s, HubGrid.Action a) {
        String key = s.selectedKey();
        switch (a.kind()) {
            case BUY_QTY -> armTrade(p, "buy", key, a.qty());
            case SELL_QTY -> armTrade(p, "sell", key, a.qty());
            case BUY_CUSTOM -> askQty(p, "quantity to buy", n -> armTrade(p, "buy", key, n));
            case SELL_CUSTOM -> askQty(p, "quantity to sell", n -> armTrade(p, "sell", key, n));
            case CONFIRM -> executeConfirm(p);
            case BACK -> { s.clearArm(); openBoard(p); }
            default -> { }
        }
    }

    private void xpClick(Player p, HubSession.State s, HubGrid.Action a) {
        switch (a.kind()) {
            case XP_BUY_QTY -> armTrade(p, "xpbuy", MarketService.XP_KEY, a.qty());
            case XP_SELL_QTY -> armTrade(p, "xpsell", MarketService.XP_KEY, a.qty());
            case XP_BUY_CUSTOM -> askQty(p, "XP to buy", n -> armTrade(p, "xpbuy", MarketService.XP_KEY, n));
            case XP_SELL_CUSTOM -> askQty(p, "XP to sell", n -> armTrade(p, "xpsell", MarketService.XP_KEY, n));
            case CONFIRM -> executeConfirm(p);
            case BACK -> { s.clearArm(); openBoard(p); }
            default -> { }
        }
    }

    private void enchantBoardClick(Player p, HubSession.State s, HubGrid.Action a) {
        switch (a.kind()) {
            case OPEN_ENCHANT -> openEnchantQuantities(p, a.key());
            case ENCH_ALL -> doEnchAll(p);
            case PAGE -> { s.page("ench", Math.max(0, s.page("ench") + a.delta())); openEnchants(p); }
            case BACK -> openBoard(p);
            default -> { }
        }
    }

    private void enchantQtyClick(Player p, HubSession.State s, HubGrid.Action a) {
        String key = s.selectedKey();
        switch (a.kind()) {
            case ENCH_BUY_QTY -> armTrade(p, "enchbuy", key, a.qty());
            case ENCH_SELL_QTY -> armTrade(p, "enchsell", key, a.qty());
            case ENCH_BUY_CUSTOM -> askQty(p, "levels to buy", n -> armTrade(p, "enchbuy", key, n));
            case ENCH_SELL_CUSTOM -> askQty(p, "levels to sell", n -> armTrade(p, "enchsell", key, n));
            case CONFIRM -> executeConfirm(p);
            case BACK -> { s.clearArm(); openEnchants(p); }
            default -> { }
        }
    }

    // ------------------------------------------------------------ arming (step one of the confirm law)

    private void armTrade(Player p, String action, String key, int qty) {
        HubSession.State s = sessions.of(p.getUniqueId());
        if (key == null) return;
        if (!service.tradingEnabled()) { p.sendMessage("§c" + MarketService.TRADING_OFF_REFUSAL); return; }
        long day = plugin.dayIndex();
        MarketService.Judgement j = switch (action) {
            case "buy" -> {
                if (VariantItems.create(key, 1) == null) {
                    p.sendMessage("§c" + key + " cannot be held as an item.");
                    yield null;
                }
                yield service.judgeBuy(p.getUniqueId(), key, qty, plugin.purchaseTaxAt(p)); // §M24
            }
            case "sell" -> {
                // §M20 (GAP-22): the hub sells through the valued flow —
                // damage scaling and the named/enchanted refusals apply
                // here exactly as at the text doors.
                Double unit = service.sellUnit(key);
                int rawHeld = VariantItems.countKey(p.getInventory(), key);
                if (unit == null || rawHeld <= 0) yield service.judgeSell(p.getUniqueId(), key, qty, rawHeld, day);
                var v = SellInspector.valuate(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(key), unit, plugin.sellRules(), qty);
                yield v.eligibleQty() > 0
                        ? service.judgeSellPriced(p.getUniqueId(), key, v.eligibleQty(), v.totalValue(), day)
                        : service.judgeSell(p.getUniqueId(), key, qty, rawHeld, day);
            }
            case "xpbuy" -> service.judgeXpBuy(p.getUniqueId(), qty);
            case "xpsell" -> service.judgeXpSell(p.getUniqueId(), qty, DivinityParityCommands.xpOf(p), day);
            case "enchbuy" -> {
                HeldEnch ctx = heldEnch(p, key, true);
                yield ctx == null ? null : service.judgeEnchantBuy(p.getUniqueId(), key, qty, ctx.level(), ctx.ench().getMaxLevel());
            }
            case "enchsell" -> {
                HeldEnch ctx = heldEnch(p, key, true);
                yield ctx == null ? null : service.judgeEnchantSell(p.getUniqueId(), key, qty, ctx.level(), day);
            }
            default -> null;
        };
        if (j == null) return;
        if (!j.ok()) {
            p.sendMessage("§c" + j.refusal());
            s.clearArm();
            reopenCurrent(p);
            return;
        }
        s.arm(new HubGrid.Arm(action, key, j.qty(), j.total(), j.realMoney(), null,
                System.currentTimeMillis() + HubGrid.ARM_TTL_MILLIS, j.tax(), j.taxFactionName(), j.taxOwed()));
        reopenCurrent(p);
    }

    // ------------------------------------------------------------ confirming (step two)

    private void executeConfirm(Player p) {
        HubSession.State s = sessions.of(p.getUniqueId());
        HubGrid.Arm arm = s.arm();
        long now = System.currentTimeMillis();
        if (!HubGrid.armLive(arm, now)) {
            p.sendMessage("§eThat quote expired — choose again.");
            s.clearArm();
            reopenCurrent(p);
            return;
        }
        HubGrid.TradePlan plan = HubGrid.planFor(arm);
        if (plan == null) return;
        long day = plugin.dayIndex();
        switch (plan.kind()) {
            case BUY -> {
                ItemStack delivery = VariantItems.create(plan.key(), plan.qty());
                if (delivery == null) { p.sendMessage("§c" + plan.key() + " cannot be held as an item."); s.clearArm(); reopenCurrent(p); return; }
                var out = service.executeBuy(p.getUniqueId(), p.getName(), plan.key(), plan.qty(), day, now,
                        plugin.purchaseTaxAt(p)); // §M24: judged where the buyer stands at execution
                if (!out.ok()) { p.sendMessage("§c" + out.refusal()); s.clearArm(); reopenCurrent(p); return; }
                delivery.setAmount(out.qty());
                var left = p.getInventory().addItem(delivery);
                left.values().forEach(st -> p.getWorld().dropItemNaturally(p.getLocation(), st));
                p.sendMessage("§aBought " + out.qty() + "× " + plan.key() + " for " + HubGrid.fmt(out.total())
                        + (out.tax() > 0 ? " + " + HubGrid.fmt(out.tax()) + " market tax to " + out.taxFactionName() : "")
                        + (out.taxOwed() > 0 ? " (+ " + HubGrid.fmt(out.taxOwed()) + " market tax owed to "
                                + out.taxFactionName() + ", collected when real money returns)" : "")
                        + (out.taxRefunded() ? " (market tax could not be collected — refunded)" : "")
                        + (out.realMoney() ? "" : " in backup credit") + ". Balance §f" + HubGrid.fmt(out.balanceAfter()) + "§a.");
            }
            case SELL -> {
                Double unit = service.sellUnit(plan.key());
                int rawHeld = VariantItems.countKey(p.getInventory(), plan.key());
                if (unit == null || rawHeld <= 0) { p.sendMessage("§c" + plan.key() + " cannot be sold from here."); s.clearArm(); reopenCurrent(p); return; }
                var rules = plugin.sellRules();
                var v = SellInspector.valuate(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(plan.key()), unit, rules, plan.qty());
                var j = v.eligibleQty() > 0
                        ? service.judgeSellPriced(p.getUniqueId(), plan.key(), v.eligibleQty(), v.totalValue(), day)
                        : service.judgeSell(p.getUniqueId(), plan.key(), plan.qty(), rawHeld, day);
                if (!j.ok()) { p.sendMessage("§c" + j.refusal()); s.clearArm(); reopenCurrent(p); return; }
                var v2 = SellInspector.valuate(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(plan.key()), unit, rules, j.qty());
                if (!SellInspector.consumeValued(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(plan.key()), j.qty(), rules)) {
                    p.sendMessage("§cYou no longer hold that many.");
                    s.clearArm(); reopenCurrent(p); return;
                }
                var out = service.executeSellPriced(p.getUniqueId(), p.getName(), plan.key(), j.qty(), v2.totalValue(), day, now);
                if (!out.ok()) {
                    ItemStack back = VariantItems.create(plan.key(), j.qty());
                    if (back != null) p.getInventory().addItem(back);
                    p.sendMessage("§c" + out.refusal());
                } else {
                    p.sendMessage("§aSold " + out.qty() + "× " + plan.key() + " for " + HubGrid.fmt(out.total())
                            + (out.realMoney() ? "" : " in backup credit") + ". Balance §f" + HubGrid.fmt(out.balanceAfter()) + "§a.");
                }
            }
            case XP_BUY -> {
                var out = service.executeXpBuy(p.getUniqueId(), p.getName(), plan.qty(), day, now);
                if (!out.ok()) { p.sendMessage("§c" + out.refusal()); s.clearArm(); reopenCurrent(p); return; }
                DivinityParityCommands.setXp(p, DivinityParityCommands.xpOf(p) + out.qty());
                p.sendMessage("§aBought " + out.qty() + " XP for " + HubGrid.fmt(out.total())
                        + (out.realMoney() ? "" : " in backup credit") + ". Balance §f" + HubGrid.fmt(out.balanceAfter()) + "§a.");
            }
            case XP_SELL -> {
                int mine = DivinityParityCommands.xpOf(p);
                var j = service.judgeXpSell(p.getUniqueId(), plan.qty(), mine, day);
                if (!j.ok()) { p.sendMessage("§c" + j.refusal()); s.clearArm(); reopenCurrent(p); return; }
                DivinityParityCommands.setXp(p, mine - j.qty());
                var out = service.executeXpSellMoney(p.getUniqueId(), p.getName(), j.qty(), day, now);
                if (!out.ok()) {
                    DivinityParityCommands.setXp(p, mine);
                    p.sendMessage("§c" + out.refusal());
                } else {
                    p.sendMessage("§aSold " + out.qty() + " XP for " + HubGrid.fmt(out.total())
                            + (out.realMoney() ? "" : " in backup credit") + ". Balance §f" + HubGrid.fmt(out.balanceAfter()) + "§a.");
                }
            }
            case ENCH_BUY -> {
                HeldEnch ctx = heldEnch(p, plan.key(), true);
                if (ctx == null) { s.clearArm(); reopenCurrent(p); return; }
                var out = service.executeEnchantBuy(p.getUniqueId(), p.getName(), plan.key(), plan.qty(),
                        ctx.level(), ctx.ench().getMaxLevel(), day, now);
                if (!out.ok()) { p.sendMessage("§c" + out.refusal()); s.clearArm(); reopenCurrent(p); return; }
                EnchantItems.setLevel(ctx.item(), ctx.ench(), ctx.level() + out.qty());
                p.getInventory().setItemInMainHand(ctx.item());
                p.sendMessage("§aBought " + out.qty() + " level(s) of " + MarketService.enchantPathOf(plan.key()) + " for "
                        + HubGrid.fmt(out.total()) + (out.realMoney() ? "" : " in backup credit")
                        + ". Balance §f" + HubGrid.fmt(out.balanceAfter()) + "§a.");
            }
            case ENCH_SELL -> {
                HeldEnch ctx = heldEnch(p, plan.key(), true);
                if (ctx == null) { s.clearArm(); reopenCurrent(p); return; }
                var j = service.judgeEnchantSell(p.getUniqueId(), plan.key(), plan.qty(), ctx.level(), day);
                if (!j.ok()) { p.sendMessage("§c" + j.refusal()); s.clearArm(); reopenCurrent(p); return; }
                EnchantItems.setLevel(ctx.item(), ctx.ench(), ctx.level() - j.qty());
                p.getInventory().setItemInMainHand(ctx.item());
                var out = service.executeEnchantSellMoney(p.getUniqueId(), p.getName(), plan.key(), j.qty(), day, now);
                if (!out.ok()) {
                    EnchantItems.setLevel(ctx.item(), ctx.ench(), ctx.level());
                    p.getInventory().setItemInMainHand(ctx.item());
                    p.sendMessage("§c" + out.refusal());
                } else {
                    p.sendMessage("§aSold " + out.qty() + " level(s) of " + MarketService.enchantPathOf(plan.key()) + " for "
                            + HubGrid.fmt(out.total()) + (out.realMoney() ? "" : " in backup credit")
                            + ". Balance §f" + HubGrid.fmt(out.balanceAfter()) + "§a.");
                }
            }
        }
        s.clearArm();
        reopenCurrent(p);
    }

    // ------------------------------------------------------------ aggregate flows (two-click arms)

    private record SellLine(String key, int qty, double total, boolean realMoney) {}

    private record SellAllQuote(List<SellLine> lines, int refusedQty) {}

    /** /sellall's quote over the player's inventory: judged lines + their manifest (the parity command's discipline). */
    private SellAllQuote quoteSellAll(Player p, long day) {
        // §M20 (GAP-22): stacks group by their VARIANT key and price
        // through the valued flow — refused stacks are counted, not sold.
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (ItemStack st : p.getInventory().getContents()) {
            if (st == null || st.getType() == Material.AIR) continue;
            String key = VariantItems.keyOfItem(st);
            if (MarketService.isXpKey(key) || MarketService.isEnchantKey(key)) continue;
            if (!service.tradeableNow(key) || service.itemGateError(key) != null) continue;
            counts.merge(key, st.getAmount(), Integer::sum);
        }
        var rules = plugin.sellRules();
        List<SellLine> lines = new ArrayList<>();
        int refused = 0;
        for (var e : counts.entrySet()) {
            Double unit = service.sellUnit(e.getKey());
            if (unit == null) continue;
            var v = SellInspector.valuate(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(e.getKey()), unit, rules, Integer.MAX_VALUE);
            refused += v.refusedQty();
            if (v.eligibleQty() <= 0) continue;
            var j = service.judgeSellPriced(p.getUniqueId(), e.getKey(), v.eligibleQty(), v.totalValue(), day);
            if (j.ok()) lines.add(new SellLine(e.getKey(), j.qty(), j.total(), j.realMoney()));
        }
        return new SellAllQuote(lines, refused);
    }

    private static String manifestOf(List<SellLine> lines) {
        StringBuilder sb = new StringBuilder();
        for (SellLine l : lines) {
            if (sb.length() > 0) sb.append(';');
            sb.append(l.key()).append('=').append(l.qty());
        }
        return sb.toString();
    }

    private void doSellAll(Player p) {
        HubSession.State s = sessions.of(p.getUniqueId());
        if (!service.tradingEnabled()) { p.sendMessage("§c" + MarketService.TRADING_OFF_REFUSAL); return; }
        long day = plugin.dayIndex();
        long now = System.currentTimeMillis();
        SellAllQuote quote = quoteSellAll(p, day);
        List<SellLine> lines = quote.lines();
        if (lines.isEmpty()) {
            p.sendMessage("§eNothing tradeable to sell."
                    + (quote.refusedQty() > 0 ? " (" + quote.refusedQty() + " named/enchanted item(s) are refused by the market and stay.)" : ""));
            return;
        }
        String manifest = manifestOf(lines);
        if (!HubGrid.armMatches(s.arm(), "sellall", manifest, now)) {
            double total = lines.stream().mapToDouble(SellLine::total).sum();
            boolean real = lines.get(0).realMoney();
            s.arm(new HubGrid.Arm("sellall", "", 0, total, real, manifest, now + HubGrid.ARM_TTL_MILLIS));
            p.sendMessage("§eSell all (" + lines.size() + " kinds) for about " + HubGrid.fmt(total)
                    + (real ? "" : " in backup credit") + "? Click §fSell all§e again to confirm."
                    + (quote.refusedQty() > 0 ? " §7Skipped " + quote.refusedQty() + " named/enchanted item(s)." : ""));
            return;
        }
        s.clearArm();
        double earned = 0;
        int kinds = 0, failed = 0;
        boolean anyReal = lines.get(0).realMoney();
        var rules = plugin.sellRules();
        for (SellLine l : lines) {
            Double unit = service.sellUnit(l.key());
            if (unit == null) { failed++; continue; }
            var v = SellInspector.valuate(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(l.key()), unit, rules, l.qty());
            if (!SellInspector.consumeValued(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(l.key()), l.qty(), rules)) { failed++; continue; }
            var out = service.executeSellPriced(p.getUniqueId(), p.getName(), l.key(), l.qty(), v.totalValue(), day, now);
            if (!out.ok()) {
                ItemStack back = VariantItems.create(l.key(), l.qty());
                if (back != null) p.getInventory().addItem(back);
                failed++;
                continue;
            }
            earned += out.total();
            kinds++;
        }
        p.sendMessage("§aSold all: +" + HubGrid.fmt(earned) + (anyReal ? "" : " in backup credit")
                + " (" + kinds + " kinds" + (failed > 0 ? ", " + failed + " failed — items restored" : "")
                + (quote.refusedQty() > 0 ? ", " + quote.refusedQty() + " named/enchanted skipped" : "")
                + "). Balance §f" + HubGrid.fmt(service.displayedBalance(p.getUniqueId())) + "§a.");
        openBoard(p);
    }

    private void doSellHand(Player p) {
        HubSession.State s = sessions.of(p.getUniqueId());
        if (!service.tradingEnabled()) { p.sendMessage("§c" + MarketService.TRADING_OFF_REFUSAL); return; }
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand == null || hand.getType() == Material.AIR) { p.sendMessage("§cYour hand is empty."); return; }
        // §M20: the hand stack trades as its VARIANT key (a poison potion
        // is not a plain potion), and the valued flow prices it — the
        // sell rules refuse a named/enchanted hand stack here too.
        String key = VariantItems.keyOfItem(hand);
        String gate = service.itemGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        Double unit = service.sellUnit(key);
        if (unit == null) { p.sendMessage("§c" + key + " is not traded here."); return; }
        var rules = plugin.sellRules();
        long day = plugin.dayIndex();
        long now = System.currentTimeMillis();
        String sig = key + ":" + hand.getAmount();
        if (HubGrid.armMatches(s.arm(), "sellhand", sig, now)) {
            s.clearArm();
            var v = SellInspector.valuate(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(key), unit, rules, hand.getAmount());
            if (v.eligibleQty() <= 0) {
                p.sendMessage("§c" + (v.firstRefusal() != null ? v.firstRefusal() : "You hold no sellable " + key + "."));
                return;
            }
            var j = service.judgeSellPriced(p.getUniqueId(), key, v.eligibleQty(), v.totalValue(), day);
            if (!j.ok()) { p.sendMessage("§c" + j.refusal()); return; }
            var v2 = SellInspector.valuate(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(key), unit, rules, j.qty());
            if (!SellInspector.consumeValued(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(key), j.qty(), rules)) {
                p.sendMessage("§cYou no longer hold that many.");
                return;
            }
            var out = service.executeSellPriced(p.getUniqueId(), p.getName(), key, j.qty(), v2.totalValue(), day, now);
            if (!out.ok()) {
                ItemStack back = VariantItems.create(key, j.qty());
                if (back != null) p.getInventory().addItem(back);
                p.sendMessage("§c" + out.refusal());
                return;
            }
            p.sendMessage("§aSold " + out.qty() + "× " + key + " for " + HubGrid.fmt(out.total())
                    + (out.realMoney() ? "" : " in backup credit") + ". Balance §f" + HubGrid.fmt(out.balanceAfter()) + "§a.");
            return;
        }
        var v = SellInspector.valuate(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(key), unit, rules, hand.getAmount());
        if (v.eligibleQty() <= 0) {
            p.sendMessage("§c" + (v.firstRefusal() != null ? v.firstRefusal() : "You hold no sellable " + key + "."));
            return;
        }
        var j = service.judgeSellPriced(p.getUniqueId(), key, v.eligibleQty(), v.totalValue(), day);
        if (!j.ok()) { p.sendMessage("§c" + j.refusal()); return; }
        s.arm(new HubGrid.Arm("sellhand", key, j.qty(), j.total(), j.realMoney(), sig, now + HubGrid.ARM_TTL_MILLIS));
        p.sendMessage("§eSell " + j.qty() + "× " + key + " for " + HubGrid.fmt(j.total())
                + (j.realMoney() ? "" : " in backup credit") + "? Click §fSell hand§e again to confirm.");
    }

    private record EnchLine(Enchantment ench, String key, int qty, double total) {}

    private void doEnchAll(Player p) {
        HubSession.State s = sessions.of(p.getUniqueId());
        if (!service.tradingEnabled()) { p.sendMessage("§c" + MarketService.TRADING_OFF_REFUSAL); return; }
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand == null || hand.getType() == Material.AIR) { p.sendMessage("§cYour hand is empty."); return; }
        Map<Enchantment, Integer> all = EnchantItems.allOf(hand);
        if (all.isEmpty()) { p.sendMessage("§eThe held item carries no enchants."); return; }
        long day = plugin.dayIndex();
        long now = System.currentTimeMillis();
        List<EnchLine> lines = new ArrayList<>();
        for (var e : all.entrySet()) {
            String key = EnchantItems.bookKeyOf(e.getKey());
            if (service.enchantGateError(key) != null || service.bookQuote(key) == null) continue;
            var j = service.judgeEnchantSell(p.getUniqueId(), key, e.getValue(), e.getValue(), day);
            if (j.ok()) lines.add(new EnchLine(e.getKey(), key, j.qty(), j.total()));
        }
        if (lines.isEmpty()) { p.sendMessage("§eNothing strippable at the book right now."); return; }
        StringBuilder sb = new StringBuilder();
        for (EnchLine l : lines) {
            if (sb.length() > 0) sb.append(';');
            sb.append(l.key()).append('=').append(l.qty());
        }
        String manifest = sb.toString();
        if (!HubGrid.armMatches(s.arm(), "enchall", manifest, now)) {
            double total = lines.stream().mapToDouble(EnchLine::total).sum();
            s.arm(new HubGrid.Arm("enchall", "", 0, total, false, manifest, now + HubGrid.ARM_TTL_MILLIS));
            p.sendMessage("§eStrip " + lines.size() + " enchant(s) for about " + HubGrid.fmt(total)
                    + "? Click §fStrip all§e again to confirm.");
            return;
        }
        s.clearArm();
        double earned = 0;
        int done = 0, failed = 0;
        for (EnchLine l : lines) {
            int cur = EnchantItems.levelOf(hand, l.ench());
            if (cur < l.qty()) { failed++; continue; }
            EnchantItems.setLevel(hand, l.ench(), cur - l.qty());
            p.getInventory().setItemInMainHand(hand);
            var out = service.executeEnchantSellMoney(p.getUniqueId(), p.getName(), l.key(), l.qty(), day, now);
            if (!out.ok()) {
                EnchantItems.setLevel(hand, l.ench(), cur);
                p.getInventory().setItemInMainHand(hand);
                failed++;
                continue;
            }
            earned += out.total();
            done++;
        }
        p.sendMessage("§aStripped " + done + " enchant(s): +" + HubGrid.fmt(earned)
                + (failed > 0 ? " (" + failed + " failed — levels restored)" : "")
                + ". Balance §f" + HubGrid.fmt(service.displayedBalance(p.getUniqueId())) + "§a.");
        openEnchants(p);
    }

    // ------------------------------------------------------------ helpers

    private record HeldEnch(ItemStack item, Enchantment ench, int level) {}

    /** The held item + resolved enchant for a trade click; messages and null when the trade cannot be set up. */
    private HeldEnch heldEnch(Player p, String key, boolean forTrade) {
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand == null || hand.getType() == Material.AIR) {
            p.sendMessage("§cHold the item in your main hand first.");
            return null;
        }
        Enchantment ench = EnchantItems.resolve(key);
        if (ench == null) {
            p.sendMessage("§c" + MarketService.enchantPathOf(key) + " is not an enchant on this server.");
            return null;
        }
        if (forTrade) {
            String gate = service.enchantGateError(key);
            if (gate != null) { p.sendMessage(gate); return null; }
        }
        return new HeldEnch(hand, ench, EnchantItems.levelOf(hand, ench));
    }

    private void askQty(Player p, String label, java.util.function.IntConsumer ok) {
        prompts.ask(p, "§eType the " + label + " (a whole number), or §fcancel§e:", text -> {
            Integer n = parseQty(text);
            if (n == null) {
                p.sendMessage("§c'" + text + "' is not a positive whole number.");
                reopenCurrent(p);
            } else {
                ok.accept(n);
            }
        }, () -> reopenCurrent(p));
    }

    private static Integer parseQty(String text) {
        if (text == null) return null;
        String t = text.trim();
        if (t.isEmpty() || !t.chars().allMatch(Character::isDigit)) return null;
        try {
            long v = Long.parseLong(t);
            return v > 0 && v <= Integer.MAX_VALUE ? (int) v : null;
        } catch (NumberFormatException tooBig) {
            return null;
        }
    }

    private static int count(Player p, Material m) {
        int n = 0;
        for (ItemStack st : p.getInventory().getContents()) {
            if (st != null && st.getType() == m) n += st.getAmount();
        }
        return n;
    }
}
