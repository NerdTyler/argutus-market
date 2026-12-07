package com.argutus.market.economy;

/**
 * The onLoad early-registration bookkeeping (SPEC §M18,
 * 0.3.1) — pure, so the lifecycle rule is testable without a
 * server:
 *
 * Since 0.3.1 the standalone Vault economy registers during
 * onLoad, before ANY plugin's onEnable runs, so a dependent
 * that checks the ServicesManager at its own enable (the
 * ArgutusCompanies / ArgutusFactions hard check that disabled
 * both plugins after DivinityEconomy's removal) always finds
 * a provider. This class carries the one decision made at
 * load across the load → enable boundary and is the guard
 * that keeps the two registration paths — the onLoad path
 * and the enable-time promotion hook — from ever both
 * firing: whichever registers first marks it, and the other
 * stands down.
 *
 * Legacy-mirror mode is inactive here by construction: the
 * decision is null, nothing registers at load, and the
 * promotion hook keeps its exact 0.3.0 job.
 */
public final class EarlyRegistration {

    /** The provider decision made during onLoad; null in legacy-mirror mode. */
    private final ProviderDecision.Decision decision;
    private boolean registered;

    private EarlyRegistration(ProviderDecision.Decision decision) {
        this.decision = decision;
    }

    /**
     * Decide, at load time, what the early path may do.
     *
     * @param standaloneMode       market.economy-mode == standalone
     * @param takeOver             market.take-over-economy
     * @param existingProviderName the Vault economy registered at load time, or null
     */
    public static EarlyRegistration atLoad(boolean standaloneMode, boolean takeOver,
                                           String existingProviderName) {
        if (!standaloneMode) return new EarlyRegistration(null);
        return new EarlyRegistration(
                ProviderDecision.decide(true, takeOver, existingProviderName, "ArgutusMarket"));
    }

    /** True when the early path is in play (standalone mode). */
    public boolean active() { return decision != null; }

    /** The decision made at load (null in legacy-mirror mode). */
    public ProviderDecision.Decision decision() { return decision; }

    /** Whether onLoad should register the provider now: standalone, not blocked, not already done. */
    public boolean shouldRegisterAtLoad() {
        return decision != null
                && decision.outcome() != ProviderDecision.Outcome.BLOCKED
                && !registered;
    }

    /**
     * Whether the enable-time promotion hook must register:
     * legacy-mirror mode (the 0.3.0 behaviour — registration is
     * the hook's job, at promotion), or a standalone early path
     * that never landed. A blocked decision never registers,
     * and a landed onLoad registration is never doubled.
     */
    public boolean enableHookShouldRegister() {
        if (decision == null) return true;
        return !registered && decision.outcome() != ProviderDecision.Outcome.BLOCKED;
    }

    /**
     * Record a registration, from either path. Returns false
     * when one was already recorded — the double-registration
     * guard the second path checks before touching Vault.
     */
    public boolean markRegistered() {
        if (registered) return false;
        registered = true;
        return true;
    }

    public boolean registered() { return registered; }

    /** A handback took the registration away: a later promotion may register again. */
    public void markUnregistered() { registered = false; }
}
