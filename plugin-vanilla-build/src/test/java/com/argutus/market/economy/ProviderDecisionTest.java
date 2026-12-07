package com.argutus.market.economy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The standalone provider decision (§M16): the four outcomes.
 * The market never silently hijacks another Vault economy —
 * a foreign provider blocks registration unless the operator
 * set take-over deliberately.
 */
class ProviderDecisionTest {

    @Test
    void legacyModeIsNotApplicable() {
        var d = ProviderDecision.decide(false, false, "EssentialsX Economy", "ArgutusMarket");
        assertEquals(ProviderDecision.Outcome.NOT_APPLICABLE, d.outcome());
    }

    @Test
    void noForeignProviderRegisters() {
        assertEquals(ProviderDecision.Outcome.REGISTER,
                ProviderDecision.decide(true, false, null, "ArgutusMarket").outcome());
        assertEquals(ProviderDecision.Outcome.REGISTER,
                ProviderDecision.decide(true, false, "", "ArgutusMarket").outcome());
        // Our own registration (a reload) is not a conflict either.
        assertEquals(ProviderDecision.Outcome.REGISTER,
                ProviderDecision.decide(true, false, "ArgutusMarket", "ArgutusMarket").outcome());
    }

    @Test
    void foreignProviderWithoutTakeoverBlocks() {
        var d = ProviderDecision.decide(true, false, "DivinityEconomy", "ArgutusMarket");
        assertEquals(ProviderDecision.Outcome.BLOCKED, d.outcome());
        assertEquals("DivinityEconomy", d.foreignProvider());
        String refusal = ProviderDecision.blockedRefusal(d.foreignProvider());
        assertTrue(refusal.contains("DivinityEconomy"), refusal);
        assertTrue(refusal.contains("take-over-economy"), refusal);
    }

    @Test
    void foreignProviderWithTakeoverTakesOver() {
        var d = ProviderDecision.decide(true, true, "DivinityEconomy", "ArgutusMarket");
        assertEquals(ProviderDecision.Outcome.TAKEOVER, d.outcome());
        assertEquals("DivinityEconomy", d.foreignProvider());
    }

    @Test
    void registerCarriesNoForeignProvider() {
        assertNull(ProviderDecision.decide(true, false, null, "ArgutusMarket").foreignProvider());
    }
}
