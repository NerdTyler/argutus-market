package com.argutus.market.event.nostr;

import com.argutus.market.event.MarketEvent;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BIP-340 anchors: published generator multiples as pubkeys,
 * sign/verify round-trips, and tamper rejection. If secp256k1
 * arithmetic were wrong anywhere, the 3·G x-coordinate would not
 * come out as the published constant.
 */
class SchnorrTest {

    private static byte[] key(int b) {
        byte[] k = new byte[32];
        k[31] = (byte) b;
        return k;
    }

    @Test
    void pubkeyOfOneIsTheGeneratorX() {
        assertEquals("79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798",
                MarketEvent.hex(Schnorr.pubkey(key(1))));
    }

    @Test
    void pubkeyOfThreeIsThePublishedConstant() {
        assertEquals("f9308a019258c31049344f85f89d5229b531c845836f99b08601f113bce036f9",
                MarketEvent.hex(Schnorr.pubkey(key(3))));
    }

    @Test
    void signVerifyRoundTrips() {
        byte[] msg = new byte[32];
        for (int i = 0; i < 32; i++) msg[i] = (byte) (i * 7 + 1);
        byte[] sig = Schnorr.sign(msg, key(7), new byte[32]);
        assertTrue(Schnorr.verify(msg, Schnorr.pubkey(key(7)), sig));
    }

    @Test
    void tamperedMessageOrSignatureFails() {
        byte[] msg = new byte[32];
        msg[0] = 42;
        byte[] sig = Schnorr.sign(msg, key(9), new byte[32]);
        byte[] other = msg.clone();
        other[0] = 43;
        assertFalse(Schnorr.verify(other, Schnorr.pubkey(key(9)), sig));
        byte[] badSig = sig.clone();
        badSig[40] ^= 1;
        assertFalse(Schnorr.verify(msg, Schnorr.pubkey(key(9)), badSig));
        assertFalse(Schnorr.verify(msg, Schnorr.pubkey(key(10)), sig));
    }

    @Test
    void npubRoundTripsThroughBech32() {
        byte[] pub = Schnorr.pubkey(key(3));
        String npub = Bech32.npubOf(pub);
        assertTrue(npub.startsWith("npub1"));
        assertArrayEquals(pub, Bech32.keyBytes(npub, "npub"));
    }

    @Test
    void nostrEventSignsAndVerifiesEndToEnd() {
        NostrEvents.SignedEvent e = NostrEvents.sign(key(5), 1_700_000_000L, NostrEvents.KIND_APP_DATA,
                java.util.List.of(java.util.List.of("d", "abc"), java.util.List.of("t", "argutus-market")),
                "{\"hello\":\"world\"}");
        assertTrue(NostrEvents.verify(e));
        NostrEvents.SignedEvent parsed = NostrEvents.parse(e.toJson());
        assertEquals(e.id(), parsed.id());
        assertEquals(e.content(), parsed.content());
        assertTrue(NostrEvents.verify(parsed));
        NostrEvents.SignedEvent forged = new NostrEvents.SignedEvent(e.id(), e.pubkey(), e.createdAt(), e.kind(),
                e.tags(), "{\"hello\":\"forged\"}", e.sig());
        assertFalse(NostrEvents.verify(forged));
    }
}
