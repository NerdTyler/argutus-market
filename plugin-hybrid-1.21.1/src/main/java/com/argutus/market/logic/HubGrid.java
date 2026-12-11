package com.argutus.market.logic;

import java.util.ArrayList;
import java.util.List;

/**
 * The market hub's layout language (§M13) — the standalone's own
 * port of the board players already know from the NPCs built-in
 * hub: a paged 36-tile grid under a header row (balance, sell
 * hand), a quantity view with buy/sell ladders, and a back tile.
 * Everything here is pure: grid construction, pagination, quote
 * formatting, and the click → action mapping (actions ride in the
 * tiles' last lore line as {@code §8am:...} ids, exactly the
 * hidden-lore discipline the NPCs hub uses). The Bukkit layer
 * (gui/MarketHub) only renders these tiles and translates clicks;
 * all trade judgement stays in MarketService.
 *
 * THE CONFIRM LAW differs from the NPCs hub on purpose: there, a
 * quantity click traded immediately. Here a quantity click JUDGES
 * and ARMS, and a confirm tile (slot 31) executes — the same
 * two-step law as every text door of this market.
 *
 * GATE-OFF (mirror mode): the builders take a tradingEnabled flag
 * and notice lines; with the gate off no confirm tile ever
 * renders, so the hub is browse-only by construction, and the
 * handler answers trade clicks with the mirror-mode refusal.
 */
public final class HubGrid {

    private HubGrid() {}

    public static final String TITLE_PREFIX = "§8Argutus Market";
    public static final String BOARD_TITLE = TITLE_PREFIX + " · Board";
    public static final String XP_TITLE = TITLE_PREFIX + " · Experience";
    public static final String ENCHANTS_TITLE = TITLE_PREFIX + " · Enchants";

    public static String itemTitle(String key) { return TITLE_PREFIX + " · " + key; }
    public static String enchantTitle(String key) { return TITLE_PREFIX + " · " + MarketServiceNames.enchantPath(key); }

    /** Item quantity ladder (the NPCs hub's {1, 8, 32, 64, 256, 640}). */
    public static final int[] QTYS = {1, 8, 32, 64, 256, 640};
    /** Enchant level ladder. */
    public static final int[] LEVEL_QTYS = {1, 2, 3, 4, 5};
    public static final int BOARD_PER_PAGE = 36;
    public static final long ARM_TTL_MILLIS = 30_000;

    // ------------------------------------------------------------ view model

    /** One rendered tile: slot, Bukkit material name (null ⇒ the PAPER placeholder), display name, lore. */
    public record Tile(int slot, String icon, String name, List<String> lore) {}

    /** One board row's data: a book key, its renderable icon (null ⇒ placeholder), book stock, unit quotes. */
    public record Entry(String key, String icon, double stock, Double buyUnit, Double sellUnit) {}

    /** A built view: the tiles to render, and the (clamped) page it shows of how many. */
    public record View(List<Tile> tiles, int page, int pages) {}

    /**
     * An armed quote — the GUI's two-step confirm state, the
     * mirror of the text doors' pending confirms. {@code action}
     * is one of buy|sell|xpbuy|xpsell|enchbuy|enchsell|sellhand|
     * sellall|enchall; {@code detail} carries the hand signature
     * or manifest for the aggregate actions.
     */
    /**
     * {@code tax}/{@code taxFactionName} (§M24): the faction
     * purchase fee judged on top of {@code total} for a buy arm,
     * so the confirm tile quotes the grand total honestly.
     * Execution re-judges at the buyer's location then.
     */
    public record Arm(String action, String key, int qty, double total, boolean realMoney, String detail, long expiresAtMillis,
                      double tax, String taxFactionName, double taxOwed) {
        public Arm(String action, String key, int qty, double total, boolean realMoney, String detail, long expiresAtMillis,
                   double tax, String taxFactionName) {
            this(action, key, qty, total, realMoney, detail, expiresAtMillis, tax, taxFactionName, 0);
        }
        public Arm(String action, String key, int qty, double total, boolean realMoney, String detail, long expiresAtMillis) {
            this(action, key, qty, total, realMoney, detail, expiresAtMillis, 0, null, 0);
        }
    }

    public enum TradeKind { BUY, SELL, XP_BUY, XP_SELL, ENCH_BUY, ENCH_SELL }

