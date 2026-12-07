package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** §M19: the sell-side amount words — numeric passthrough, max/all against the held count, garbage still invalid. */
class AmountWordsTest {

    @Test
    void numericPassthrough() {
        assertEquals(5, AmountWords.parse("5", 64));
        assertEquals(64, AmountWords.parse("64", 3));   // over-held numbers pass through; the judge refuses/clamps
        assertEquals(0, AmountWords.parse("0", 64));
        assertEquals(-3, AmountWords.parse("-3", 64)); // negatives pass through; the callers refuse qty <= 0
        assertEquals(42, AmountWords.parse(" 42 ", 0));
    }

    @Test
    void keywordsResolveToHeld() {
        assertEquals(37, AmountWords.parse("max", 37));
        assertEquals(37, AmountWords.parse("all", 37));
        assertEquals(37, AmountWords.parse("MAX", 37));
        assertEquals(37, AmountWords.parse("All", 37));
        assertEquals(37, AmountWords.parse(" max ", 37));
        assertEquals(1, AmountWords.parse("all", 1));
    }

    @Test
    void keywordsAtZeroHeldResolveToZero() {
        // 0 is the refusal trigger at every caller (qty <= 0) — never a sale of nothing.
        assertEquals(0, AmountWords.parse("max", 0));
        assertEquals(0, AmountWords.parse("all", 0));
    }

    @Test
    void garbageIsInvalid() {
        assertEquals(-1, AmountWords.parse("abc", 10));
        assertEquals(-1, AmountWords.parse("", 10));
        assertEquals(-1, AmountWords.parse(null, 10));
        assertEquals(-1, AmountWords.parse("1.5", 10));
        assertEquals(-1, AmountWords.parse("maxx", 10));
        assertEquals(-1, AmountWords.parse("99999999999999999999", 10)); // overflow is invalid, not a clamp
    }

    @Test
    void keywordDetection() {
        assertTrue(AmountWords.isKeyword("max"));
        assertTrue(AmountWords.isKeyword("ALL"));
        assertTrue(AmountWords.isKeyword(" all "));
        assertFalse(AmountWords.isKeyword("5"));
        assertFalse(AmountWords.isKeyword("maxx"));
        assertFalse(AmountWords.isKeyword(null));
        assertFalse(AmountWords.isKeyword(""));
    }
}
