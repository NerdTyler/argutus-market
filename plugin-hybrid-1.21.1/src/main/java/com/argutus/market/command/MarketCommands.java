package com.argutus.market.command;

import com.argutus.market.ArgutusMarket;
import com.argutus.market.logic.AmountWords;
import com.argutus.market.logic.ItemAliases;
import com.argutus.market.logic.ItemKeys;
import com.argutus.market.logic.ItemResolve;
import com.argutus.market.service.MarketService;
import com.argutus.market.service.RebuildManager;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * /backupmarket — the player surface (SPEC §M4, §M5, §M7), with
 * /market as an alias surface over the same handlers.
 *
 * A port of ArgutusNPCs' §51 BackupMarketCommands with three
 * deltas: COMMAND PARITY is deliberate — the primary command is
 * /backupmarket with the same subcommand words players use in
 * the NPCs built-in today ([balance|info|buy|sell]), so the
 * eventual switchover changes nothing a player types; since
 * 0.2.0 a GUI hub hangs off this command as well (/backupmarket
 * with no args, and the gui subcommand on either label, open
 * gui/MarketHub — wired via setGuiOpener); and
 * trades run under a TWO-STEP CONFIRM (first run judges and
 * quotes; the identical second run executes, re-judging at the
 * live book — the house §38/§76 discipline). Everything else is
 * the original's behaviour: the door opens per the lifecycle
 * state, prices are the book's shadow quotes with Divinity's
 * buy/sell scales, buys are bounded by the shadow stock, sells
 * slice at the daily cap, money legs follow the state (real
 * balances except in OUTAGE, where the never-negative ledger
 * carries the trade), and every trade lands in the persisted
 * trade log.
 *
 * /market handback (admin) is the §M7 manual road out of
 * forever mode — also two-step.
 */
public final class MarketCommands implements CommandExecutor, TabCompleter {

    private record Pending(String action, String key, int qty, long expiresAtMillis) {}

    private final ArgutusMarket plugin;
    private final MarketService service;
    private final RebuildManager rebuilds;
    private final Map<UUID, Pending> pending = new HashMap<>();
    private java.util.function.Consumer<Player> guiOpener;
    private java.util.function.Function<Boolean, MarketService.ImportResult> importer;
    private MailCommands mailCommands;
    private ItemAliases aliases = ItemAliases.empty();

    public MarketCommands(ArgutusMarket plugin, MarketService service, RebuildManager rebuilds) {
        this.plugin = plugin;
        this.service = service;
        this.rebuilds = rebuilds;
    }

    /** Wire the GUI hub (0.2.0): /backupmarket bare and the gui subcommand open it. Unset (tests) keeps the text-only behaviour. */
    public void setGuiOpener(java.util.function.Consumer<Player> opener) { this.guiOpener = opener; }

    /** Wire the one-time Divinity import (§M16, 0.3.0): the host supplies the data source; the flag is force. */
    public void setImporter(java.util.function.Function<Boolean, MarketService.ImportResult> importer) { this.importer = importer; }

    /** Wire the mail surface (§M17, 0.3.0): /market mail|linknpub|unlinknpub delegate to it. */
    public void setMailCommands(MailCommands mailCommands) { this.mailCommands = mailCommands; }

    /** Wire Divinity's alias table (§M20): item arguments resolve shorthand names through it, canonical first. */
    public void setItemAliases(ItemAliases aliases) { this.aliases = aliases == null ? ItemAliases.empty() : aliases; }

    /** Resolve a typed item argument (§M20 — GAP-21; §M22): the canonical full key first, the alias table second, the BARE PATH last (logic/ItemResolve) — and an ambiguous path refuses, naming the candidates. */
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

