package com.argutus.market.logic;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The /ehelp browser's data (§M20, 0.4.0 — GAP-17):
 * Divinity's help is a static listing — /ehelp with a page
 * number browses it, /ehelp &lt;command&gt; shows one
 * command's entry, /ehelp &lt;term&gt; &lt;page&gt; searches
 * it. This class is that listing plus the pure search and
 * pagination math; the command class renders.
 */
public final class HelpIndex {
    private HelpIndex() {}

    public record Entry(String name, String usage, String blurb, List<String> aliases) {}

    public static final int PAGE_SIZE = 10;

    /** The market's command set, Divinity-shaped (the parity doors first, then Argutus's own surfaces). */
    public static List<Entry> entries() {
        List<Entry> out = new ArrayList<>();
        out.add(new Entry("buy", "/buy <material> [amount|max]", "Buys a material from the market. No amount buys 1; max fills your free space for it. Buying in a faction's territory adds a small market tax to that faction (§M24).", List.of()));
        out.add(new Entry("sell", "/sell <material> [amount|max|all]", "Sells a material to the market. No amount sells 1; max/all sell everything you hold.", List.of()));
        out.add(new Entry("sellall", "/sellall [items,to,sell] [!items,to,not,sell]", "Sells everything tradeable in your inventory, or one comma list of it; a leading ! excludes the list instead.", List.of()));
        out.add(new Entry("handbuy", "/handbuy [amount|max]", "Buys more of the material in your hand (faction-territory market tax applies, §M24).", List.of("hb")));
        out.add(new Entry("handsell", "/handsell [amount|max|all]", "Sells the material in your hand.", List.of("hs")));
        out.add(new Entry("value", "/value <material> [amount]", "The buy and sell value of an amount of a material (1 when omitted).", List.of("val")));
        out.add(new Entry("handvalue", "/handvalue [amount|max]", "The value of the material in your hand — the whole held stack when the amount is omitted or max.", List.of("hv")));
        out.add(new Entry("information", "/information <material>", "Information about a material: book stock and its buy/sell prices.", List.of("materialinfo", "minfo", "iteminfo")));
        out.add(new Entry("handinformation", "/handinformation", "Information about the material in your hand.", List.of("handinfo")));
        out.add(new Entry("balance", "/balance [player]", "Your balance, or another player's.", List.of("bal", "cash", "money")));
        out.add(new Entry("sendcash", "/sendcash <player> <amount>", "Sends cash to another player.", List.of("pay", "transfer")));
        out.add(new Entry("listbalances", "/baltop [page]", "Lists users by their balances, richest first.", List.of("baltop", "bt", "listbal")));
        out.add(new Entry("listitems", "/search [item] [order] [page]", "Lists items in the market. Orders: alphabetical, price, stock — prefix + or - for direction.", List.of("search", "itemlist", "itemslist", "items", "find")));
        out.add(new Entry("xpbuy", "/xpbuy [amount|max]", "Buys experience points from the market.", List.of("xpb", "expbuy", "levelup")));
        out.add(new Entry("xpsell", "/xpsell [amount|max|all]", "Sells experience points to the market.", List.of("xps", "expsell", "leveldown")));
        out.add(new Entry("ebuy", "/ebuy <enchant> <levels>", "Buys enchant levels onto the item in your hand.", List.of("eb")));
        out.add(new Entry("esell", "/esell <enchant> [levels|max] | /esell max", "Sells enchant levels from the item in your hand; bare max sells every enchant on it.", List.of("es")));
        out.add(new Entry("esellall", "/esellall", "Sells every enchant on every item in your inventory.", List.of()));
        out.add(new Entry("evalue", "/evalue <enchant> <levels>", "The value of levels of an enchant.", List.of("ev")));
        out.add(new Entry("einfo", "/einfo <enchant>", "Information about an enchant: book stock and per-level prices.", List.of("ei")));
        out.add(new Entry("ehandvalue", "/ehandvalue", "The value of the enchants on the item in your hand.", List.of("ehv")));
        out.add(new Entry("ping", "/ping", "Pong!", List.of()));
        out.add(new Entry("ehelp", "/ehelp [command|page] [page]", "This help browser.", List.of("de")));
        out.add(new Entry("backupmarket", "/backupmarket [balance|info|buy|sell|gui]", "The market's own door: balance, item info, trades, and the GUI hub.", List.of()));
        out.add(new Entry("market", "/market [status|gui|mail|...]", "The market's status and admin surfaces.", List.of()));
        out.add(new Entry("mail", "/mail [inbox|read|send|...]", "Cross-server player mail — money, items, and compensation funds as attachments.", List.of()));
        out.add(new Entry("editbal", "/editbal [player] <amount>", "(Admin) Adjusts a balance by a delta — your own when no player is named.", List.of("adjustbal")));
        out.add(new Entry("setbal", "/setbal [player] <amount>", "(Admin) Sets a balance — your own when no player is named.", List.of("setcash", "setbalance")));
        out.add(new Entry("clearbal", "/clearbal [player]", "(Admin) Clears a balance — your own when no player is named.", List.of("clearcash")));
        out.add(new Entry("setvalue", "/setvalue <material> <price>", "(Admin) Re-anchors an item's book price (0 clears the override).", List.of("setprice")));
        out.add(new Entry("setstock", "/setstock <material> <qty>", "(Admin) Sets an item's book stock.", List.of("setquantity")));
        out.add(new Entry("esetvalue", "/esetvalue <enchant> <price>", "(Admin) Re-anchors an enchant's book price.", List.of("esetprice")));
        out.add(new Entry("esetstock", "/esetstock <enchant> <qty>", "(Admin) Sets an enchant's book stock.", List.of("esetquantity")));
        out.add(new Entry("banitem", "/banitem <material> <true|false>", "(Admin) Bans or unbans a material: a banned item does not trade.", List.of()));
        out.add(new Entry("banenchant", "/banenchant <enchant> <true|false>", "(Admin) Bans or unbans an enchant: a banned enchant does not trade.", List.of()));
        out.add(new Entry("reload", "/reload <materials|enchants|potions|entities|experience|config|all>", "(Admin) Reloads the named market data from disk.", List.of()));
        out.add(new Entry("save", "/save <materials|enchants|potions|entities|experience|config|all>", "(Admin) Saves the named market data to disk.", List.of()));
        return List.copyOf(out);
    }