    /** The service call an arm maps to on confirm; null for the aggregate actions, which execute on their own paths. */
    public record TradePlan(TradeKind kind, String key, int qty) {}

    public enum Kind { NONE, OPEN_ITEM, PAGE, BUY_QTY, SELL_QTY, BUY_CUSTOM, SELL_CUSTOM, CONFIRM, BACK,
        SELL_HAND, SELL_ALL, OPEN_XP, XP_BUY_QTY, XP_SELL_QTY, XP_BUY_CUSTOM, XP_SELL_CUSTOM,
        OPEN_ENCHANTS, OPEN_ENCHANT, ENCH_BUY_QTY, ENCH_SELL_QTY, ENCH_BUY_CUSTOM, ENCH_SELL_CUSTOM, ENCH_ALL }

    /** A parsed click: the kind, the book key it names (if any), a quantity (qty clicks), a page delta (paging). */
    public record Action(Kind kind, String key, int qty, int delta) {
        public static Action none() { return new Action(Kind.NONE, null, 0, 0); }
    }

    // ------------------------------------------------------------ click → action mapping

    private static String id(String code) { return "§8am:" + code; }

    /**
     * Read the action off a clicked tile's lore (the LAST line
     * carries the id; the scan tolerates tiles built by older
     * renders). Foreign or id-less lore maps to NONE.
     */
    public static Action parseAction(List<String> lore) {
        if (lore == null) return Action.none();
        String code = null;
        for (String line : lore) {
            if (line != null && line.startsWith("§8am:")) code = line.substring("§8am:".length());
        }
        if (code == null || code.isBlank()) return Action.none();
        try {
            if (code.startsWith("item:")) return new Action(Kind.OPEN_ITEM, code.substring(5), 0, 0);
            if (code.startsWith("enchitem:")) return new Action(Kind.OPEN_ENCHANT, code.substring(9), 0, 0);
            if (code.equals("pg:prev")) return new Action(Kind.PAGE, null, 0, -1);
            if (code.equals("pg:next")) return new Action(Kind.PAGE, null, 0, 1);
            if (code.equals("confirm")) return new Action(Kind.CONFIRM, null, 0, 0);
            if (code.equals("back")) return new Action(Kind.BACK, null, 0, 0);
            if (code.equals("sellhand")) return new Action(Kind.SELL_HAND, null, 0, 0);
            if (code.equals("sellall")) return new Action(Kind.SELL_ALL, null, 0, 0);
            if (code.equals("xp")) return new Action(Kind.OPEN_XP, null, 0, 0);
            if (code.equals("ench")) return new Action(Kind.OPEN_ENCHANTS, null, 0, 0);
            if (code.equals("enchall")) return new Action(Kind.ENCH_ALL, null, 0, 0);
            if (code.equals("buy:custom")) return new Action(Kind.BUY_CUSTOM, null, 0, 0);
            if (code.equals("sell:custom")) return new Action(Kind.SELL_CUSTOM, null, 0, 0);
            if (code.equals("xpbuy:custom")) return new Action(Kind.XP_BUY_CUSTOM, null, 0, 0);
            if (code.equals("xpsell:custom")) return new Action(Kind.XP_SELL_CUSTOM, null, 0, 0);
            if (code.equals("enchbuy:custom")) return new Action(Kind.ENCH_BUY_CUSTOM, null, 0, 0);
            if (code.equals("enchsell:custom")) return new Action(Kind.ENCH_SELL_CUSTOM, null, 0, 0);
            if (code.startsWith("buy:")) return new Action(Kind.BUY_QTY, null, Integer.parseInt(code.substring(4)), 0);
            if (code.startsWith("sell:")) return new Action(Kind.SELL_QTY, null, Integer.parseInt(code.substring(5)), 0);
            if (code.startsWith("xpbuy:")) return new Action(Kind.XP_BUY_QTY, null, Integer.parseInt(code.substring(6)), 0);
            if (code.startsWith("xpsell:")) return new Action(Kind.XP_SELL_QTY, null, Integer.parseInt(code.substring(7)), 0);
            if (code.startsWith("enchbuy:")) return new Action(Kind.ENCH_BUY_QTY, null, Integer.parseInt(code.substring(8)), 0);
            if (code.startsWith("enchsell:")) return new Action(Kind.ENCH_SELL_QTY, null, Integer.parseInt(code.substring(9)), 0);
        } catch (NumberFormatException badId) {
            return Action.none();
        }
        return Action.none();
    }

