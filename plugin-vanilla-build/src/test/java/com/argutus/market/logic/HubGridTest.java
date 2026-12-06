package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hub's layout language (§M13): pagination, board/quantity/
 * XP/enchant rendering from fixture entries, the click → action
 * mapping, the arm → trade-plan mapping, and the gate-off
 * browse-only shape (no confirm tile ever renders with the
 * trading gate off).
 */
class HubGridTest {

    private static HubGrid.Entry entry(String key, String icon, double stock, double buy, double sell) {
        return new HubGrid.Entry(key, icon, stock, buy, sell);
    }

    private static List<HubGrid.Entry> entries(int n) {
        List<HubGrid.Entry> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(entry(String.format("ITEM_%02d", i), "STONE", 100 + i, 2.0, 1.5));
        return out;
    }

    private static HubGrid.Tile tileAt(HubGrid.View v, int slot) {
        return v.tiles().stream().filter(t -> t.slot() == slot).findFirst().orElse(null);
    }

    private static HubGrid.Action actionOf(HubGrid.Tile t) {
        return HubGrid.parseAction(t.lore());
    }

    // ------------------------------------------------------------ pagination

    @Test
    void paginationMath() {
        assertEquals(1, HubGrid.pageCount(0, 36));
        assertEquals(1, HubGrid.pageCount(36, 36));
        assertEquals(2, HubGrid.pageCount(37, 36));
        assertEquals(2, HubGrid.pageCount(72, 36));
        assertEquals(3, HubGrid.pageCount(73, 36));
        assertEquals(0, HubGrid.clampPage(-3, 100, 36));
        assertEquals(2, HubGrid.clampPage(9, 100, 36));
        assertEquals(36, HubGrid.pageStart(1, 36));
        assertEquals(40, HubGrid.pageEnd(1, 40, 36));
    }

    // ------------------------------------------------------------ the board

    @Test
    void boardRendersHeaderGridAndPaging() {
        HubGrid.Entry xp = entry(MARKER_XP, "EXPERIENCE_BOTTLE", 5000, 0.06, 0.04);
        HubGrid.View v = HubGrid.board(entries(40), 0, "§6Your balance", List.of("§7Balance §f10.0"), xp, true, "empty");
        assertEquals(2, v.pages());
        assertEquals(0, v.page());
        // Header row: XP tile, enchant tile, balance, sell-all, sell-hand, back.
        assertEquals(HubGrid.Kind.OPEN_XP, actionOf(tileAt(v, 0)).kind());
        assertEquals(HubGrid.Kind.OPEN_ENCHANTS, actionOf(tileAt(v, 1)).kind());
        assertEquals("§6Your balance", tileAt(v, 4).name());
        assertEquals(HubGrid.Kind.SELL_ALL, actionOf(tileAt(v, 7)).kind());
        assertEquals(HubGrid.Kind.SELL_HAND, actionOf(tileAt(v, 8)).kind());
        assertEquals(HubGrid.Kind.BACK, actionOf(tileAt(v, 49)).kind());
        // Grid: 36 tiles at 9..44, first entry first.
        assertEquals("§eITEM_00", tileAt(v, 9).name());
        assertEquals("§eITEM_35", tileAt(v, 44).name());
        assertEquals(HubGrid.Kind.OPEN_ITEM, actionOf(tileAt(v, 9)).kind());
        assertEquals("ITEM_00", actionOf(tileAt(v, 9)).key());
        // Paging: next only on page 0 of 2.
        assertNull(tileAt(v, 45));
        assertEquals(HubGrid.Kind.PAGE, actionOf(tileAt(v, 46)).kind());
        assertEquals(1, actionOf(tileAt(v, 46)).delta());

        HubGrid.View p2 = HubGrid.board(entries(40), 1, "§6Your balance", List.of(), xp, true, "empty");
        assertEquals(1, p2.page());
        assertEquals("§eITEM_36", tileAt(p2, 9).name());
        assertEquals("§eITEM_39", tileAt(p2, 12).name());
        assertNull(tileAt(p2, 13));
        assertEquals(-1, actionOf(tileAt(p2, 45)).delta());
        assertNull(tileAt(p2, 46));
    }

