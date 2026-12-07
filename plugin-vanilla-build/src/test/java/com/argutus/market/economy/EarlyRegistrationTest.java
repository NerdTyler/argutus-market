package com.argutus.market.economy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The onLoad early registration (§M18): standalone registers
 * during onLoad — before any dependent's onEnable can check
 * the ServicesManager — mirror mode registers nothing at
 * load, and no path ever registers twice.
 */
class EarlyRegistrationTest {

    @Test
    void standaloneRegistersAtLoadBeforeEnable() {
        var early = EarlyRegistration.atLoad(true, false, null);
        assertTrue(early.active());
        assertEquals(ProviderDecision.Outcome.REGISTER, early.decision().outcome());
        assertTrue(early.shouldRegisterAtLoad(), "the onLoad path must register");
        assertTrue(early.markRegistered());
        assertTrue(early.registered());
        // The enable-time promotion hook then stands down.
        assertFalse(early.enableHookShouldRegister(),
                "a landed onLoad registration must not be doubled at enable");
    }

    @Test
    void mirrorModeRegistersNothingAtLoad() {
        var early = EarlyRegistration.atLoad(false, false, "DivinityEconomy");
        assertFalse(early.active());
        assertNull(early.decision());
        assertFalse(early.shouldRegisterAtLoad(), "legacy-mirror registers nothing during onLoad");
        // The 0.3.0 behaviour is preserved: registration, if it
        // ever happens, is the promotion hook's job.
        assertTrue(early.enableHookShouldRegister());
    }

    @Test
    void noDoubleRegistration() {
        var early = EarlyRegistration.atLoad(true, false, null);
        assertTrue(early.markRegistered());
        assertFalse(early.markRegistered(), "the second registration attempt must be refused");
        assertFalse(early.shouldRegisterAtLoad());
        assertFalse(early.enableHookShouldRegister());
        // A handback frees the slot exactly once more.
        early.markUnregistered();
        assertFalse(early.registered());
        assertTrue(early.enableHookShouldRegister());
        assertTrue(early.markRegistered());
        assertFalse(early.markRegistered());
    }

    @Test
    void blockedAtLoadNeverRegisters() {
        var early = EarlyRegistration.atLoad(true, false, "EssentialsX Economy");
        assertEquals(ProviderDecision.Outcome.BLOCKED, early.decision().outcome());
        assertFalse(early.shouldRegisterAtLoad());
        assertFalse(early.enableHookShouldRegister(),
                "a blocked decision must not register at enable either");
    }

    @Test
    void takeoverAtLoadRegisters() {
        var early = EarlyRegistration.atLoad(true, true, "DivinityEconomy");
        assertEquals(ProviderDecision.Outcome.TAKEOVER, early.decision().outcome());
        assertTrue(early.shouldRegisterAtLoad());
        assertTrue(early.markRegistered());
        assertFalse(early.enableHookShouldRegister());
    }
}