    /** Find one entry by command name or alias (case-insensitive); null when there is none. */
    public static Entry find(List<Entry> entries, String name) {
        if (name == null) return null;
        String n = name.trim().toLowerCase(Locale.ROOT);
        for (Entry e : entries) {
            if (e.name().equals(n)) return e;
            for (String a : e.aliases()) if (a.equals(n)) return e;
        }
        return null;
    }

    /** Entries whose name, aliases, or blurb contain the term (case-insensitive). */
    public static List<Entry> search(List<Entry> entries, String term) {
        if (term == null || term.isBlank()) return entries;
        String t = term.trim().toLowerCase(Locale.ROOT);
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries) {
            if (e.name().contains(t) || e.blurb().toLowerCase(Locale.ROOT).contains(t)
                    || e.aliases().stream().anyMatch(a -> a.contains(t))) out.add(e);
        }
        return out;
    }

    /** Page count for a list at the browser's page size (always at least 1). */
    public static int pageCount(int size) {
        return Math.max(1, (size + PAGE_SIZE - 1) / PAGE_SIZE);
    }

    /** One 1-based page of a list, clamped into range. */
    public static <T> List<T> page(List<T> items, int page) {
        int pages = pageCount(items.size());
        int p = Math.max(1, Math.min(page, pages));
        int from = (p - 1) * PAGE_SIZE;
        int to = Math.min(items.size(), from + PAGE_SIZE);
        return from >= items.size() ? List.of() : items.subList(from, to);
    }
}
