package com.argutus.market.event.nostr;

import com.argutus.market.event.MarketEvent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The BUNKER mode against an in-test fake bunker: a local
 * service holding a REAL key, answering the same RPC surface
 * (connect / get_public_key / sign_event) the production
 * Nip46BunkerRpc speaks. The signer under test must surface the
 * bunker's pubkey and return events that verify under it — and
 * refuse a bunker that signs under the wrong key.
 */
class BunkerSignerTest {

    /** A fake remote signer: holds its key off-"server", signs what it is given, like a real bunker. */
    private static final class FakeBunker implements BunkerSigner.BunkerRpc {
        private final byte[] key;
        FakeBunker(int keyByte) {
            key = new byte[32];
            key[31] = (byte) keyByte;
        }
        @Override public String call(String method, List<String> params) {
            switch (method) {
                case "connect" -> { return "ack"; }
                case "get_public_key" -> { return MarketEvent.hex(Schnorr.pubkey(key)); }
                case "sign_event" -> {
                    NostrEvents.SignedEvent unsigned = NostrEvents.parseLenient(params.get(0));
                    NostrEvents.SignedEvent signed = NostrEvents.sign(key, unsigned.createdAt(), unsigned.kind(), unsigned.tags(), unsigned.content());
                    return signed.toJson();
                }
                default -> throw new IllegalStateException("unknown method " + method);
            }
        }
    }

    @Test
    void identityModesResolveByConfiguration() {
        assertEquals(NostrSigner.Mode.BUNKER, IdentityChoice.resolve("somekey", "bunker://abc"));
        assertEquals(NostrSigner.Mode.OWN_KEY, IdentityChoice.resolve("somekey", ""));
        assertEquals(NostrSigner.Mode.AUTO, IdentityChoice.resolve("", ""));
        assertEquals(NostrSigner.Mode.AUTO, IdentityChoice.resolve(null, null));
    }

    @Test
    void bunkerPubkeyAndSignaturesVerify() {
        BunkerSigner signer = new BunkerSigner(new FakeBunker(42), Logger.getLogger("test"));
        assertEquals(NostrSigner.Mode.BUNKER, signer.mode());
        String expectedPub = MarketEvent.hex(Schnorr.pubkey(new byte[]{0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,42}));
        assertEquals(expectedPub, signer.pubkeyHex());
        NostrEvents.SignedEvent e = signer.signEvent(1_700_000_000L, NostrEvents.KIND_APP_DATA,
                List.of(List.of("d", "price-book")), "{\"book\":true}");
        assertTrue(NostrEvents.verify(e));
        assertEquals(expectedPub, e.pubkey());
    }

    @Test
    void aBunkerSigningUnderTheWrongKeyIsRefused() {
        // Advertises key 42's pubkey, signs with key 43: the signer must refuse the result.
        BunkerSigner.BunkerRpc liar = new BunkerSigner.BunkerRpc() {
            private final FakeBunker honest = new FakeBunker(42);
            @Override public String call(String method, List<String> params) {
                if (method.equals("sign_event")) return new FakeBunker(43).call(method, params);
                return honest.call(method, params);
            }
        };
        BunkerSigner signer = new BunkerSigner(liar, Logger.getLogger("test"));
        assertThrows(IllegalStateException.class, () ->
                signer.signEvent(1_700_000_000L, 0, List.of(), "{}"));
    }
}