    @Test
    void boardQuotesRenderAndPlaceholderKeepsItsAction() {
        HubGrid.Entry priced = entry("DIAMOND", "DIAMOND", 12.9, 50.0, 45.0);
        HubGrid.Entry ghost = entry("neomod:gear", null, 100, 2.5, 2.0);
        HubGrid.View v = HubGrid.board(List.of(priced, ghost), 0, "§6Your balance", List.of(), null, false, "empty");
        HubGrid.Tile d = tileAt(v, 9);
        assertEquals("DIAMOND", d.icon());
        assertTrue(d.lore().contains("§7Book stock §f12"));
        assertTrue(d.lore().contains("§7Buy §f50.0 §7· Sell §f45.0"));
        HubGrid.Tile g = tileAt(v, 10);
        assertNull(g.icon()); // the renderer maps null to the PAPER placeholder
        assertEquals("§eneomod:gear", g.name());
        assertTrue(g.lore().contains("§7Buy §f2.5 §7· Sell §f2.0"));
        HubGrid.Action a = actionOf(g);
        assertEquals(HubGrid.Kind.OPEN_ITEM, a.kind());
        assertEquals("neomod:gear", a.key()); // still tradeable by click
        // No XP tile when the XP entry is absent; no enchant tile when told none.
        assertNull(tileAt(v, 0));
        assertNull(tileAt(v, 1));
    }

    @Test
    void emptyBoardShowsTheEmptyTile() {
        HubGrid.View v = HubGrid.board(List.of(), 0, "§6Your balance", List.of(), null, false, "The book is empty");
        assertEquals(1, v.pages());
        HubGrid.Tile t = tileAt(v, 22);
        assertEquals("PAPER", t.icon());
        assertEquals("§7The book is empty", t.name());
    }

    // ------------------------------------------------------------ quantity view + confirm law

    @Test
    void quantityViewLaddersAndCustomTiles() {
        HubGrid.Entry e = entry("DIAMOND", "DIAMOND", 12, 50.0, 45.0);
        HubGrid.View v = HubGrid.quantities(e, "§7Your balance §f10.0", null, true, List.of());
        assertEquals("§eDIAMOND", tileAt(v, 4).name());
        int[] slots = {9, 10, 11, 12, 13, 14};
        for (int i = 0; i < slots.length; i++) {
            HubGrid.Action a = actionOf(tileAt(v, slots[i]));
            assertEquals(HubGrid.Kind.BUY_QTY, a.kind());
            assertEquals(HubGrid.QTYS[i], a.qty());
            HubGrid.Action s = actionOf(tileAt(v, slots[i] + 9));
            assertEquals(HubGrid.Kind.SELL_QTY, s.kind());
            assertEquals(HubGrid.QTYS[i], s.qty());
        }
        assertEquals(HubGrid.Kind.BUY_CUSTOM, actionOf(tileAt(v, 27)).kind());
        assertEquals(HubGrid.Kind.SELL_CUSTOM, actionOf(tileAt(v, 29)).kind());
        assertEquals(HubGrid.Kind.BACK, actionOf(tileAt(v, 40)).kind());
        assertNull(tileAt(v, 31)); // nothing armed → no confirm tile
    }

