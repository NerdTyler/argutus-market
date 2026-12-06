package com.argutus.market.event.nostr;

import java.util.List;
import java.util.logging.Logger;

/**
 * The BUNKER identity mode (SPEC §M10): a NIP-46 remote signer
 * holds the market's key — it never touches this server at all.
 * This signer asks the bunker for the market pubkey and for
 * signatures, and VERIFIES everything the bunker returns (id,
 * signature, authorship) before using it: a bunker that returns
 * garbage gets refused, not trusted.
 *
 * The RPC itself sits behind BunkerRpc (production:
 * Nip46BunkerRpc — WebSocket + NIP-44; tests: an in-test fake
 * bunker holding a real key).
 */
public final class BunkerSigner implements NostrSigner {

    /** One NIP-46 round trip: returns the call's result string; throws RuntimeException on transport/protocol failure. */
    public interface BunkerRpc {
        String call(String method, List<String> params);
    }

    private final BunkerRpc rpc;
    private final Logger logger;
    private volatile String pubkeyHex;

    public BunkerSigner(BunkerRpc rpc, Logger logger) {
        this.rpc = rpc;
        this.logger = logger;
    }

    @Override
    public String pubkeyHex() {
        String pk = pubkeyHex;
        if (pk == null) {
            pk = rpc.call("get_public_key", List.of()).trim().toLowerCase(java.util.Locale.ROOT);
            if (!pk.matches("[0-9a-f]{64}")) throw new IllegalStateException("the bunker returned an unusable public key");
            pubkeyHex = pk;
        }
        return pk;
    }

    @Override public Mode mode() { return Mode.BUNKER; }

    @Override
    public NostrEvents.SignedEvent signEvent(long createdAt, int kind, List<List<String>> tags, String content) {
        String unsigned = NostrEvents.unsignedJson(pubkeyHex(), createdAt, kind, tags, content);
        String result = rpc.call("sign_event", List.of(unsigned));
        NostrEvents.SignedEvent signed = NostrEvents.parse(result);
        if (signed == null) throw new IllegalStateException("the bunker returned an unparseable signed event");
        if (!signed.pubkey().equals(pubkeyHex())) throw new IllegalStateException("the bunker signed under a different key than it advertised");
        if (signed.kind() != kind || !signed.content().equals(content)) throw new IllegalStateException("the bunker's signed event does not match the request");
        if (!NostrEvents.verify(signed)) throw new IllegalStateException("the bunker's signature does not verify — refusing to publish it");
        return signed;
    }

    @Override public Nip17.DmCrypto dmCrypto() { return new Nip17.BunkerDmCrypto(this, rpc); }
}