    /** The trade an arm executes on confirm; null for sellhand / sellall / enchall (their own two-click paths). */
    public static TradePlan planFor(Arm arm) {
        if (arm == null) return null;
        return switch (arm.action()) {
            case "buy" -> new TradePlan(TradeKind.BUY, arm.key(), arm.qty());
            case "sell" -> new TradePlan(TradeKind.SELL, arm.key(), arm.qty());
            case "xpbuy" -> new TradePlan(TradeKind.XP_BUY, arm.key(), arm.qty());
            case "xpsell" -> new TradePlan(TradeKind.XP_SELL, arm.key(), arm.qty());
            case "enchbuy" -> new TradePlan(TradeKind.ENCH_BUY, arm.key(), arm.qty());
            case "enchsell" -> new TradePlan(TradeKind.ENCH_SELL, arm.key(), arm.qty());
            default -> null;
        };
    }

    public static boolean armLive(Arm arm, long nowMillis) {
        return arm != null && arm.expiresAtMillis() > nowMillis;
    }

    /** Whether the live arm is exactly this aggregate action + detail (the sell-hand / sell-all / strip-all second click). */
    public static boolean armMatches(Arm arm, String action, String detail, long nowMillis) {
        return armLive(arm, nowMillis) && arm.action().equals(action)
                && (detail == null ? arm.detail() == null : detail.equals(arm.detail()));
    }

    // ------------------------------------------------------------ pagination (the NPCs GuiSteps math)

    public static int pageCount(int total, int perPage) {
        return Math.max(1, (int) Math.ceil((double) total / perPage));
    }

    public static int clampPage(int page, int total, int perPage) {
        return Math.max(0, Math.min(page, pageCount(total, perPage) - 1));
    }

    public static int pageStart(int page, int perPage) { return page * perPage; }

    public static int pageEnd(int page, int total, int perPage) { return Math.min(total, pageStart(page, perPage) + perPage); }

    // ------------------------------------------------------------ the board

    /**
     * The main board (54 slots): XP tile at 0, enchant tile at 1,
     * the balance header at 4, sell-all at 7, sell-hand at 8, the
     * paged item grid at 9–44, paging at 45/46, back (close) at 49.
     * Header lore (incl. the gate-off notice) is the handler's to
     * compose — the state wording lives with the service.
     */
    public static View board(List<Entry> entries, int requestedPage,
                             String balanceName, List<String> balanceLore,
                             Entry xpEntry, boolean enchantsPresent,
                             String emptyText) {
        List<Tile> tiles = new ArrayList<>();
        if (xpEntry != null) {
            tiles.add(new Tile(0, "EXPERIENCE_BOTTLE", "§dExperience market", List.of(
                    "§7Buy §f" + fmt(xpEntry.buyUnit()) + " §7· Sell §f" + fmt(xpEntry.sellUnit()) + " §7per point",
                    "§7Book stock §f" + (long) Math.floor(xpEntry.stock()) + " points",
                    "§aClick to trade XP",
                    id("xp"))));
        }
        if (enchantsPresent) {
            tiles.add(new Tile(1, "ENCHANTED_BOOK", "§dEnchant market", List.of(
                    "§7Buy and sell enchant levels on the item in your hand",
                    "§aClick to open",
                    id("ench"))));
        }
        tiles.add(new Tile(4, "GOLD_INGOT", balanceName, balanceLore));
        tiles.add(new Tile(7, "CHEST", "§eSell all", List.of(
                "§7Sell everything tradeable in your inventory at the book sell prices",
                "§7Exclusions (§f!<item>§7) need the §f/sellall§7 text command",
                "§7First click quotes, second click confirms",
                id("sellall"))));
        tiles.add(new Tile(8, "HOPPER", "§eSell hand", List.of(
                "§7Sell the stack in your main hand at the book sell price",
                "§7First click quotes, second click confirms",
                id("sellhand"))));
        int total = entries.size();
        int pages = pageCount(total, BOARD_PER_PAGE);
        int page = clampPage(requestedPage, total, BOARD_PER_PAGE);
        if (total == 0) {
            tiles.add(new Tile(22, "PAPER", "§7" + emptyText, List.of()));
        } else {
            for (int i = pageStart(page, BOARD_PER_PAGE); i < pageEnd(page, total, BOARD_PER_PAGE); i++) {
                Entry e = entries.get(i);
                tiles.add(new Tile(9 + (i - pageStart(page, BOARD_PER_PAGE)), e.icon(), "§e" + e.key(), List.of(
                        "§7Book stock §f" + (long) Math.floor(e.stock()),
                        "§7Buy §f" + fmt(e.buyUnit()) + " §7· Sell §f" + fmt(e.sellUnit()),
                        "§aClick for quantities",
                        id("item:" + e.key()))));
            }
        }
        addPaging(tiles, page, pages);
        tiles.add(new Tile(49, "ARROW", "§7Back", List.of(id("back"))));
        return new View(List.copyOf(tiles), page, pages);
    }

