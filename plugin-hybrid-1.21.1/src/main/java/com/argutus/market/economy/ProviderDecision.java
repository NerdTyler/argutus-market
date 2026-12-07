package com.argutus.market.economy;

/**
 * The Vault-provider decision for standalone boot (SPEC §M16,
 * 0.3.0) — pure, so the rule is testable without a server:
 *
 * In standalone mode the plugin registers itself as the Vault
 * economy at boot — UNLESS another provider already holds the
 * registration. It never silently hijacks: a foreign provider
 * plus no explicit take-over means the market stays
 * read-only (its trades refuse with the conflict named) until
 * the operator sets market.take-over-economy: true or removes
 * the other economy. With take-over set, registration happens
 * at the highest service priority and the takeover is logged
 * loudly by the host.
 */
public final class ProviderDecision {
    private ProviderDecision() {}

    public enum Outcome {
        /** Legacy-mirror mode: no boot registration (promotion registers later, as in 0.2.0). */
        NOT_APPLICABLE,
        /** No foreign provider: register normally. */
        REGISTER,
        /** A foreign provider stands, and the operator explicitly ordered the takeover. */
        TAKEOVER,
        /** A foreign provider stands and no takeover was ordered: do not register; trades refuse. */
        BLOCKED
    }

    public record Decision(Outcome outcome, String foreignProvider) {}

    /**
     * @param standaloneMode  market.economy-mode == standalone
     * @param takeOver        market.take-over-economy
     * @param existingProviderName the name of the currently registered Vault economy, or null when none
     * @param ownProviderName this plugin's economy name ("ArgutusMarket")
     */
    public static Decision decide(boolean standaloneMode, boolean takeOver,
                                  String existingProviderName, String ownProviderName) {
        if (!standaloneMode) return new Decision(Outcome.NOT_APPLICABLE, existingProviderName);
        if (existingProviderName == null || existingProviderName.isBlank()
                || existingProviderName.equals(ownProviderName)) {
            return new Decision(Outcome.REGISTER, null);
        }
        return takeOver
                ? new Decision(Outcome.TAKEOVER, existingProviderName)
                : new Decision(Outcome.BLOCKED, existingProviderName);
    }

    /** The refusal every trade returns while BLOCKED — the conflict named, the remedy named. */
    public static String blockedRefusal(String foreignProvider) {
        return "Argutus Market is in standalone mode but " + foreignProvider
                + " is registered as the Vault economy, and market.take-over-economy is not set"
                + " — this market is read-only until the operator resolves the conflict.";
    }
}
