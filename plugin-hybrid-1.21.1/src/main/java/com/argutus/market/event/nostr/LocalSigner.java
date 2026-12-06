package com.argutus.market.event.nostr;

import com.argutus.market.event.MarketEvent;

import java.util.List;

/**
 * A signer holding a key locally (AUTO and OWN_KEY modes). The
 * key bytes live in this object and nowhere else: they are
 * never logged, never written to disk by this class, and never
 * placed in an event — events carry the pubkey and signatures,
 * which is the whole point of signing.
 */
public final class LocalSigner implements NostrSigner {

    private final byte[] seckey;
    private final String pubkeyHex;
    private final Mode mode;

    public LocalSigner(byte[] seckey, Mode mode) {
        if (mode == Mode.BUNKER) throw new IllegalArgumentException("a local signer cannot be the bunker mode");
        this.seckey = seckey.clone();
        this.pubkeyHex = MarketEvent.hex(Schnorr.pubkey(seckey));
        this.mode = mode;
    }

    @Override public String pubkeyHex() { return pubkeyHex; }

    @Override public Mode mode() { return mode; }

    @Override
    public NostrEvents.SignedEvent signEvent(long createdAt, int kind, List<List<String>> tags, String content) {
        return NostrEvents.sign(seckey, createdAt, kind, tags, content);
    }

    @Override public Nip17.DmCrypto dmCrypto() { return new Nip17.LocalDmCrypto(seckey); }
}