    private static void addPaging(List<Tile> tiles, int page, int pages) {
        if (pages <= 1) return;
        if (page > 0) tiles.add(new Tile(45, "ARROW", "§ePrev page",
                List.of("§7Page " + (page + 1) + " of " + pages, id("pg:prev"))));
        if (page < pages - 1) tiles.add(new Tile(46, "ARROW", "§eNext page",
                List.of("§7Page " + (page + 1) + " of " + pages, id("pg:next"))));
    }

    // ------------------------------------------------------------ the quantity view (items)

    /**
     * The item quantity view (45 slots): header at 4, the buy
     * ladder at 9–14, the sell ladder at 18–23, custom amounts at
     * 27/29, the confirm tile at 31 when a live arm belongs to
     * this view (never when the trading gate is off), back at 40.
     */
    public static View quantities(Entry e, String balanceLine, Arm arm, boolean tradingEnabled, List<String> noticeLore) {
        List<Tile> tiles = new ArrayList<>();
        List<String> head = new ArrayList<>(List.of(
                "§7Book stock §f" + (long) Math.floor(e.stock()),
                "§7Buy §f" + fmt(e.buyUnit()) + " §7· Sell §f" + fmt(e.sellUnit()),
                balanceLine));
        head.addAll(noticeLore);
        tiles.add(new Tile(4, e.icon(), "§e" + e.key(), List.copyOf(head)));
        for (int i = 0; i < QTYS.length; i++) {
            tiles.add(new Tile(9 + i, "EMERALD", "§aBuy " + QTYS[i], List.of(
                    "§7At the book buy price (the book moves as it trades)",
                    id("buy:" + QTYS[i]))));
            tiles.add(new Tile(18 + i, "REDSTONE", "§cSell " + QTYS[i], List.of(
                    "§7From your inventory, at the book sell price (daily cap applies)",
                    id("sell:" + QTYS[i]))));
        }
        tiles.add(new Tile(27, "EMERALD", "§aBuy custom…", List.of(
                "§7Type any quantity in chat — at the book buy price", id("buy:custom"))));
        tiles.add(new Tile(29, "REDSTONE", "§cSell custom…", List.of(
                "§7Type any quantity in chat — at the book sell price", id("sell:custom"))));
        Tile confirm = confirmTile(arm, tradingEnabled, "buy", "sell", e.key(),
                q -> "§aConfirm: Buy " + q + "× " + e.key(),
                q -> "§cConfirm: Sell " + q + "× " + e.key());
        if (confirm != null) tiles.add(confirm);
        tiles.add(new Tile(40, "ARROW", "§7Back", List.of(id("back"))));
        return new View(List.copyOf(tiles), 0, 1);
    }

    // ------------------------------------------------------------ the XP view