    @Test
    void confirmTileAppearsOnlyForALiveMatchingArmWithTheGateOn() {
        HubGrid.Entry e = entry("DIAMOND", "DIAMOND", 12, 50.0, 45.0);
        HubGrid.Arm buy = new HubGrid.Arm("buy", "DIAMOND", 32, 1600.0, true, null, Long.MAX_VALUE);
        HubGrid.View v = HubGrid.quantities(e, "bal", buy, true, List.of());
        HubGrid.Tile c = tileAt(v, 31);
        assertEquals("EMERALD_BLOCK", c.icon());
        assertEquals("§aConfirm: Buy 32× DIAMOND", c.name());
        assertTrue(c.lore().stream().anyMatch(l -> l.contains("1600.0")));
        assertEquals(HubGrid.Kind.CONFIRM, actionOf(c).kind());

        HubGrid.Arm sell = new HubGrid.Arm("sell", "DIAMOND", 8, 360.0, false, null, Long.MAX_VALUE);
        HubGrid.View vs = HubGrid.quantities(e, "bal", sell, true, List.of());
        assertEquals("REDSTONE_BLOCK", tileAt(vs, 31).icon());
        assertEquals("§cConfirm: Sell 8× DIAMOND", tileAt(vs, 31).name());
        assertTrue(tileAt(vs, 31).lore().stream().anyMatch(l -> l.contains("backup credit")));

        // Another item's arm does not leak into this view.
        HubGrid.Arm other = new HubGrid.Arm("buy", "EMERALD", 1, 5.0, true, null, Long.MAX_VALUE);
        assertNull(tileAt(HubGrid.quantities(e, "bal", other, true, List.of()), 31));
        // Aggregate arms never render a confirm tile here.
        HubGrid.Arm all = new HubGrid.Arm("sellall", "", 0, 5.0, true, "DIAMOND=1", Long.MAX_VALUE);
        assertNull(tileAt(HubGrid.quantities(e, "bal", all, true, List.of()), 31));
    }

    @Test
    void gateOffRendersNoConfirmTileAnywhere() {
        HubGrid.Entry e = entry("DIAMOND", "DIAMOND", 12, 50.0, 45.0);
        HubGrid.Arm buy = new HubGrid.Arm("buy", "DIAMOND", 32, 1600.0, true, null, Long.MAX_VALUE);
        assertNull(tileAt(HubGrid.quantities(e, "bal", buy, false, List.of("§cTrading is OFF")), 31));
        HubGrid.Arm xpArm = new HubGrid.Arm("xpbuy", MARKER_XP, 64, 3.2, true, null, Long.MAX_VALUE);
        HubGrid.Entry xp = entry(MARKER_XP, "EXPERIENCE_BOTTLE", 5000, 0.06, 0.04);
        assertNull(tileAt(HubGrid.xpView(xp, 100, "bal", xpArm, false, List.of()), 31));
        HubGrid.Arm enchArm = new HubGrid.Arm("enchbuy", "enchant:sharpness", 2, 100.0, true, null, Long.MAX_VALUE);
        HubGrid.Entry ench = entry("enchant:sharpness", "ENCHANTED_BOOK", 100, 50.0, 45.0);
        assertNull(tileAt(HubGrid.enchantQuantities(ench, 0, 5, "bal", enchArm, false, List.of()), 31));
    }

    // ------------------------------------------------------------ XP view

    @Test
    void xpViewMapping() {
        HubGrid.Entry xp = entry(MARKER_XP, "EXPERIENCE_BOTTLE", 5000, 0.06, 0.04);
        HubGrid.View v = HubGrid.xpView(xp, 321, "§7Your balance §f10.0", null, true, List.of());
        HubGrid.Tile head = tileAt(v, 4);
        assertEquals("EXPERIENCE_BOTTLE", head.icon());
        assertTrue(head.lore().contains("§7Your XP: §f321 points"));
        assertEquals(HubGrid.Kind.XP_BUY_QTY, actionOf(tileAt(v, 9)).kind());
        assertEquals(1, actionOf(tileAt(v, 9)).qty());
        assertEquals(HubGrid.Kind.XP_SELL_QTY, actionOf(tileAt(v, 18)).kind());
        assertEquals(HubGrid.Kind.XP_BUY_CUSTOM, actionOf(tileAt(v, 27)).kind());
        assertEquals(HubGrid.Kind.XP_SELL_CUSTOM, actionOf(tileAt(v, 29)).kind());
        HubGrid.Arm arm = new HubGrid.Arm("xpsell", MARKER_XP, 64, 2.56, false, null, Long.MAX_VALUE);
        HubGrid.View armed = HubGrid.xpView(xp, 321, "bal", arm, true, List.of());
        assertEquals("§cConfirm: Sell 64 XP", tileAt(armed, 31).name());
    }

