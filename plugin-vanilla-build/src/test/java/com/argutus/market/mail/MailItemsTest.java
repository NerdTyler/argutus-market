package com.argutus.market.mail;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The try-and-warn item logic + the compensation valuation
 * (§M17, Tyler's rulings 2026-12-06): portable capture is
 * data, plans are decided from what a platform can do, every
 * loss is named, and a loss's worth comes from the market's
 * own books — quote first, reference/scrap basis when the
 * book has no price. The system never invents a number.
 */
class MailItemsTest {

    private static final Function<String, Double> QUOTES = Map.of(
            "DIAMOND_SWORD", 300.0,
            "enchant:sharpness", 120.0,
            "enchant:somemod:rage", 45.0)::get;
    private static final Function<String, Double> BASIS = k -> 1.0; // the scrap floor

    /** An enchanted fixture: two enchants (one vanilla, one modded), a name, wear, an unmappable component, and an exact form from another platform. */
    private static MailPiece.Attachment enchantedFixture() {
        return new MailPiece.Attachment(
                "DIAMOND_SWORD", 1,
                Map.of("enchant:sharpness", 5, "enchant:somemod:rage", 2),
                "Dragonslayer", List.of("Forged in argument"),
                0.25, false,
                Map.of("custom_model_data", "77", "somemod:glow", "1"),
                "paper:hybrid", "BASE64BYTES",
                "Dragonslayer ×1");
    }

    // ------------------------------------------------------------ plans (try-and-warn)

    @Test
    void exactFormDeliversOnItsOwnPlatform() {
        var plan = MailItems.plan(enchantedFixture(), "paper:hybrid",
                k -> true, Set.of(), Set.of());
        assertEquals(MailItems.Form.EXACT, plan.form());
        assertTrue(plan.lost().isEmpty());
    }

    @Test
    void crossedCopyCarriesWhatItCanAndNamesTheRest() {
        var plan = MailItems.plan(enchantedFixture(), "paper:vanilla",
                k -> true, Set.of("enchant:sharpness"), Set.of("custom_model_data"));
        assertEquals(MailItems.Form.COPY, plan.form());
        assertTrue(plan.carried().stream().anyMatch(s -> s.contains("Sharpness")), plan.carried().toString());
        assertTrue(plan.lost().stream().anyMatch(s -> s.contains("enchant:somemod:rage")), plan.lost().toString());
        assertTrue(plan.lost().stream().anyMatch(s -> s.contains("somemod:glow")), plan.lost().toString());
        List<String> report = MailItems.crossingReport(enchantedFixture(), plan, "paper:hybrid");
        String text = String.join("\n", report);
        assertTrue(text.contains("Crossed from paper:hybrid"), text);
        assertTrue(text.contains("enchant:somemod:rage could not cross."), text);
    }

    @Test
    void missingBaseKeyHoldsInEscrowWithANamedWarning() {
        var plan = MailItems.plan(enchantedFixture(), "paper:vanilla",
                k -> false, Set.of("enchant:sharpness"), Set.of());
        assertEquals(MailItems.Form.HELD, plan.form());
        String warning = MailItems.heldWarning(enchantedFixture());
        assertTrue(warning.contains("Dragonslayer"), warning);
        assertTrue(warning.contains("paper:hybrid"), warning);
        assertTrue(warning.contains("escrow"), warning);
    }

    @Test
    void plainItemsNeedNoWarningAndCrossByKey() {
        var plain = new MailPiece.Attachment("OAK_LOG", 64, Map.of(), null, List.of(), 0, false,
                Map.of(), null, null, "OAK_LOG ×64");
        assertFalse(MailItems.needsSendWarning(plain));
        assertTrue(MailItems.needsSendWarning(enchantedFixture()));
        var plan = MailItems.plan(plain, "paper:anywhere", k -> true, Set.of(), Set.of());
        assertEquals(MailItems.Form.EXACT, plan.form(), "a plain item's exact form IS key+count — it delivers anywhere the key exists");
    }

    // ------------------------------------------------------------ valuation (the fund's price list)

    @Test
    void enchantLossValuesAtQuoteTimesLevels() {
        assertEquals(600.0, MailItems.enchantValue("enchant:sharpness", 5, QUOTES, BASIS));
        assertEquals(90.0, MailItems.enchantValue("enchant:somemod:rage", 2, QUOTES, BASIS));
    }

    @Test
    void itemLossValuesAtQuoteTimesCount() {
        var three = new MailPiece.Attachment("DIAMOND_SWORD", 3, Map.of(), null, List.of(), 0, false,
                Map.of(), "paper:hybrid", "X", "sword ×3");
        assertEquals(900.0, MailItems.itemValue(three, QUOTES, BASIS));
    }

    @Test
    void unpricedFallsBackToScrapBasisNeverZeroByAccident() {
        // No quote for this enchant anywhere: basis (scrap 1.0) × levels.
        assertEquals(3.0, MailItems.enchantValue("enchant:unknown:thing", 3, QUOTES, BASIS));
        // No quote and no basis at all: honestly zero.
        assertEquals(0.0, MailItems.priceOf("enchant:unknown:thing", QUOTES, k -> null));
    }

    @Test
    void quoteWinsOverBasis() {
        assertEquals(120.0, MailItems.priceOf("enchant:sharpness", QUOTES, BASIS));
    }

    @Test
    void estimatedLossCoversItemPlusEnchants() {
        // sword 300 + sharpness 5×120 + rage 2×45 = 990 — the suggested full fund.
        assertEquals(990.0, MailItems.estimatedLoss(List.of(enchantedFixture()), QUOTES, BASIS));
    }

    @Test
    void lostPartsForACopyValueEachMissingEnchant() {
        var plan = MailItems.plan(enchantedFixture(), "paper:vanilla",
                k -> true, Set.of("enchant:sharpness"), Set.of("custom_model_data"));
        List<MailItems.PartValue> parts = MailItems.lostParts(enchantedFixture(), plan,
                Set.of("enchant:sharpness"), Set.of("custom_model_data"), QUOTES, BASIS);
        assertEquals(2, parts.size());
        var rage = parts.stream().filter(pt -> pt.label().contains("Rage")).findFirst().orElseThrow();
        assertEquals(90.0, rage.value());
        assertEquals("enchant:somemod:rage", rage.bookKey());
        var glow = parts.stream().filter(pt -> pt.label().contains("somemod:glow")).findFirst().orElseThrow();
        assertEquals(0.0, glow.value(), "an unmappable component has no book existence — named, not compensable");
    }

    @Test
    void lostPartsForAHeldItemIsTheWholeItem() {
        var plan = MailItems.plan(enchantedFixture(), "paper:vanilla",
                k -> false, Set.of(), Set.of());
        List<MailItems.PartValue> parts = MailItems.lostParts(enchantedFixture(), plan,
                Set.of(), Set.of(), QUOTES, BASIS);
        assertEquals(1, parts.size());
        assertEquals(300.0, parts.get(0).value());
        assertEquals("DIAMOND_SWORD", parts.get(0).bookKey());
    }

    @Test
    void exactDeliveryHasNoLostParts() {
        var plan = MailItems.plan(enchantedFixture(), "paper:hybrid", k -> true, Set.of(), Set.of());
        assertTrue(MailItems.lostParts(enchantedFixture(), plan, Set.of(), Set.of(), QUOTES, BASIS).isEmpty());
    }
}
