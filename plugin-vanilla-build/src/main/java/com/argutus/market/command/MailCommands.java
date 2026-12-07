package com.argutus.market.command;

import com.argutus.market.ArgutusMarket;
import com.argutus.market.logic.ItemKeys;
import com.argutus.market.mail.MailItems;
import com.argutus.market.mail.MailPiece;
import com.argutus.market.service.MailService;
import com.argutus.market.service.MarketService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * /mail — the player surface of cross-server mail (§M17), with
 * /market mail … as an alias over the same handlers and
 * /market linknpub / unlinknpub beside it.
 *
 * COMPOSING follows the house two-step discipline for value
 * leaving a player: /mail send drafts, /mail attach stages
 * money and items (attached items LEAVE the inventory into the
 * draft's escrow at attach time — cancel and quit hand them
 * back), and /mail confirm is the act that debits and sends.
 *
 * CLAIMING presents the try-and-warn choice (§M17): exact
 * originals deliver where this platform reads them; crossed
 * copies are taken only on the explicit `copy` claim, with the
 * carried/lost report printed by name; an item whose base key
 * does not exist here is never substituted — it waits in
 * escrow, and the UI says so.
 */
public final class MailCommands implements CommandExecutor, TabCompleter, Listener {

    private static final class Draft {
        String targetRef;
        String body = "";
        double money = 0;
        /** Sender-funded crossing insurance (§M17 compensation ruling): escrowed at confirm alongside the money. -1 = untouched (sends as 0). */
        double fund = 0;
        final List<ItemStack> escrowed = new ArrayList<>();
        final List<MailPiece.Attachment> attachments = new ArrayList<>();
    }

    /** An armed settlement confirm (the two-step law): mail id + item selector (-1 = every settleable item) + expiry. */
    private record SettleArm(UUID mailId, int itemIndex, long expiresAtMillis) {}

    /** The generic component keys this build can reapply on a crossed copy. */
    private static final Set<String> REAPPLIABLE_COMPONENTS = Set.of("custom_model_data");

    private final ArgutusMarket plugin;
    private final MailService mail;
    private final String platformTag;
    private final Map<UUID, Draft> drafts = new HashMap<>();
    private final Map<UUID, SettleArm> settleArms = new HashMap<>();

    public MailCommands(ArgutusMarket plugin, MailService mail, String platformTag) {
        this.plugin = plugin;
        this.mail = mail;
        this.platformTag = platformTag;
    }

    public String platformTag() { return platformTag; }

