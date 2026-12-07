package com.argutus.market.mail;

import com.argutus.market.event.nostr.Nip17;
import com.argutus.market.event.nostr.NostrEvents;
import com.argutus.market.event.nostr.NostrSigner;
import com.argutus.market.event.nostr.NostrTransport;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * The mail courier (§M17): mail content moves between market
 * instances as NIP-17 gift wraps over the sync relays. A mail
 * payload is wrapped TO THE MARKET IDENTITY ITSELF — the
 * fleet's instances share one market identity, so every
 * instance can unwrap what any instance sent, and nobody else
 * can read a word of it. The relays see sealed envelopes only:
 * the body, the money note, and the item payloads never appear
 * in plaintext on any relay (a test asserts exactly that).
 *
 * The same inbox carries the npub-link proofs: wraps addressed
 * to the market identity from OTHER keys are not mail (mail is
 * self-addressed by construction) — they are candidate link
 * challenges, classified here and judged by MailService
 * against live challenges. A wrap that fails to unwrap (bad
 * signature, wrong layers) is dropped, never half-trusted —
 * Nip17.unwrap enforces that.
 */
public final class MailCourier {

    /** A link-proof candidate: a DM from a player npub to the market npub. Content is judged against challenges by MailService. */
    public record LinkProof(String senderPubkeyHex, String content) {}

    public record Inbox(List<MailPiece> pieces, List<LinkProof> proofs) {}

    private final NostrSigner signer;
    private final NostrTransport transport;
    private final Logger logger;

    public MailCourier(NostrSigner signer, NostrTransport transport, Logger logger) {
        this.signer = signer;
        this.transport = transport;
        this.logger = logger;
    }

    public String marketPubkey() { return signer.pubkeyHex(); }

    public boolean canSend() { return signer.dmCrypto() != null; }

    /** Wrap + publish one mail piece to the market identity (the fleet's shared mailbox key). False = not published (relay down, no DM crypto) — the outbox retries. */
    public boolean sendPiece(MailPiece piece) {
        return wrapAndPublish(signer.pubkeyHex(), MailCodec.encode(piece));
    }

    /** A NIP-17 notification to a player's linked npub: arrival only, NEVER the mail body or its contents. */
    public boolean sendNotification(String npubHex, String text) {
        return wrapAndPublish(npubHex, text);
    }

    private boolean wrapAndPublish(String recipientPubkeyHex, String content) {
        try {
            var crypto = signer.dmCrypto();
            if (crypto == null) return false;
            var wrap = Nip17.wrap(content, signer, crypto, recipientPubkeyHex, System.currentTimeMillis() / 1000);
            return transport.publish(wrap.toJson());
        } catch (RuntimeException ex) {
            logger.fine("ArgutusMarket mail: wrap/publish failed (" + ex.getMessage() + ")");
            return false;
        }
    }

    /**
     * Fetch this instance's DM inbox from the relays and sort
     * it: self-sent wraps that decode as mail are mail; wraps
     * from any other sender are link-proof candidates. Never
     * throws; a relay outage reads as an empty inbox.
     */
    public Inbox fetchInbox(int limit) {
        List<MailPiece> pieces = new ArrayList<>();
        List<LinkProof> proofs = new ArrayList<>();
        var crypto = signer.dmCrypto();
        if (crypto == null) return new Inbox(pieces, proofs);
        List<String> raw;
        try {
            raw = transport.fetchGiftWraps(signer.pubkeyHex(), limit);
        } catch (RuntimeException ex) {
            return new Inbox(pieces, proofs);
        }
        for (String json : raw) {
            try {
                NostrEvents.SignedEvent wrap = NostrEvents.parse(json);
                if (wrap == null) continue;
                var unwrapped = Nip17.unwrap(wrap, crypto);
                if (unwrapped == null) continue; // forged, torn, or not for us — dropped whole
                if (unwrapped.senderPubkey().equals(signer.pubkeyHex())) {
                    MailPiece piece = MailCodec.decode(unwrapped.content());
                    if (piece != null) pieces.add(piece);
                } else {
                    proofs.add(new LinkProof(unwrapped.senderPubkey(), unwrapped.content()));
                }
            } catch (RuntimeException ignored) {}
        }
        return new Inbox(pieces, proofs);
    }
}
