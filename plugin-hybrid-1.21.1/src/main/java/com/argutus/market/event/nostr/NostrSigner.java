package com.argutus.market.event.nostr;

import com.argutus.market.event.MarketEvent;

import java.util.List;

/**
 * The market's ONE Nostr signing identity (SPEC §M10): the
 * price feed, the kind-0 profile, and the receipts all sign
 * with the same key — there is one market identity, not one per
 * stream.
 *
 * Three modes, the operator's choice (config; bunker wins over
 * own-key, own-key wins over auto):
 *   AUTO     — the plugin generated a keypair on first run
 *              (LocalSigner over the data-folder key file).
 *   OWN KEY  — the operator supplied a DEDICATED keypair's nsec
 *              in host config/env (LocalSigner over that key).
 *   BUNKER   — a NIP-46 remote signer holds the key; it never
 *              touches this server at all (BunkerSigner).
 *
 * HYGIENE, non-negotiable: use a DEDICATED key for the market —
 * never a personal nsec. The plugin never asks for, logs, or
 * transmits a personal identity key; a configured nsec is read
 * once into the signer and never written anywhere else — not
 * into events, not into logs (SecretHygieneTest proves the
 * outputs stay clean).
 */
public interface NostrSigner {

    enum Mode { AUTO, OWN_KEY, BUNKER }

    String pubkeyHex();

    Mode mode();

    default String npub() {
        return Bech32.npubOf(MarketEvent.unhex(pubkeyHex()));
    }

    /** Sign one event under the market identity. Implementations verify the result before returning it. */
    NostrEvents.SignedEvent signEvent(long createdAt, int kind, List<List<String>> tags, String content);

    /** DM encryption for this identity (§M11 trend transport), or null when this mode cannot do DM crypto. */
    default Nip17.DmCrypto dmCrypto() { return null; }
}
