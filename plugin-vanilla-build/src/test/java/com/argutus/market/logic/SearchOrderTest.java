package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** §M20 (GAP-8): the /search order vocabulary — Divinity's words, its direction defaults, and NO silent fallback. */
class SearchOrderTest {

    @Test
    void divinityVocabularyParses() {
        assertEquals(SearchOrder.Field.NAME, SearchOrder.parse("alphabetical").field());
        assertEquals(SearchOrder.Field.NAME, SearchOrder.parse("alpha").field());
        assertEquals(SearchOrder.Field.NAME, SearchOrder.parse("a").field());
        assertEquals(SearchOrder.Field.PRICE, SearchOrder.parse("price").field());
        assertEquals(SearchOrder.Field.PRICE, SearchOrder.parse("p").field());
        assertEquals(SearchOrder.Field.PRICE, SearchOrder.parse("value").field());
        assertEquals(SearchOrder.Field.PRICE, SearchOrder.parse("v").field());
        assertEquals(SearchOrder.Field.STOCK, SearchOrder.parse("stock").field());
        assertEquals(SearchOrder.Field.STOCK, SearchOrder.parse("s").field());
        assertEquals(SearchOrder.Field.STOCK, SearchOrder.parse("amount").field());
        assertEquals(SearchOrder.Field.NAME, SearchOrder.parse("name").field()); // the Argutus superset word stays
    }

    @Test
    void bareWordDefaultsMatchDivinity() {
        assertTrue(SearchOrder.parse("alphabetical").ascending());
        assertFalse(SearchOrder.parse("price").ascending());
        assertFalse(SearchOrder.parse("stock").ascending());
    }

    @Test
    void directionPrefixesOverride() {
        assertTrue(SearchOrder.parse("+price").ascending());
        assertFalse(SearchOrder.parse("-price").ascending());
        assertFalse(SearchOrder.parse("-alphabetical").ascending());
        assertTrue(SearchOrder.parse("+stock").ascending());
    }

    @Test
    void unknownOrderIsAnErrorNotAFallback() {
        assertNull(SearchOrder.parse("bogus"));
        assertNull(SearchOrder.parse(""));
        assertNull(SearchOrder.parse(null));
        assertNull(SearchOrder.parse("++price"));
        assertNull(SearchOrder.parse("pric"));
    }
}