    /** The XP view (45 slots): the item quantity view's shape, on experience points. */
    public static View xpView(Entry xp, int playerPoints, String balanceLine, Arm arm, boolean tradingEnabled, List<String> noticeLore) {
        List<Tile> tiles = new ArrayList<>();
        List<String> head = new ArrayList<>(List.of(
                "§7Book stock §f" + (long) Math.floor(xp.stock()) + " points",
                "§7Buy §f" + fmt(xp.buyUnit()) + " §7· Sell §f" + fmt(xp.sellUnit()) + " §7per point",
                "§7Your XP: §f" + playerPoints + " points",
                balanceLine));
        head.addAll(noticeLore);
        tiles.add(new Tile(4, "EXPERIENCE_BOTTLE", "§dExperience", List.copyOf(head)));
        for (int i = 0; i < QTYS.length; i++) {
            tiles.add(new Tile(9 + i, "EMERALD", "§aBuy " + QTYS[i] + " XP", List.of(
                    "§7At the book buy price (the book moves as it trades)",
                    id("xpbuy:" + QTYS[i]))));
            tiles.add(new Tile(18 + i, "REDSTONE", "§cSell " + QTYS[i] + " XP", List.of(
                    "§7From your XP bar, at the book sell price (daily cap applies)",
                    id("xpsell:" + QTYS[i]))));
        }
        tiles.add(new Tile(27, "EMERALD", "§aBuy custom…", List.of(
                "§7Type any amount in chat — at the book buy price", id("xpbuy:custom"))));
        tiles.add(new Tile(29, "REDSTONE", "§cSell custom…", List.of(
                "§7Type any amount in chat — at the book sell price", id("xpsell:custom"))));
        Tile confirm = confirmTile(arm, tradingEnabled, "xpbuy", "xpsell", xp.key(),
                q -> "§aConfirm: Buy " + q + " XP",
                q -> "§cConfirm: Sell " + q + " XP");
        if (confirm != null) tiles.add(confirm);
        tiles.add(new Tile(40, "ARROW", "§7Back", List.of(id("back"))));
        return new View(List.copyOf(tiles), 0, 1);
    }

    // ------------------------------------------------------------ the enchant board (§M15)

    /**
     * The enchant board (54 slots): the held-item summary at 4,
     * strip-all at 8, the paged enchant grid at 9–44 (per-level
     * quotes), paging at 45/46, back at 49. The held tile's
     * content is the handler's (it reads the live hand).
     */
    public static View enchantBoard(List<Entry> entries, int requestedPage, Tile heldTile) {
        List<Tile> tiles = new ArrayList<>();
        tiles.add(heldTile);
        tiles.add(new Tile(8, "REDSTONE_BLOCK", "§cStrip all enchants", List.of(
                "§7Sell every enchant on the held item (§f/esellall§7)",
                "§7First click quotes, second click confirms",
                id("enchall"))));
        int total = entries.size();
        int pages = pageCount(total, BOARD_PER_PAGE);
        int page = clampPage(requestedPage, total, BOARD_PER_PAGE);
        if (total == 0) {
            tiles.add(new Tile(22, "PAPER", "§7No enchants are priced in the book yet", List.of()));
        } else {
            for (int i = pageStart(page, BOARD_PER_PAGE); i < pageEnd(page, total, BOARD_PER_PAGE); i++) {
                Entry e = entries.get(i);
                tiles.add(new Tile(9 + (i - pageStart(page, BOARD_PER_PAGE)), e.icon(),
                        "§d" + MarketServiceNames.enchantPath(e.key()), List.of(
                        "§7Per level — Buy §f" + fmt(e.buyUnit()) + " §7· Sell §f" + fmt(e.sellUnit()),
                        "§7Book stock §f" + (long) Math.floor(e.stock()) + " levels",
                        "§aClick for levels",
                        id("enchitem:" + e.key()))));
            }
        }
        addPaging(tiles, page, pages);
        tiles.add(new Tile(49, "ARROW", "§7Back", List.of(id("back"))));
        return new View(List.copyOf(tiles), page, pages);
    }