    // ------------------------------------------------------------ enchant views (§M15)

    @Test
    void enchantBoardRendersPerLevelQuotesAndStripTile() {
        HubGrid.Tile held = new HubGrid.Tile(4, "DIAMOND_SWORD", "§eDIAMOND_SWORD", List.of("§7sharpness §f3"));
        HubGrid.Entry sharp = entry("enchant:sharpness", "ENCHANTED_BOOK", 100, 50.0, 45.0);
        HubGrid.Entry ghost = entry("enchant:somemod:rage", null, 100, 1.0, 1.0);
        HubGrid.View v = HubGrid.enchantBoard(List.of(sharp, ghost), 0, held);
        assertEquals("§eDIAMOND_SWORD", tileAt(v, 4).name());
        assertEquals(HubGrid.Kind.ENCH_ALL, actionOf(tileAt(v, 8)).kind());
        HubGrid.Tile t = tileAt(v, 9);
        assertEquals("§dsharpness", t.name());
        assertTrue(t.lore().contains("§7Per level — Buy §f50.0 §7· Sell §f45.0"));
        assertTrue(t.lore().contains("§7Book stock §f100 levels"));
        HubGrid.Action a = actionOf(t);
        assertEquals(HubGrid.Kind.OPEN_ENCHANT, a.kind());
        assertEquals("enchant:sharpness", a.key());
        HubGrid.Tile g = tileAt(v, 10);
        assertNull(g.icon()); // a sister server's enchant this platform lacks → placeholder, still listed
        assertEquals("enchant:somemod:rage", actionOf(g).key());
        assertEquals(HubGrid.Kind.BACK, actionOf(tileAt(v, 49)).kind());
    }

    @Test
    void enchantQuantitiesLadderAndConfirm() {
        HubGrid.Entry e = entry("enchant:sharpness", "ENCHANTED_BOOK", 100, 50.0, 45.0);
        HubGrid.View v = HubGrid.enchantQuantities(e, 2, 5, "§7Your balance §f10.0", null, true, List.of());
        HubGrid.Tile head = tileAt(v, 4);
        assertEquals("§dsharpness", head.name());
        assertTrue(head.lore().contains("§7On your held item: §f2 §7of max §f5"));
        for (int i = 0; i < HubGrid.LEVEL_QTYS.length; i++) {
            assertEquals(HubGrid.Kind.ENCH_BUY_QTY, actionOf(tileAt(v, 9 + i)).kind());
            assertEquals(HubGrid.LEVEL_QTYS[i], actionOf(tileAt(v, 9 + i)).qty());
            assertEquals(HubGrid.Kind.ENCH_SELL_QTY, actionOf(tileAt(v, 18 + i)).kind());
        }
        assertEquals(HubGrid.Kind.ENCH_BUY_CUSTOM, actionOf(tileAt(v, 27)).kind());
        assertEquals(HubGrid.Kind.ENCH_SELL_CUSTOM, actionOf(tileAt(v, 29)).kind());
        HubGrid.Arm arm = new HubGrid.Arm("enchbuy", "enchant:sharpness", 2, 100.0, true, null, Long.MAX_VALUE);
        HubGrid.View armed = HubGrid.enchantQuantities(e, 2, 5, "bal", arm, true, List.of());
        assertEquals("§aConfirm: Buy 2 level(s) of sharpness", tileAt(armed, 31).name());
    }

    // ------------------------------------------------------------ action parsing + plans

