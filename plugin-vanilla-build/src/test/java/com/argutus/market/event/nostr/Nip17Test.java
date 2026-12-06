package com.argutus.market.event.nostr;

import org.junit.jupiter.api.Test;

import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** NIP-17: a wrapped DM unwraps for its recipient only, and the author inside must match the seal's signer. */
class Nip17Test {

    private static byte[] key(int b) {
        byte[] k = new byte[32];
        k[31] = (byte) b;
        return k;
    }

    @Test
    void giftWrapRoundTripsForTheRecipient() {
        byte[] sender = key(21), recipient = key(22);
        LocalSigner signer = new LocalSigner(sender, NostrSigner.Mode.AUTO);
        Nip17.DmCrypto senderCrypto = new Nip17.LocalDmCrypto(sender);
        Nip17.DmCrypto recipientCrypto = new Nip17.LocalDmCrypto(recipient);
        var wrap = Nip17.wrap("{\"app\":\"argutus-market\",\"type\":\"join-request\"}",
                signer, senderCrypto, signerPubkey(recipient), 1_700_000_000L);
        assertEquals(Nip17.KIND_GIFT_WRAP, wrap.kind());
        Nip17.Unwrapped out = Nip17.unwrap(wrap, recipientCrypto);
        assertEquals(signerPubkey(sender), out.senderPubkey());
        assertEquals("{\"app\":\"argutus-market\",\"type\":\"join-request\"}", out.content());
    }

    @Test
    void aThirdPartyCannotUnwrap() {
        byte[] sender = key(31), recipient = key(32), spy = key(33);
        LocalSigner signer = new LocalSigner(sender, NostrSigner.Mode.AUTO);
        var wrap = Nip17.wrap("trends", signer, new Nip17.LocalDmCrypto(sender), signerPubkey(recipient), 1_700_000_000L);
        assertNull(Nip17.unwrap(wrap, new Nip17.LocalDmCrypto(spy)));
    }

    private static String signerPubkey(byte[] key) {
        return com.argutus.market.event.MarketEvent.hex(Schnorr.pubkey(key));
    }
}