    /** The enchant quantity view (45 slots): levels ladders at 9–13 / 18–22, custom at 27/29, confirm at 31, back at 40. */
    public static View enchantQuantities(Entry e, int heldLevel, int maxLevel, String balanceLine, Arm arm, boolean tradingEnabled, List<String> noticeLore) {
        List<Tile> tiles = new ArrayList<>();
        List<String> head = new ArrayList<>(List.of(
                "§7Per level — Buy §f" + fmt(e.buyUnit()) + " §7· Sell §f" + fmt(e.sellUnit()),
                "§7Book stock §f" + (long) Math.floor(e.stock()) + " levels",
                "§7On your held item: §f" + heldLevel + " §7of max §f" + maxLevel,
                balanceLine));
        head.addAll(noticeLore);
        tiles.add(new Tile(4, e.icon(), "§d" + MarketServiceNames.enchantPath(e.key()), List.copyOf(head)));
        for (int i = 0; i < LEVEL_QTYS.length; i++) {
            tiles.add(new Tile(9 + i, "EMERALD", "§aBuy " + LEVEL_QTYS[i] + (LEVEL_QTYS[i] == 1 ? " level" : " levels"), List.of(
                    "§7Adds levels to the held item, at the book buy price",
                    id("enchbuy:" + LEVEL_QTYS[i]))));
            tiles.add(new Tile(18 + i, "REDSTONE", "§cSell " + LEVEL_QTYS[i] + (LEVEL_QTYS[i] == 1 ? " level" : " levels"), List.of(
                    "§7Strips levels from the held item, at the book sell price (daily cap applies)",
                    id("enchsell:" + LEVEL_QTYS[i]))));
        }
        tiles.add(new Tile(27, "EMERALD", "§aBuy custom…", List.of(
                "§7Type any level count in chat — at the book buy price", id("enchbuy:custom"))));
        tiles.add(new Tile(29, "REDSTONE", "§cSell custom…", List.of(
                "§7Type any level count in chat — at the book sell price", id("enchsell:custom"))));
        String path = MarketServiceNames.enchantPath(e.key());
        Tile confirm = confirmTile(arm, tradingEnabled, "enchbuy", "enchsell", e.key(),
                q -> "§aConfirm: Buy " + q + " level(s) of " + path,
                q -> "§cConfirm: Sell " + q + " level(s) of " + path);
        if (confirm != null) tiles.add(confirm);
        tiles.add(new Tile(40, "ARROW", "§7Back", List.of(id("back"))));
        return new View(List.copyOf(tiles), 0, 1);
    }

    // ------------------------------------------------------------ shared bits

    /**
     * The confirm tile for a quantity view: renders only when the
     * gate is on AND a live-shaped arm (right actions, right key)
     * belongs to this view. The expiry itself is the handler's
     * check at click time — the tile renders the ARMED quote.
     */
    private static Tile confirmTile(Arm arm, boolean tradingEnabled, String buyAction, String sellAction, String key,
                                    java.util.function.IntFunction<String> buyName,
                                    java.util.function.IntFunction<String> sellName) {
        if (!tradingEnabled || arm == null || !key.equals(arm.key())) return null;
        boolean buy = arm.action().equals(buyAction);
        boolean sell = arm.action().equals(sellAction);
        if (!buy && !sell) return null;
        java.util.List<String> lore = new java.util.ArrayList<>();
        lore.add("§7Total §f" + fmt(arm.total()) + (arm.realMoney() ? "" : " §7in backup credit"));
        if (buy && arm.tax() > 0) {
            lore.add("§7+ §f" + fmt(arm.tax()) + " §7market tax to §f" + arm.taxFactionName()
                    + " §7= §f" + fmt(arm.total() + arm.tax()));
        }
        if (buy && arm.taxOwed() > 0) {
            lore.add("§7+ §f" + fmt(arm.taxOwed()) + " §7market tax owed to §f" + arm.taxFactionName());
            lore.add("§7(collected from your real balance when real money returns)");
        }
        lore.add("§7Second step — this executes the trade at the live book.");
        lore.add("§7Pick another quantity to change your mind.");
        lore.add(id("confirm"));
        return new Tile(31, buy ? "EMERALD_BLOCK" : "REDSTONE_BLOCK",
                (buy ? buyName : sellName).apply(arm.qty()),
                List.copyOf(lore));
    }

    /** Money formatting, the market's one shape (two decimals under 1000, whole above). */
    public static String fmt(Double v) {
        if (v == null) return "—";
        return fmt(v.doubleValue());
    }

    public static String fmt(double v) {
        // The market's one money shape — identical to the text doors' fmt.
        return String.valueOf(Math.round(v * 100.0) / 100.0);
    }

    /**
     * The enchant-path helper kept beside the grid so this class
     * stays free of a service dependency in its signatures — it
     * mirrors MarketService.enchantPathOf exactly.
     */
    static final class MarketServiceNames {
        private MarketServiceNames() {}
        static String enchantPath(String key) {
            return key != null && key.startsWith("enchant:") ? key.substring("enchant:".length()) : key;
        }
    }
}
