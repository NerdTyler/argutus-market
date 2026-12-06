package com.argutus.market.event.nostr;

/**
 * Which identity mode the host config selects (SPEC §M10):
 * a configured bunker wins; a configured own key wins over
 * auto; auto fills the gap. Pure and testable — the host does
 * the resolving of env: indirection and key parsing.
 */
public final class IdentityChoice {
    private IdentityChoice() {}

    public static NostrSigner.Mode resolve(String privateKeyText, String bunkerText) {
        if (bunkerText != null && !bunkerText.isBlank()) return NostrSigner.Mode.BUNKER;
        if (privateKeyText != null && !privateKeyText.isBlank()) return NostrSigner.Mode.OWN_KEY;
        return NostrSigner.Mode.AUTO;
    }
}