    @Test
    void parseActionCoversEveryIdShapeAndIgnoresForeignLore() {
        assertEquals(HubGrid.Kind.NONE, HubGrid.parseAction(null).kind());
        assertEquals(HubGrid.Kind.NONE, HubGrid.parseAction(List.of()).kind());
        assertEquals(HubGrid.Kind.NONE, HubGrid.parseAction(List.of("§7flavour text")).kind());
        // The NPCs hub's ids are a different family — never ours.
        assertEquals(HubGrid.Kind.NONE, HubGrid.parseAction(List.of("§8bm:DIAMOND")).kind());
        assertEquals(HubGrid.Kind.NONE, HubGrid.parseAction(List.of("§8am:buy:xyz")).kind());
        assertEquals(HubGrid.Kind.NONE, HubGrid.parseAction(List.of("§8am:unknown")).kind());
        assertEquals(HubGrid.Kind.CONFIRM, HubGrid.parseAction(List.of("§7x", "§8am:confirm")).kind());
        HubGrid.Action item = HubGrid.parseAction(List.of("§8am:item:neomod:gear"));
        assertEquals(HubGrid.Kind.OPEN_ITEM, item.kind());
        assertEquals("neomod:gear", item.key());
    }

    @Test
    void planForMapsArmsToServiceCalls() {
        assertEquals(new HubGrid.TradePlan(HubGrid.TradeKind.BUY, "DIAMOND", 3),
                HubGrid.planFor(new HubGrid.Arm("buy", "DIAMOND", 3, 1, true, null, 0)));
        assertEquals(HubGrid.TradeKind.SELL, HubGrid.planFor(new HubGrid.Arm("sell", "DIAMOND", 3, 1, true, null, 0)).kind());
        assertEquals(HubGrid.TradeKind.XP_BUY, HubGrid.planFor(new HubGrid.Arm("xpbuy", MARKER_XP, 3, 1, true, null, 0)).kind());
        assertEquals(HubGrid.TradeKind.XP_SELL, HubGrid.planFor(new HubGrid.Arm("xpsell", MARKER_XP, 3, 1, true, null, 0)).kind());
        assertEquals(HubGrid.TradeKind.ENCH_BUY, HubGrid.planFor(new HubGrid.Arm("enchbuy", "enchant:sharpness", 2, 1, true, null, 0)).kind());
        assertEquals(HubGrid.TradeKind.ENCH_SELL, HubGrid.planFor(new HubGrid.Arm("enchsell", "enchant:sharpness", 2, 1, true, null, 0)).kind());
        // Aggregates execute on their own two-click paths, never through a plan.
        assertNull(HubGrid.planFor(new HubGrid.Arm("sellhand", "DIAMOND", 3, 1, true, "DIAMOND:3", 0)));
        assertNull(HubGrid.planFor(new HubGrid.Arm("sellall", "", 0, 1, true, "DIAMOND=3", 0)));
        assertNull(HubGrid.planFor(new HubGrid.Arm("enchall", "", 0, 1, true, "enchant:sharpness=2", 0)));
        assertNull(HubGrid.planFor(null));
    }

    @Test
    void armLivenessAndMatching() {
        HubGrid.Arm arm = new HubGrid.Arm("sellhand", "DIAMOND", 3, 10, true, "DIAMOND:3", 2_000);
        assertTrue(HubGrid.armLive(arm, 1_999));
        assertFalse(HubGrid.armLive(arm, 2_000));
        assertFalse(HubGrid.armLive(null, 0));
        assertTrue(HubGrid.armMatches(arm, "sellhand", "DIAMOND:3", 1_000));
        assertFalse(HubGrid.armMatches(arm, "sellhand", "DIAMOND:4", 1_000));
        assertFalse(HubGrid.armMatches(arm, "sellall", "DIAMOND:3", 1_000));
        assertFalse(HubGrid.armMatches(arm, "sellhand", "DIAMOND:3", 2_500));
    }

    private static final String MARKER_XP = "argutusmarket:xp";
}
