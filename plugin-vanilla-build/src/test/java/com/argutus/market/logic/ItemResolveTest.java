package com.argutus.market.logic;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §M22 bare-path resolution (logic/ItemResolve): the
 * precedence is full key > alias table > bare path; a
 * unique bare path resolves; an ambiguous one refuses
 * with its candidates named; an unknown one stays unknown
 * (the doors keep today's refusal for it).
 */
class ItemResolveTest {

    private static final Set<String> BOOK = Set.of("neomod:gear", "OAK_LOG", "DIAMOND");

    @Test
    void fullKeyWinsOverABarePathCollision() {
        // Two mods register "gear": the bare path alone would be
        // ambiguous, but the typed FULL key short-circuits at step 1.
        var r = ItemResolve.resolve("neomod:gear", "neomod:gear", true, null,
                Set.of("neomod:gear", "othermod:gear"));
        assertTrue(r.resolved());
        assertEquals("neomod:gear", r.key());
    }

    @Test
    void fullKeyBeatsTheAliasTable() {
        var r = ItemResolve.resolve("OAK_LOG", "OAK_LOG", true, "SOMETHING_ELSE", BOOK);
        assertTrue(r.resolved());
        assertEquals("OAK_LOG", r.key());
    }

    @Test
    void uniqueBarePathResolves() {
        var r = ItemResolve.resolve("gear", "GEAR", false, null, BOOK);
        assertTrue(r.resolved());
        assertEquals("neomod:gear", r.key());
    }

    @Test
    void barePathMatchingIgnoresCaseAndSeparators() {
        Set<String> book = Set.of("neomod:iron_cog");
        assertEquals("neomod:iron_cog", ItemResolve.resolve("IRON_COG", "IRON_COG", false, null, book).key());
        assertEquals("neomod:iron_cog", ItemResolve.resolve("ironcog", "IRONCOG", false, null, book).key());
        assertEquals("neomod:iron_cog", ItemResolve.resolve("Iron Cog", "IRON COG", false, null, book).key());
    }

    @Test
    void ambiguousBarePathRefusesAndNamesTheCandidates() {
        var r = ItemResolve.resolve("gear", "GEAR", false, null,
                Set.of("othermod:gear", "neomod:gear", "OAK_LOG"));
        assertFalse(r.resolved());
        assertTrue(r.ambiguous());
        assertEquals(List.of("neomod:gear", "othermod:gear"), r.candidates()); // sorted, both named
        String text = ItemResolve.ambiguityText("gear", r.candidates());
        assertTrue(text.contains("neomod:gear"), text);
        assertTrue(text.contains("othermod:gear"), text);
        assertTrue(text.contains("did you mean"), text);
    }

    @Test
    void unknownBarePathStaysUnknown() {
        var r = ItemResolve.resolve("widget", "WIDGET", false, null, BOOK);
        assertFalse(r.resolved());
        assertFalse(r.ambiguous());
        var blank = ItemResolve.resolve("  ", "", false, null, BOOK);
        assertFalse(blank.resolved());
        assertFalse(blank.ambiguous());
    }

    @Test
    void aliasBeatsBarePath() {
        // The precedence, stated and pinned: a mod registering
        // "somemod:totem" must NOT hijack Divinity's curated
        // alias totem → TOTEM_OF_UNDYING, even though the bare
        // path would resolve uniquely. A curated mapping is an
        // explicit statement about a spelling; a bare path is a
        // guess from the registry.
        var r = ItemResolve.resolve("totem", "TOTEM", false, "TOTEM_OF_UNDYING",
                Set.of("somemod:totem", "TOTEM_OF_UNDYING"));
        assertTrue(r.resolved());
        assertEquals("TOTEM_OF_UNDYING", r.key());
    }

    @Test
    void vanillaKeysAreUnchanged() {
        // A vanilla name's path is the whole name, and step 1
        // claims every real one before the bare path is reached.
        var r = ItemResolve.resolve("oak_log", "OAK_LOG", true, null, BOOK);
        assertTrue(r.resolved());
        assertEquals("OAK_LOG", r.key());
        assertEquals("OAK_LOG", ItemResolve.pathOf("OAK_LOG"));
        assertEquals("gear", ItemResolve.pathOf("neomod:gear"));
    }

    @Test
    void completionMatchesFullKeyOrPathPrefix() {
        assertTrue(ItemResolve.completes("neo", "neomod:gear"));   // full-key prefix
        assertTrue(ItemResolve.completes("gea", "neomod:gear"));   // bare-path prefix
        assertTrue(ItemResolve.completes("GEAR", "neomod:gear"));  // case-free
        assertTrue(ItemResolve.completes("oak", "OAK_LOG"));       // vanilla, as before
        assertTrue(ItemResolve.completes("", "neomod:gear"));      // empty prefix lists all
        assertFalse(ItemResolve.completes("xyz", "neomod:gear"));
        assertFalse(ItemResolve.completes("gearx", "neomod:gear"));
    }
}
