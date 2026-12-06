package com.argutus.market.event.nostr;

import com.argutus.market.event.MarketEvent;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * NIP-44 anchors: a payload encrypted for a keypair decrypts
 * with the other side of the conversation, and the MAC refuses
 * tampered payloads and wrong keys. (Self-consistent round-trip
 * coverage — the padding/curve wiring is exercised end to end;
 * live third-party bunker interop is a separate, stated limit.)
 */
class Nip44Test {

    private static byte[] key(int b) {
        byte[] k = new byte[32];
        k[31] = (byte) b;
        return k;
    }

    @Test
    void roundTripsBetweenTwoKeypairs() {
        byte[] a = key(11), b = key(22);
        String payload = Nip44.encrypt("{\"id\":\"1\",\"method\":\"connect\",\"params\":[]}", a, Schnorr.pubkey(b));
        assertEquals("{\"id\":\"1\",\"method\":\"connect\",\"params\":[]}", Nip44.decrypt(payload, b, Schnorr.pubkey(a)));
        // …and back the other way.
        String back = Nip44.encrypt("{\"id\":\"1\",\"result\":\"ack\"}", b, Schnorr.pubkey(a));
        assertEquals("{\"id\":\"1\",\"result\":\"ack\"}", Nip44.decrypt(back, a, Schnorr.pubkey(b)));
    }

    @Test
    void longPayloadsRoundTrip() {
        byte[] a = key(3), b = key(4);
        String longText = "x".repeat(1500) + "— tail";
        assertEquals(longText, Nip44.decrypt(Nip44.encrypt(longText, a, Schnorr.pubkey(b)), b, Schnorr.pubkey(a)));
    }

    @Test
    void tamperedPayloadIsRejected() {
        byte[] a = key(5), b = key(6);
        String payload = Nip44.encrypt("secret envelope", a, Schnorr.pubkey(b));
        char[] chars = payload.toCharArray();
        int mid = chars.length / 2;
        chars[mid] = chars[mid] == 'A' ? 'B' : 'A';
        assertThrows(IllegalArgumentException.class, () -> Nip44.decrypt(new String(chars), b, Schnorr.pubkey(a)));
    }

    @Test
    void wrongKeyIsRejected() {
        byte[] a = key(7), b = key(8), c = key(9);
        String payload = Nip44.encrypt("for b only", a, Schnorr.pubkey(b));
        assertThrows(IllegalArgumentException.class, () -> Nip44.decrypt(payload, c, Schnorr.pubkey(a)));
    }
}