    private boolean isKnownKey(String key) {
        if (key == null || key.isEmpty()) return false;
        if (ItemKeys.isModdedKey(key)) return true;
        if (VariantItems.create(key, 1) != null) return true;
        return service.bookQuote(key) != null;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        // The registry scan (§M21): an admin tool that answers for
        // console as well as players, in every lifecycle state —
        // seeding the book is bookkeeping, not a trade, so the
        // door gate below does not apply to it.
        if (args.length >= 1 && args[0].equalsIgnoreCase("scan")) { scan(sender, label); return true; }
        if (!(sender instanceof Player p)) {
            sender.sendMessage("§cThe market is player-only.");
            return true;
        }
        String sub = args.length == 0 ? "balance" : args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("handback")) { handback(p, label); return true; }
        if (sub.equals("status")) { status(p); return true; }
        if (sub.equals("import")) { importDivinity(p, args, label); return true; }
        if (mailCommands != null && mailCommands.handleMarketSub(p, label, args)) return true;
        if (sub.equals("federation")) { federationAdmin(p, args, label); return true; }
        if (sub.equals("rebuild")) { rebuild(p, args, label); return true; }
        // The GUI hub (0.2.0): /backupmarket with no args, and the
        // gui subcommand on either label. The hub applies the door
        // gate itself on open; every text subcommand is unchanged.
        if (guiOpener != null
                && ((args.length == 0 && command.getName().equalsIgnoreCase("backupmarket")) || sub.equals("gui"))) {
            guiOpener.accept(p);
            return true;
        }
        String gate = service.gateError(plugin.dayIndex());
        if (gate != null) { p.sendMessage(gate); return true; }
        switch (sub) {
            case "balance" -> balance(p);
            case "price", "info" -> price(p, args, label);
            case "buy" -> buy(p, args, label);
            case "sell" -> sell(p, args, label);
            default -> p.sendMessage("§eUsage: /" + label + " [balance|info|buy|sell|gui] — info <item> | buy <item> <qty> | sell <item> <qty> | sell hand | gui");
        }
        return true;
    }

    /** The market's public face (§M10): state, its Nostr address, the feed — never player data. Ungated: it answers even while the market is closed. */
    private void status(Player p) {
        p.sendMessage("§6=== Argutus Market ===");
        p.sendMessage("§7State: §f" + service.state());
        p.sendMessage("§7Economy mode: §f" + plugin.economyModeLine());
        p.sendMessage("§7Sync: §f" + plugin.syncStatusLine());
        p.sendMessage("§7Trading: §f" + (service.tradingEnabled()
                ? "enabled"
                : "OFF — mirror mode: this market mirrors and broadcasts, trading still runs through the live market"));
        if (!service.tradingEnabled() && service.state() == MarketService.State.PROMOTED) {
            p.sendMessage("§cPromoted but gated: §fthis market IS the economy (forever mode), yet trading stays off until market.trading-enabled is set true.");
        }
        p.sendMessage("§7Economy: §f" + (service.standaloneMode()
                ? "this market IS the economy (standalone)"
                : service.state() == MarketService.State.PROMOTED
                ? "this market IS the economy (forever mode)"
                : service.economyLive() ? "DivinityEconomy live" : "DivinityEconomy DOWN"));
        p.sendMessage("§7Nostr: §f" + plugin.marketNpub());
        p.sendMessage("§7Identity: §f" + plugin.identityModeLine());
        p.sendMessage("§7Price feed: §f" + plugin.feedStatusLine());
        p.sendMessage("§7Book source: §f" + plugin.bookSourceLine());
        plugin.federationMemberLines().forEach(p::sendMessage);
        // The shared book is the truth (§M8): show the sister
        // instance's snapshot day, not a stale in-memory view (0.1.2).
        service.store().reloadBookIfChanged();
        var latest = service.store().latest();
        p.sendMessage("§7Reserve fund: §f" + String.format(java.util.Locale.ROOT, "%.2f", service.reserveBalance(true))
                + " real / " + String.format(java.util.Locale.ROOT, "%.2f", service.reserveBalance(false))
                + " backup §7(buys credit it, sells debit it; negative = net issued)");
        p.sendMessage("§7Book: §f" + service.store().tradeableKeys().size() + " items"
                + (latest == null ? "" : ", snapshot day " + latest.day()));
        if (service.store().outageActive()) {
            p.sendMessage("§7Outage ledger: §fopen (period " + service.store().outagePeriod() + ")");
        }
        if (service.store().promoted()) {
            p.sendMessage("§7Promoted: §fsince " + new java.util.Date(service.store().promotedStamp()));
        }
    }

    /** /market federation <revoke|unrevoke|reinstate|weight|lift> <npub> [value] — the operator's overrides over the behavior ladder (§M11). */
    private void federationAdmin(Player p, String[] args, String label) {
        if (!p.hasPermission("argutusmarket.admin")) { p.sendMessage("§cFederation admin is an admin tool."); return; }
        var fed = plugin.federation();
        if (fed == null) { p.sendMessage("§cFederation is not configured on this server."); return; }
        if (args.length < 3) {
            p.sendMessage("§eUsage: /" + label + " federation <revoke|unrevoke|reinstate|weight|lift> <npub> [value]");
            plugin.federationMemberLines().forEach(p::sendMessage);
            return;
        }
        String target;
        try { target = com.argutus.market.event.MarketEvent.hex(
                com.argutus.market.event.nostr.Bech32.keyBytes(args[2], "npub")); }
        catch (RuntimeException ex) { p.sendMessage("§cThat is not an npub."); return; }
        switch (args[1].toLowerCase(Locale.ROOT)) {
            case "revoke" -> { fed.revoke(target, "operator"); p.sendMessage("§aRevoked: its reports count for nothing and its joins are refused until un-revoked."); }
            case "unrevoke", "reinstate" -> { fed.reinstate(target); p.sendMessage("§aReinstated on probation (score 60)."); }
            case "lift" -> { fed.liftQuarantine(target); p.sendMessage("§aQuarantine lifted."); }
            case "weight" -> {
                if (args.length < 4) { p.sendMessage("§eUsage: /" + label + " federation weight <npub> <0..1|auto>"); return; }
                if (args[3].equalsIgnoreCase("auto")) { fed.forceWeight(target, null); p.sendMessage("§aWeight override cleared — the behavior score decides."); }
                else {
                    try { fed.forceWeight(target, Double.parseDouble(args[3])); p.sendMessage("§aWeight forced to " + args[3] + "."); }
                    catch (NumberFormatException ex) { p.sendMessage("§cWeight must be a number 0..1 or 'auto'."); }
                }
            }
            default -> p.sendMessage("§eUsage: /" + label + " federation <revoke|unrevoke|reinstate|weight|lift> <npub> [value]");
        }
    }

    /** /market scan (§M21) — the modded-item registry scan, on demand: every non-vanilla item the book does not carry is seeded at the configured seed price. Admin, player or console; idempotent — a run with nothing to add says so and changes nothing. */
    private void scan(CommandSender sender, String label) {
        if (!sender.hasPermission("argutusmarket.admin")) { sender.sendMessage("§cThe modded-item scan is an admin tool."); return; }
        String actor = sender instanceof Player p ? p.getName() : "CONSOLE";
        var res = plugin.runModdedScan(actor);
        if (res.added() <= 0) {
            sender.sendMessage("§7Modded-item scan: nothing to add — every non-vanilla registry item is already in the book (or banned).");
            return;
        }
        sender.sendMessage("§aModded-item scan: §f" + res.added() + "§a new item(s) added to the book at seed price §f" + fmt(res.seedPrice()) + "§a.");
        var keys = res.addedKeys();
        StringBuilder sb = new StringBuilder("§7Added: ");
        int shown = Math.min(10, keys.size());
        for (int i = 0; i < shown; i++) {
            if (i > 0) sb.append(", ");
            sb.append(keys.get(i));
        }
        if (keys.size() > shown) sb.append(", and ").append(keys.size() - shown).append(" more");
        sender.sendMessage(sb.toString());
    }

    /** /market rebuild [promote] — the §M9 admin tool. Ungated: recovery tooling must answer in every state. Two-step, like everything that moves state. */
    private void rebuild(Player p, String[] args, String label) {
        if (!p.hasPermission("argutusmarket.admin")) { p.sendMessage("§cRebuild is an admin tool."); return; }
        boolean promote = args.length >= 2 && args[1].equalsIgnoreCase("promote");
        if (!confirmArmed(p, promote ? "rebuild-promote" : "rebuild", "", 0)) {
            p.sendMessage(promote
                    ? "§ePromote the held rebuild candidate over the live books? This replaces the books with the verified replay. Run /" + label + " rebuild promote again to confirm."
                    : "§eReplay the event log into a fresh candidate store and diff it against the live books? The live books are not touched. Run /" + label + " rebuild again to confirm.");
            return;
        }
        pending.remove(p.getUniqueId());
        if (!promote) {
            RebuildManager.Outcome o = rebuilds.runRebuild();
            if (!o.ok()) { p.sendMessage("§c" + o.message()); return; }
            var r = o.report();
            p.sendMessage("§aRebuild: §f" + r.eventsApplied() + " events replayed.");
            p.sendMessage("§7Chain: §f" + (r.chain().ok()
                    ? "intact (hash chain verified across the stream)"
                    : "PROBLEM — " + r.chain().problem()));
            if (r.differences().isEmpty()) {
                p.sendMessage("§aDiff: §fthe candidate reproduces the live books exactly. §7/" + label + " rebuild promote installs it.");
            } else {
                p.sendMessage("§cDiff: §f" + r.differences().size() + " difference(s) — the candidate does NOT reproduce the books:");
                r.differences().stream().limit(10).forEach(d -> p.sendMessage("§7  " + d));
                p.sendMessage("§7Promotion is refused while a diff stands.");
            }
        } else {
            RebuildManager.Outcome o = rebuilds.promoteCandidate(p.getName(), System.currentTimeMillis());
            p.sendMessage((o.ok() ? "§a" : "§c") + o.message());
        }
    }

    /** /market import divinity [force] — the one-time import (§M16). Admin, two-step like every act that moves state. */
    private void importDivinity(Player p, String[] args, String label) {
        if (!p.hasPermission("argutusmarket.admin")) { p.sendMessage("§cThe Divinity import is an admin act."); return; }
        if (args.length < 2 || !args[1].equalsIgnoreCase("divinity")) {
            p.sendMessage("§eUsage: /" + label + " import divinity [force] — seed this market's books from DivinityEconomy's data, once.");
            return;
        }
        if (importer == null) { p.sendMessage("§cThe import is not configured on this server."); return; }
        boolean force = args.length >= 3 && args[2].equalsIgnoreCase("force");
        String action = force ? "import-divinity-force" : "import-divinity";
        if (!confirmArmed(p, action, "", 0)) {
            p.sendMessage(force
                    ? "§eFORCE-import from DivinityEconomy? Its tables and userdata balances overwrite the books wholesale. Run /" + label + " import divinity force again to confirm."
                    : "§eImport DivinityEconomy's prices and balances into this market's books? This is the one-time seed — it refuses if the books already hold player money. Run /" + label + " import divinity again to confirm.");
            return;
        }
        pending.remove(p.getUniqueId());
        var res = importer.apply(force);
        if (!res.ok()) { p.sendMessage("§cImport refused: " + res.refusal()); return; }
        p.sendMessage("§aImport complete: §f" + res.priceEntries() + " item prices, " + res.enchantEntries()
                + " enchant prices, " + res.balances() + " player balances.");
        if (!res.balancesRead()) {
            p.sendMessage("§eNote: Divinity's userdata balances were not readable in YAML form — prices were imported; balances were not. (Players' money is wherever Divinity kept it; check its storage before removing it.)");
        }
        p.sendMessage("§7DivinityEconomy is not read again unless an admin imports again.");
    }

    private void balance(Player p) {
        switch (service.state()) {
            case OUTAGE -> p.sendMessage("§6Backup balance: §f" + fmt(service.store().ledgerBalance(p.getUniqueId()))
                    + "§6 — a bridge in Divinity money: it settles into your real balance exactly once when DivinityEconomy returns.");
            case PROMOTED -> p.sendMessage("§6Balance: §f" + fmt(service.store().liveBalance(p.getUniqueId()))
                    + "§6 — ArgutusMarket is carrying the economy (forever mode); this IS your real balance.");
            default -> {
                p.sendMessage("§6Balance: §f" + fmt(service.economy().balance(p.getUniqueId()))
                        + "§6 — modded-item trades here settle in real money while DivinityEconomy is live.");
            }
        }
    }

    private void price(Player p, String[] args, String label) {
        if (args.length < 2) { p.sendMessage("§eUsage: /" + label + " info <item>"); return; }
        String key = keyOrRefuse(p, args[1]);
        if (key == null) return;
        String gate = service.itemGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        Double quote = service.bookQuote(key);
        if (quote == null) { p.sendMessage("§cNo book price for " + key + " — it is not in the last Divinity snapshot and has no reference basis."); return; }
        p.sendMessage("§6" + key + "§e — book stock §f" + (long) Math.floor(service.store().shadowQty(key))
                + "§e, buy §f" + fmt(service.buyUnit(key))
                + "§e, sell §f" + fmt(service.sellUnit(key)) + "§e (shadow price, moves as the book trades).");
        String taxNotice = plugin.purchaseTaxNotice(p); // §M24: quotes here must not hide the fee
        if (taxNotice != null) p.sendMessage("§7" + taxNotice);
    }

    private void buy(Player p, String[] args, String label) {
        if (args.length < 3) { p.sendMessage("§eUsage: /" + label + " buy <item> <qty|max>"); return; }
        String key = keyOrRefuse(p, args[1]);
        if (key == null) return;
        String gate = service.itemGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        // §M20 (GAP-23): the legacy door speaks the same amount language —
        // max fills the free space for the item, as at the parity door.
        int want = AmountWords.isKeyword(args[2])
                ? VariantItems.freeSpaceFor(p.getInventory(), key)
                : parseQty(args[2]);
        if (want <= 0) { p.sendMessage("§cQuantity must be a positive number."); return; }
        if (VariantItems.create(key, 1) == null) { p.sendMessage("§c" + key + " cannot be held as an item."); return; }
        var tax = plugin.purchaseTaxAt(p); // §M24: fee to the claim owner where the buyer stands
        var j = service.judgeBuy(p.getUniqueId(), key, want, tax);
        if (!j.ok()) { p.sendMessage("§c" + j.refusal()); pending.remove(p.getUniqueId()); return; }
        if (!confirmArmed(p, "buy", key, j.qty())) {
            p.sendMessage("§eBuy " + j.qty() + "× " + key + " for " + fmt(j.total())
                    + (j.tax() > 0 ? " + " + fmt(j.tax()) + " market tax to " + j.taxFactionName() : "")
                    + (j.taxOwed() > 0 ? " (+ " + fmt(j.taxOwed()) + " market tax owed to " + j.taxFactionName()
                            + ", collected when real money returns)" : "")
                    + (j.realMoney() ? "" : " backup credit")
                    + "? Run /" + label + " buy " + args[1] + " " + args[2] + " again to confirm.");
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
                + (out.realMoney() ? ". Balance: " : " backup credit. Balance: ")
                + fmt(out.balanceAfter()) + ".");
    }

    private void sell(Player p, String[] args, String label) {
        if (args.length < 2) { p.sendMessage("§eUsage: /" + label + " sell <item> <qty|max|all> | sell hand"); return; }
        String key;
        int want;
        String echoTail;
        if (args[1].equalsIgnoreCase("hand")) {
            ItemStack hand = p.getInventory().getItemInMainHand();
            if (hand == null || hand.getType() == Material.AIR) { p.sendMessage("§cYour hand is empty."); return; }
            // The item's identity is its registry key — a vanilla material bridges
            // to the canonical name; a modded material keeps its namespaced key (§51.7);
            // a variant-carrying item trades as its variant token (§M20).
            key = VariantItems.keyOfItem(hand);
            want = hand.getAmount();
            echoTail = "hand";
        } else {
            if (args.length < 3) { p.sendMessage("§eUsage: /" + label + " sell <item> <qty|max|all> | sell hand"); return; }
            key = keyOrRefuse(p, args[1]);
            if (key == null) return;
            if (VariantItems.create(key, 1) == null && !ItemKeys.isModdedKey(key)) { p.sendMessage("§cUnknown item: " + args[1]); return; }
            // §M20 (GAP-23): max/all resolve against the ELIGIBLE held count
            // through the shared AmountWords parser — the refusal from the
            // original incident is gone from this door too.
            want = AmountWords.parse(args[2],
                    SellInspector.eligibleHeld(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(key), plugin.sellRules()));
            if (want <= 0) { p.sendMessage("§cQuantity must be a positive number."); return; }
            echoTail = args[1] + " " + args[2];
        }
        String gate = service.itemGateError(key);
        if (gate != null) { p.sendMessage(gate); return; }
        // The valued sell (§M20): stack-by-stack valuation under the sell
        // rules, the priced judge, consumption in valuation order, payment
        // at the consumed units' re-valued total — one flow at every door.
        Double unit = service.sellUnit(key);
        int rawHeld = VariantItems.countKey(p.getInventory(), key);
        if (unit == null || rawHeld <= 0) {
            var j0 = service.judgeSell(p.getUniqueId(), key, want, rawHeld, plugin.dayIndex());
            if (!j0.ok()) { p.sendMessage("§c" + j0.refusal()); pending.remove(p.getUniqueId()); }
            return;
        }
        var rules = plugin.sellRules();
        var v = SellInspector.valuate(p.getInventory(), it -> VariantItems.keyOfItem(it).equals(key), unit, rules, want);
        if (v.eligibleQty() <= 0) {
            if (v.firstRefusal() != null) p.sendMessage("§c" + v.firstRefusal());
            else p.sendMessage("§cYou hold no sellable " + key + ".");
            pending.remove(p.getUniqueId());
            return;
        }
        var j = service.judgeSellPriced(p.getUniqueId(), key, v.eligibleQty(), v.totalValue(), plugin.dayIndex());
        if (!j.ok()) { p.sendMessage("§c" + j.refusal()); pending.remove(p.getUniqueId()); return; }
        if (!confirmArmed(p, "sell", key, j.qty())) {
            p.sendMessage("§eSell " + j.qty() + "× " + key + " for " + fmt(j.total()) + (j.realMoney() ? "" : " backup credit")
                    + "? Run /" + label + " sell " + echoTail + " again to confirm.");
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
            // The payment failed after the items were taken — hand them straight back.
            ItemStack back = VariantItems.create(key, j.qty());
            if (back != null) p.getInventory().addItem(back);
            p.sendMessage("§c" + out.refusal());
            return;
        }
        p.sendMessage("§aSold " + out.qty() + "× " + key + " for " + fmt(out.total()) + (out.realMoney() ? ". Balance: " : " backup credit. Balance: ")
                + fmt(out.balanceAfter()) + ".");
    }

    private void handback(Player p, String label) {
        if (!p.hasPermission("argutusmarket.admin")) { p.sendMessage("§cHandback is an admin act."); return; }
        if (service.state() != MarketService.State.PROMOTED) { p.sendMessage("§eThe market is not in forever mode — nothing to hand back."); return; }
        if (!confirmArmed(p, "handback", "", 0)) {
            p.sendMessage("§eHand the economy back to DivinityEconomy? Every promoted balance is transferred into Divinity (difference by difference), and this plugin stops being the Vault economy. Run /" + label + " handback again to confirm.");
            return;
        }
        pending.remove(p.getUniqueId());
        var res = service.handback(System.currentTimeMillis());
        p.sendMessage((res.ok() ? "§a" : "§c") + res.message());
    }

    /** Two-step confirm: true when this exact act was already armed by the immediately preceding identical run. */
    private boolean confirmArmed(Player p, String action, String key, int qty) {
        Pending prev = pending.get(p.getUniqueId());
        long now = System.currentTimeMillis();
        if (prev != null && prev.expiresAtMillis() > now
                && prev.action().equals(action) && prev.key().equals(key) && prev.qty() == qty) {
            return true;
        }
        pending.put(p.getUniqueId(), new Pending(action, key, qty, now + 30_000));
        return false;
    }

    /** Take exactly qty of mat out of an inventory; false (nothing taken) when it doesn't hold that many. Public: the GUI hub runs the same consume-then-pay order. */
    public static boolean consume(Inventory inv, Material mat, int qty) {
        int held = 0;
        for (ItemStack it : inv.getContents()) if (it != null && it.getType() == mat) held += it.getAmount();
        if (held < qty) return false;
        int left = qty;
        ItemStack[] contents = inv.getContents();
        for (int i = 0; i < contents.length && left > 0; i++) {
            ItemStack it = contents[i];
            if (it == null || it.getType() != mat) continue;
            int take = Math.min(left, it.getAmount());
            it.setAmount(it.getAmount() - take);
            left -= take;
            if (it.getAmount() <= 0) contents[i] = null;
        }
        inv.setContents(contents);
        return left == 0;
    }

    private static int parseQty(String s) {
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return -1; }
    }

    private static String fmt(double v) { return String.valueOf(Math.round(v * 100.0) / 100.0); }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            for (String s : List.of("balance", "status", "price", "buy", "sell", "gui", "handback", "rebuild", "import", "scan", "mail", "linknpub", "unlinknpub"))
                if (s.startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(s);
        } else if (args.length == 2 && args[0].equalsIgnoreCase("rebuild")) {
            if ("promote".startsWith(args[1].toLowerCase(Locale.ROOT))) out.add("promote");
        } else if (args.length == 2 && args[0].equalsIgnoreCase("import")) {
            if ("divinity".startsWith(args[1].toLowerCase(Locale.ROOT))) out.add("divinity");
        } else if (args.length == 3 && args[0].equalsIgnoreCase("import")) {
            if ("force".startsWith(args[2].toLowerCase(Locale.ROOT))) out.add("force");
        } else if (args.length == 2 && (args[0].equalsIgnoreCase("price") || args[0].equalsIgnoreCase("buy") || args[0].equalsIgnoreCase("sell"))) {
            // Offer the tradeable keys this state may trade — everything except
            // while MIRRORING, where only modded keys trade here (§51.7).
            boolean mirroring = service.state() == MarketService.State.MIRRORING;
            for (String key : service.store().tradeableKeys()) {
                if (MarketService.isXpKey(key)) continue; // internal — never an item surface (§M12)
                if (MarketService.isEnchantKey(key)) continue; // enchants have their own desk (§M15)
                if (mirroring && !ItemKeys.isModdedKey(key)) continue;
                // §M22: a prefix of the full key OR of its bare path completes; the FULL key is what's inserted.
                if (ItemResolve.completes(args[1], key)) out.add(key);
            }
            if (args[0].equalsIgnoreCase("sell") && "hand".startsWith(args[1].toLowerCase(Locale.ROOT))) out.add("hand");
        } else if (args.length == 3 && args[0].equalsIgnoreCase("buy")) {
            // §M20 (C-6): the amount words complete at the quantity position.
            if ("max".startsWith(args[2].toLowerCase(Locale.ROOT))) out.add("max");
        } else if (args.length == 3 && args[0].equalsIgnoreCase("sell")) {
            for (String w : List.of("max", "all")) if (w.startsWith(args[2].toLowerCase(Locale.ROOT))) out.add(w);
        }
        return out;
    }
}