    // ------------------------------------------------------------ /mail

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("§cMail is player-only.");
            return true;
        }
        mail.observeName(p.getUniqueId(), p.getName(), System.currentTimeMillis());
        if (args.length == 0) { inbox(p); return true; }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "inbox" -> inbox(p);
            case "read" -> read(p, args, label);
            case "claim" -> claim(p, args, label);
            case "send" -> send(p, args, label);
            case "attach" -> attach(p, args, label);
            case "confirm" -> confirm(p, label);
            case "cancel" -> cancel(p);
            default -> usage(p, label);
        }
        return true;
    }

    /** /market mail|linknpub|unlinknpub delegation (the alias surface). True when handled. */
    public boolean handleMarketSub(Player p, String label, String[] args) {
        if (args.length == 0) return false;
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "mail" -> {
                String[] tail = java.util.Arrays.copyOfRange(args, 1, args.length);
                if (tail.length == 0) { inbox(p); return true; }
                onCommand(p, null, label, tail);
                return true;
            }
            case "linknpub" -> { linkNpub(p, args); return true; }
            case "unlinknpub" -> {
                boolean done = mail.unlink(p.getUniqueId(), System.currentTimeMillis());
                p.sendMessage(done ? "§aUnlinked: your npub no longer resolves to your mailbox, and mail notifications to it stop."
                        : "§eNo npub is linked to your mailbox.");
                return true;
            }
            default -> { return false; }
        }
    }

    private void linkNpub(Player p, String[] args) {
        if (args.length < 2) {
            p.sendMessage("§eUsage: /market linknpub <npub> — links a Nostr identity to your mailbox (addressing + arrival notifications).");
            return;
        }
        String code = mail.beginLink(p.getUniqueId(), args[1], System.currentTimeMillis());
        if (code == null) {
            p.sendMessage("§cThat is not an npub.");
            return;
        }
        p.sendMessage("§6Link challenge: §fsend this code in a NIP-17 DM §efrom that npub§f to the market §7(" + plugin.marketNpub() + ")§f within 10 minutes:");
        p.sendMessage("§f§l" + code);
        p.sendMessage("§7The link completes when the market reads the DM. No secret is ever asked for — the code proves control of the npub.");
    }

    private void usage(Player p, String label) {
        p.sendMessage("§eUsage: /" + label + " [inbox|read <n>|claim <n> [copy|settle] [item]|send <player|npub> [message]|attach money <amount>|attach hand|attach fund [amount]|confirm|cancel]");
    }

    // ------------------------------------------------------------ reading

    private void inbox(Player p) {
        List<MailPiece> box = mail.inbox(p.getUniqueId());
        if (box.isEmpty()) {
            p.sendMessage("§6Mailbox: §fempty.");
            return;
        }
        p.sendMessage("§6=== Mail (" + box.size() + ") ===");
        for (int i = 0; i < box.size(); i++) {
            MailPiece piece = box.get(i);
            p.sendMessage("§e" + (i + 1) + ". §f" + (piece.read() ? "" : "§l[NEW] §f")
                    + "from §f" + piece.fromName() + "§7 — " + summaryLine(p, piece));
        }
        p.sendMessage("§7Cross-version items cross best-effort from their portable form; losses are always reported at claim. Exact originals stay claimable on their origin server until you take a copy.");
    }

    private String summaryLine(Player p, MailPiece piece) {
        List<String> parts = new ArrayList<>();
        if (!piece.body().isBlank()) parts.add("message");
        if (piece.money() > 0) parts.add((piece.moneyClaimed() ? "" : "§f") + fmt(piece.money()) + " coin" + (piece.moneyClaimed() ? " (claimed)" : ""));
        if (piece.fund() > 0) parts.add("compensation fund " + fmt(piece.fundRemaining()) + " coin");
        for (int i = 0; i < piece.attachments().size(); i++) {
            MailPiece.Attachment a = piece.attachments().get(i);
            if (piece.attachmentDelivered(i)) continue;
            var plan = planOf(a);
            switch (plan.form()) {
                case EXACT -> parts.add(a.display() + " (exact, claimable here)");
                case COPY -> parts.add(a.display() + " (crossed copy available)");
                case HELD -> parts.add(a.display() + " (held in escrow)");
            }
        }
        long days = Math.max(0, (piece.expiresAtMillis() - System.currentTimeMillis()) / 86_400_000L);
        parts.add("expires in " + days + "d");
        return String.join("§7, ", parts);
    }

    private void read(Player p, String[] args, String label) {
        MailPiece piece = pick(p, args);
        if (piece == null) return;
        mail.markRead(p.getUniqueId(), piece.id());
        p.sendMessage("§6=== Mail from " + piece.fromName() + " ===");
        if (!piece.body().isBlank()) p.sendMessage("§f" + piece.body());
        if (piece.money() > 0) {
            p.sendMessage(piece.moneyClaimed()
                    ? "§7Money: " + fmt(piece.money()) + " (claimed)"
                    : "§6Money attached: §f" + fmt(piece.money()) + "§6 — /mail claim to take it.");
        }
        if (piece.fund() > 0) {
            p.sendMessage("§6Compensation fund attached: §f" + fmt(piece.fundRemaining()) + " coin§6 of " + fmt(piece.fund())
                    + " — it pays book value for anything that could not cross, if you settle. What is not spent returns to " + piece.fromName() + ".");
        }
        for (int i = 0; i < piece.attachments().size(); i++) {
            MailPiece.Attachment a = piece.attachments().get(i);
            if (piece.attachmentDelivered(i)) {
                p.sendMessage("§7- [item " + (i + 1) + "] " + a.display() + " — delivered (" + piece.deliveredForms().get(i) + ")");
                continue;
            }
            var plan = planOf(a);
            switch (plan.form()) {
                case EXACT -> p.sendMessage("§f- [item " + (i + 1) + "] " + a.display() + " — the exact original, claimable here.");
                case COPY -> printCopyChoice(p, piece, i, a, plan, args[1], label);
                case HELD -> printHeldChoice(p, piece, i, a, args[1], label);
            }
        }
        p.sendMessage("§7Cross-version items cross best-effort; any loss is reported by name, valued from the market's books, and shown with what the fund covers — before you choose. Never silently.");
    }

    /**
     * The crossed-copy choice screen (shared by read and claim):
     * what carried, what did not BY NAME, what each loss is
     * worth, what the compensation fund covers of it, and the
     * three honest options — copy as-is, copy + settlement, or
     * leave the exact original in escrow.
     */
    private void printCopyChoice(Player p, MailPiece piece, int idx, MailPiece.Attachment a, MailItems.Plan plan,
                                 String mailNo, String label) {
        p.sendMessage("§e- [item " + (idx + 1) + "] " + a.display() + " — crossed from " + a.exactPlatform() + ".");
        for (String line : MailItems.crossingReport(a, plan, a.exactPlatform())) p.sendMessage("§7  " + line);
        List<MailItems.PartValue> parts = lostPartsOf(a, plan);
        if (parts.isEmpty()) {
            p.sendMessage("§7  Nothing is lost in this crossing. Take it with /" + label + " claim " + mailNo + " copy " + (idx + 1) + ".");
            return;
        }
        printPartsWithCoverage(p, piece, parts);
        p.sendMessage("§7  Take the copy as-is: §f/" + label + " claim " + mailNo + " copy " + (idx + 1) + "§7 (the fund stays untouched for this item).");
        p.sendMessage("§7  Take the copy PLUS the covered compensation: §f/" + label + " claim " + mailNo + " settle " + (idx + 1) + "§7 — two-step; taking money settles the whole item and the exact original is spent.");
        p.sendMessage("§7  Or leave it: the exact original stays claimable on " + a.exactPlatform() + ".");
    }

    /** The held-item screen: the escrow warning, the item's book value, what the fund covers, and the settle-or-leave choice. */
    private void printHeldChoice(Player p, MailPiece piece, int idx, MailPiece.Attachment a, String mailNo, String label) {
        p.sendMessage("§c- [item " + (idx + 1) + "] " + MailItems.heldWarning(a));
        double value = MailItems.itemValue(a, quoteFn(), basisFn());
        double cover = Math.min(piece.fundRemaining(), value);
        p.sendMessage("§7  At book value the item is worth §f" + fmt(value) + "§7; the compensation fund covers §f" + fmt(cover) + "§7 of that.");
        p.sendMessage("§7  Settle it for the covered amount instead of the item: §f/" + label + " claim " + mailNo + " settle " + (idx + 1) + "§7 — two-step; settling spends the item claim for good.");
        p.sendMessage("§7  Or leave it in escrow for a server that has " + a.key() + ".");
    }

    /** Each lost part with its book value and the fund's honest coverage of it, simulated in order against what the fund still holds. */
    private void printPartsWithCoverage(Player p, MailPiece piece, List<MailItems.PartValue> parts) {
        double remaining = piece.fundRemaining();
        p.sendMessage("§7  What did not cross, at book value (compensation fund holds " + fmt(remaining) + "):");
        for (MailItems.PartValue part : parts) {
            double pay = Math.min(part.value(), remaining);
            remaining -= pay;
            String cover = part.value() <= 0 ? "not compensable"
                    : pay >= part.value() ? "the fund covers it in full"
                    : pay > 0 ? "the fund covers " + fmt(pay) + " of it"
                    : "the fund does not cover it";
            p.sendMessage("§7   - " + part.label() + ": worth " + fmt(part.value()) + " — " + cover + ".");
        }
    }

    private List<MailItems.PartValue> lostPartsOf(MailPiece.Attachment a, MailItems.Plan plan) {
        return MailItems.lostParts(a, plan, localEnchantKeys(), REAPPLIABLE_COMPONENTS, quoteFn(), basisFn());
    }

    private java.util.function.Function<String, Double> quoteFn() { return k -> market().bookQuote(k); }

    private java.util.function.Function<String, Double> basisFn() { return k -> market().store().referenceBasis(k); }

    private MailPiece pick(Player p, String[] args) {
        List<MailPiece> box = mail.inbox(p.getUniqueId());
        if (args.length < 2) { p.sendMessage("§eWhich mail? Give its inbox number."); return null; }
        int n;
        try { n = Integer.parseInt(args[1]); } catch (NumberFormatException e) { p.sendMessage("§cNot a number: " + args[1]); return null; }
        if (n < 1 || n > box.size()) { p.sendMessage("§cNo mail #" + n + " in your inbox."); return null; }
        return box.get(n - 1);
    }

    // ------------------------------------------------------------ claiming

    private void claim(Player p, String[] args, String label) {
        MailPiece piece = pick(p, args);
        if (piece == null) return;
        String mode = args.length >= 3 ? args[2].toLowerCase(Locale.ROOT) : "";
        Integer onlyItem = null;
        if (args.length >= 4) {
            try {
                int n = Integer.parseInt(args[3]);
                if (n < 1 || n > piece.attachments().size()) { p.sendMessage("§cNo item " + n + " on that mail."); return; }
                onlyItem = n - 1;
            } catch (NumberFormatException e) { p.sendMessage("§cNot an item number: " + args[3]); return; }
        }
        if (mode.equals("settle")) { settle(p, piece, args[1], onlyItem, label); return; }
        boolean takeCopies = mode.equals("copy");
        boolean didSomething = false;
        // Money first — it delivers everywhere.
        if (piece.money() > 0 && !piece.moneyClaimed()) {
            var res = mail.claimMoney(p.getUniqueId(), piece.id(), System.currentTimeMillis());
            if (res.ok()) {
                p.sendMessage("§aClaimed " + fmt(res.amount()) + " coin. Balance: " + fmt(market().displayedBalance(p.getUniqueId())) + ".");
                didSomething = true;
            } else {
                p.sendMessage("§c" + res.refusal());
            }
        }
        // Items: exact originals deliver here; copies only on the explicit copy claim; held items warn.
        Map<Integer, String> forms = new LinkedHashMap<>();
        for (int i = 0; i < piece.attachments().size(); i++) {
            if (onlyItem != null && i != onlyItem) continue;
            if (piece.attachmentDelivered(i)) continue;
            MailPiece.Attachment a = piece.attachments().get(i);
            var plan = planOf(a);
            switch (plan.form()) {
                case EXACT -> {
                    ItemStack stack = deserializeExact(a);
                    if (stack == null) {
                        p.sendMessage("§c- " + a.display() + " could not be read on this server after all — it stays in escrow, unharmed.");
                    } else {
                        give(p, stack);
                        forms.put(i, MailPiece.FORM_EXACT);
                        p.sendMessage("§a- Delivered the exact original: " + a.display());
                        didSomething = true;
                    }
                }
                case COPY -> {
                    if (!takeCopies) {
                        printCopyChoice(p, piece, i, a, plan, args[1], label);
                    } else {
                        ItemStack stack = reconstruct(a, plan);
                        if (stack == null) {
                            p.sendMessage("§c- " + a.display() + " could not be rebuilt here after all — it stays in escrow, unharmed.");
                        } else {
                            give(p, stack);
                            forms.put(i, MailPiece.FORM_COPY);
                            for (String line : MailItems.crossingReport(a, plan, a.exactPlatform())) p.sendMessage("§e" + line);
                            p.sendMessage("§a- Took the crossed copy of " + a.display() + ". §7The exact original is spent.");
                            didSomething = true;
                        }
                    }
                }
                case HELD -> printHeldChoice(p, piece, i, a, args[1], label);
            }
        }
        if (!forms.isEmpty()) {
            mail.markItemsDelivered(p.getUniqueId(), piece.id(), forms, System.currentTimeMillis());
        }
        if (!didSomething && forms.isEmpty() && onlyItem == null) {
            p.sendMessage("§eNothing more to claim on that mail here.");
        }
    }

    /**
     * The settlement path (compensation ruling): per item, the
     * recipient takes the crossed copy PLUS book-value money
     * for what did not cross — or, for a held item, the item's
     * book value instead of the item — paid from the sender's
     * compensation fund, never past what the fund holds.
     * Two-step: the first run prints the full settlement
     * screen (parts, values, covered vs uncovered, and the
     * warning that taking money settles the WHOLE item) and
     * arms the confirm; the second identical run executes.
     * Declining is just not running it — the original stays in
     * escrow and the fund stays attached.
     */
    private void settle(Player p, MailPiece piece, String mailNo, Integer onlyItem, String label) {
        long now = System.currentTimeMillis();
        List<Integer> targets = new ArrayList<>();
        for (int i = 0; i < piece.attachments().size(); i++) {
            if (onlyItem != null && i != onlyItem) continue;
            if (piece.attachmentDelivered(i)) continue;
            var form = planOf(piece.attachments().get(i)).form();
            if (form == MailItems.Form.COPY || form == MailItems.Form.HELD) targets.add(i);
        }
        if (targets.isEmpty()) {
            p.sendMessage("§eNothing on that mail can be settled here — settlements are for crossed copies with losses and held items.");
            return;
        }
        int armItem = onlyItem == null ? -1 : onlyItem;
        SettleArm arm = settleArms.get(p.getUniqueId());
        if (arm == null || !arm.mailId().equals(piece.id()) || arm.itemIndex() != armItem || now > arm.expiresAtMillis()) {
            p.sendMessage("§6=== Settlement for mail from " + piece.fromName() + " ===");
            for (int idx : targets) {
                MailPiece.Attachment a = piece.attachments().get(idx);
                var plan = planOf(a);
                if (plan.form() == MailItems.Form.HELD) {
                    p.sendMessage("§c- [item " + (idx + 1) + "] " + MailItems.heldWarning(a));
                    printPartsWithCoverage(p, piece, lostPartsOf(a, plan));
                } else {
                    p.sendMessage("§e- [item " + (idx + 1) + "] " + a.display() + " — crossed copy + compensation for:");
                    printPartsWithCoverage(p, piece, lostPartsOf(a, plan));
                }
            }
            if (piece.attachments().size() > 1 && piece.fund() > 0) {
                p.sendMessage("§7The fund is shared across this mail's items — first settled, first covered.");
            }
            p.sendMessage("§cTaking money for any part of an item settles that whole item: the exact original is spent, and there is no later exact claim for it.");
            p.sendMessage("§eRun §f/" + label + " claim " + mailNo + " settle" + (onlyItem == null ? "" : " " + (onlyItem + 1)) + "§e again within 30 seconds to confirm — or do nothing, and everything stays in escrow.");
            settleArms.put(p.getUniqueId(), new SettleArm(piece.id(), armItem, now + 30_000L));
            return;
        }
        settleArms.remove(p.getUniqueId());
        for (int idx : targets) {
            MailPiece.Attachment a = piece.attachments().get(idx);
            var plan = planOf(a);
            boolean held = plan.form() == MailItems.Form.HELD;
            ItemStack stack = null;
            if (!held) {
                stack = reconstruct(a, plan);
                if (stack == null) {
                    p.sendMessage("§c- " + a.display() + " could not be rebuilt here after all — it stays in escrow, unspent and unharmed.");
                    continue;
                }
            }
            List<MailItems.PartValue> parts = lostPartsOf(a, plan);
            List<MailService.LostPart> lost = new ArrayList<>();
            parts.forEach(pv -> lost.add(new MailService.LostPart(pv.label(), pv.value())));
            var res = mail.settleItem(p.getUniqueId(), piece.id(), idx,
                    held ? MailPiece.FORM_COMPENSATED : MailPiece.FORM_COPY, lost, System.currentTimeMillis());
            if (!res.ok()) {
                p.sendMessage("§c- " + res.refusal());
                continue;
            }
            if (stack != null) give(p, stack);
            for (int j = 0; j < parts.size(); j++) {
                double paid = j < res.paidPerPart().size() ? res.paidPerPart().get(j) : 0;
                if (parts.get(j).value() > 0) {
                    p.sendMessage("§7  - " + parts.get(j).label() + ": paid " + fmt(paid) + " of " + fmt(parts.get(j).value()) + ".");
                }
            }
            p.sendMessage(held
                    ? "§a- Settled " + a.display() + " for " + fmt(res.paidTotal()) + " coin from the compensation fund. §7The item claim is spent."
                    : "§a- Took the crossed copy of " + a.display() + " plus " + fmt(res.paidTotal()) + " coin compensation. §7The exact original is spent.");
            if (res.fundReturnedToSender() > 0) {
                p.sendMessage("§7That completed the mail — the unspent compensation fund (" + fmt(res.fundReturnedToSender()) + ") went back to " + piece.fromName() + ".");
            }
        }
    }

    private MarketService market() { return plugin.service(); }

    /** This platform's plan for one attachment. */
    private MailItems.Plan planOf(MailPiece.Attachment a) {
        return MailItems.plan(a, platformTag,
                key -> Material.matchMaterial(key) != null,
                localEnchantKeys(), REAPPLIABLE_COMPONENTS);
    }

    private Set<String> localEnchantKeys() {
        Set<String> out = new java.util.HashSet<>();
        for (Enchantment e : io.papermc.paper.registry.RegistryAccess.registryAccess()
                .getRegistry(io.papermc.paper.registry.RegistryKey.ENCHANTMENT)) {
            out.add(EnchantItems.bookKeyOf(e));
        }
        return out;
    }

    private ItemStack deserializeExact(MailPiece.Attachment a) {
        if (a.exactData() == null) {
            // A plain attachment IS its exact form: key + count.
            Material mat = Material.matchMaterial(a.key());
            return mat == null ? null : new ItemStack(mat, a.count());
        }
        try {
            return ItemStack.deserializeBytes(Base64.getDecoder().decode(a.exactData()));
        } catch (RuntimeException unreadable) {
            return null; // never corrupt, never substitute: the escrow stands
        }
    }

    /** Rebuild a crossed copy from the portable form, applying exactly what the plan says carried. */
    private ItemStack reconstruct(MailPiece.Attachment a, MailItems.Plan plan) {
        Material mat = Material.matchMaterial(a.key());
        if (mat == null) return null;
        ItemStack stack = new ItemStack(mat, a.count());
        for (Map.Entry<String, Integer> e : a.enchants().entrySet()) {
            Enchantment ench = EnchantItems.resolve(e.getKey());
            if (ench != null) EnchantItems.setLevel(stack, ench, e.getValue());
        }
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            if (a.displayName() != null) meta.displayName(Component.text(a.displayName()));
            if (!a.lore().isEmpty()) {
                List<Component> lore = new ArrayList<>();
                a.lore().forEach(line -> lore.add(Component.text(line)));
                meta.lore(lore);
            }
            if (a.unbreakable()) meta.setUnbreakable(true);
            String cmd = a.components().get("custom_model_data");
            if (cmd != null && REAPPLIABLE_COMPONENTS.contains("custom_model_data")) {
                try { meta.setCustomModelData(Integer.parseInt(cmd)); } catch (NumberFormatException ignored) {}
            }
            if (meta instanceof Damageable dmg && mat.getMaxDurability() > 0 && a.damageFraction() > 0) {
                dmg.setDamage((int) Math.round(a.damageFraction() * mat.getMaxDurability()));
            }
            stack.setItemMeta(meta);
        }
        return stack;
    }

    private void give(Player p, ItemStack stack) {
        var leftover = p.getInventory().addItem(stack);
        leftover.values().forEach(it -> p.getWorld().dropItemNaturally(p.getLocation(), it));
    }

    // ------------------------------------------------------------ composing

    private void send(Player p, String[] args, String label) {
        if (args.length < 2) { p.sendMessage("§eUsage: /" + label + " send <player|npub> [message]"); return; }
        returnDraft(p); // a replaced draft hands its escrowed items back first
        Draft draft = new Draft();
        draft.targetRef = args[1];
        if (args.length > 2) draft.body = String.join(" ", java.util.Arrays.copyOfRange(args, 2, args.length));
        drafts.put(p.getUniqueId(), draft);
        p.sendMessage("§6Draft mail to §f" + args[1] + "§6. §f/" + label + " attach money <amount>§6, §f/" + label + " attach hand§6, then §f/" + label + " confirm§6 to send (§f/" + label + " cancel§6 scraps it).");
    }

    private void attach(Player p, String[] args, String label) {
        Draft draft = drafts.get(p.getUniqueId());
        if (draft == null) { p.sendMessage("§cNo draft — start one with /" + label + " send <player> [message]."); return; }
        if (args.length < 2) { p.sendMessage("§eUsage: /" + label + " attach money <amount> | attach hand | attach fund [amount]"); return; }
        switch (args[1].toLowerCase(Locale.ROOT)) {
            case "money" -> {
                if (args.length < 3) { p.sendMessage("§eUsage: /" + label + " attach money <amount>"); return; }
                try {
                    double amt = Double.parseDouble(args[2]);
                    if (amt <= 0) { p.sendMessage("§cAmount must be positive."); return; }
                    draft.money = amt;
                    p.sendMessage("§aDraft: " + fmt(amt) + " coin attached (debited at confirm).");
                } catch (NumberFormatException e) { p.sendMessage("§cNot an amount: " + args[2]); }
            }
            case "hand" -> {
                ItemStack hand = p.getInventory().getItemInMainHand();
                if (hand == null || hand.getType() == Material.AIR) { p.sendMessage("§cYour hand is empty."); return; }
                MailPiece.Attachment att = capture(hand);
                draft.attachments.add(att);
                draft.escrowed.add(hand.clone());
                p.getInventory().setItemInMainHand(null);
                p.sendMessage("§aDraft: attached " + att.display() + " (in escrow until confirm; cancel returns it).");
                if (MailItems.needsSendWarning(att)) sendWarning(p);
            }
            case "fund" -> {
                double estimate = MailItems.estimatedLoss(draft.attachments, quoteFn(), basisFn());
                if (args.length < 3) {
                    draft.fund = estimate;
                    p.sendMessage("§aDraft: compensation fund set to the full estimated crossing loss: " + fmt(estimate)
                            + " coin. It escrows from your balance at confirm, pays the recipient book value for anything that cannot cross, and whatever is unspent returns to you.");
                } else {
                    try {
                        double amt = Double.parseDouble(args[2]);
                        if (amt < 0) { p.sendMessage("§cThe fund must be 0 or more."); return; }
                        draft.fund = amt;
                        p.sendMessage("§aDraft: compensation fund " + fmt(amt) + " coin attached (estimated total crossing loss: " + fmt(estimate)
                                + (amt >= estimate ? " — fully covered." : " — the recipient will see what is covered and what is not before choosing.") + ")");
                    } catch (NumberFormatException e) { p.sendMessage("§cNot an amount: " + args[2]); }
                }
            }
            default -> p.sendMessage("§eUsage: /" + label + " attach money <amount> | attach hand | attach fund [amount]");
        }
    }

    private void sendWarning(Player p) {
        p.sendMessage("§eHeads up: that item carries components (enchants, names, or other data). Cross-version delivery is best-effort — the recipient will be told exactly what carried and what did not at claim, and the exact original stays claimable here until they take a copy. To cover losses, attach a compensation fund: /mail attach fund (defaults to the full estimated loss).");
    }

    private void confirm(Player p, String label) {
        Draft draft = drafts.get(p.getUniqueId());
        if (draft == null) { p.sendMessage("§cNo draft to send — /" + label + " send <player> [message] starts one."); return; }
        var res = mail.send(p.getUniqueId(), p.getName(), draft.targetRef, draft.body, draft.money, draft.fund,
                draft.attachments, plugin.dayIndex(), System.currentTimeMillis());
        if (!res.ok()) {
            returnDraft(p);
            drafts.remove(p.getUniqueId());
            p.sendMessage("§c" + res.refusal() + " (Draft scrapped; attached items returned.)");
            return;
        }
        drafts.remove(p.getUniqueId());
        if (res.componentWarning()) sendWarning(p);
        if (!draft.attachments.isEmpty()) {
            double estimate = MailItems.estimatedLoss(draft.attachments, quoteFn(), basisFn());
            if (estimate > 0) {
                p.sendMessage("§7Crossing estimate: up to §f" + fmt(estimate) + "§7 of attached value could fail to cross to another version. Compensation fund attached: §f"
                        + fmt(draft.fund) + "§7" + (draft.fund >= estimate ? " (full estimate covered)." : " (partial — the recipient sees covered vs uncovered parts before choosing)."));
            }
        }
        p.sendMessage("§aMail sent to §f" + res.piece().toName() + "§a — it delivers on any connected server.");
    }

    private void cancel(Player p) {
        if (!drafts.containsKey(p.getUniqueId())) { p.sendMessage("§eNo draft to cancel."); return; }
        returnDraft(p);
        p.sendMessage("§aDraft scrapped; attached items returned.");
    }

    /** Hand a draft's escrowed items back to the player (used by cancel/quit/replace/refusal paths). */
    private void returnDraft(Player p) {
        Draft draft = drafts.remove(p.getUniqueId());
        if (draft == null) return;
        for (ItemStack stack : draft.escrowed) give(p, stack);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        returnDraft(e.getPlayer());
    }

    /** Capture an item stack BOTH ways (§M17): the exact serialized stack (component-bearing only) + the portable logical form. */
    private MailPiece.Attachment capture(ItemStack stack) {
        String key = ItemKeys.keyOf(stack.getType().getKey().toString());
        int count = stack.getAmount();
        Map<String, Integer> enchants = new LinkedHashMap<>();
        EnchantItems.allOf(stack).forEach((ench, lvl) -> enchants.put(EnchantItems.bookKeyOf(ench), lvl));
        String displayName = null;
        List<String> lore = new ArrayList<>();
        double damageFraction = 0;
        boolean unbreakable = false;
        Map<String, String> components = new LinkedHashMap<>();
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            if (meta.hasDisplayName()) {
                displayName = PlainTextComponentSerializer.plainText().serialize(meta.displayName());
            }
            if (meta.hasLore()) {
                for (Component line : meta.lore()) lore.add(PlainTextComponentSerializer.plainText().serialize(line));
            }
            if (meta.isUnbreakable()) unbreakable = true;
            if (meta.hasCustomModelData()) components.put("custom_model_data", String.valueOf(meta.getCustomModelData()));
            if (meta instanceof Damageable dmg && stack.getType().getMaxDurability() > 0) {
                damageFraction = Math.min(1.0, Math.max(0.0, (double) dmg.getDamage() / stack.getType().getMaxDurability()));
            }
        }
        boolean plain = !stack.hasItemMeta();
        String exactData = null;
        if (!plain) {
            exactData = Base64.getEncoder().encodeToString(stack.serializeAsBytes());
        }
        String display = (displayName != null ? displayName : key) + " ×" + count;
        return new MailPiece.Attachment(key, count, enchants, displayName, lore, damageFraction,
                unbreakable, components, plain ? null : platformTag, exactData, display);
    }

    private static String fmt(double v) { return String.valueOf(Math.round(v * 100.0) / 100.0); }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            for (String s : List.of("inbox", "read", "claim", "send", "attach", "confirm", "cancel"))
                if (s.startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(s);
        } else if (args.length == 2 && args[0].equalsIgnoreCase("attach")) {
            for (String s : List.of("money", "hand", "fund")) if (s.startsWith(args[1].toLowerCase(Locale.ROOT))) out.add(s);
        } else if (args.length == 3 && args[0].equalsIgnoreCase("claim")) {
            for (String s : List.of("copy", "settle")) if (s.startsWith(args[2].toLowerCase(Locale.ROOT))) out.add(s);
        }
        return out;
    }
}
