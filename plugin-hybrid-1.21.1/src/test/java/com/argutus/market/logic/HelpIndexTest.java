package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** §M20 (GAP-17): the /ehelp index — find by name or alias, term search, paging. */
class HelpIndexTest {

    @Test
    void indexCoversTheCommandSet() {
        var entries = HelpIndex.entries();
        assertFalse(entries.isEmpty());
        assertNotNull(HelpIndex.find(entries, "buy"));
        assertNotNull(HelpIndex.find(entries, "sellall"));
        assertNotNull(HelpIndex.find(entries, "esellall"));
        assertNotNull(HelpIndex.find(entries, "ehelp"));
        for (var e : entries) {
            assertFalse(e.usage().isBlank(), e.name());
            assertFalse(e.blurb().isBlank(), e.name());
        }
    }

    @Test
    void findResolvesAliases() {
        var entries = HelpIndex.entries();
        var byAlias = HelpIndex.find(entries, "pay");
        assertNotNull(byAlias);
        assertEquals("sendcash", byAlias.name());
        assertNull(HelpIndex.find(entries, "nosuchcommand"));
    }

    @Test
    void searchMatchesNamesAndBlurbs() {
        var entries = HelpIndex.entries();
        assertFalse(HelpIndex.search(entries, "balance").isEmpty());
        assertTrue(HelpIndex.search(entries, "zzzznothing").isEmpty());
    }

    @Test
    void pagingSlicesCleanly() {
        List<Integer> items = List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11);
        assertEquals(2, HelpIndex.pageCount(items.size()));
        assertEquals(10, HelpIndex.page(items, 1).size());
        assertEquals(List.of(11), HelpIndex.page(items, 2));
        assertEquals(List.of(11), HelpIndex.page(items, 99)); // clamped to the last real page
    }
}
