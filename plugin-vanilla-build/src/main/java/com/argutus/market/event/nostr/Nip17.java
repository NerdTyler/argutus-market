package com.argutus.market.event.nostr;

import com.argutus.market.event.Json;
import com.argutus.market.event.MarketEvent;

import java.security.SecureRandom;
import java.util.List;
import java.util.Map;

/**
 * NIP-17 private direct messages — the federation trend
 * transport (§M11): a kind-14 rumor, sealed (kind 13, NIP-44 to
 * the recipient, signed by the sender), gift-wrapped (kind
 * 1059, NIP-44 to the recipient under an ephemeral key). Trade
 * VOLUMES are not public data, so trends travel sealed — the
 * public feed stays prices-only, unchanged.
 *
 * The encryption sits behind DmCrypto: with a local identity
 * the key is on the box; with a bunker identity the NIP-46
 * nip44_encrypt / nip44_decrypt methods do the cryptography
 * and the key still never leaves the bunker.
 */
public final class Nip17 {
    private Nip17() {}

    public static final int KIND_RUMOR = 14;
    public static final int KIND_SEAL = 13;
    public static final int KIND_GIFT_WRAP = 1059;

    /** NIP-44 encrypt/decrypt for DMs, from whichever identity mode is active. */
    public interface DmCrypto {
        String pubkeyHex();
        String encrypt(String plaintext, String recipientPubkeyHex);
        String decrypt(String payload, String senderPubkeyHex);
    }

    /** DmCrypto over a locally held key (AUTO / OWN_KEY modes). */
    public static final class LocalDmCrypto implements DmCrypto {
        private final byte[] key;
        public LocalDmCrypto(byte[] seckey) { this.key = seckey.clone(); }
        @Override public String pubkeyHex() { return MarketEvent.hex(Schnorr.pubkey(key)); }
        @Override public String encrypt(String plaintext, String recipientPubkeyHex) {
            return Nip44.encrypt(plaintext, key, MarketEvent.unhex(recipientPubkeyHex));
        }
        @Override public String decrypt(String payload, String senderPubkeyHex) {
            return Nip44.decrypt(payload, key, MarketEvent.unhex(senderPubkeyHex));
        }
    }

    /** DmCrypto over a NIP-46 bunker (BUNKER mode): the bunker's nip44 methods do the work. */
    public static final class BunkerDmCrypto implements DmCrypto {
        private final BunkerSigner signer;
        private final BunkerSigner.BunkerRpc rpc;
        public BunkerDmCrypto(BunkerSigner signer, BunkerSigner.BunkerRpc rpc) {
            this.signer = signer;
            this.rpc = rpc;
        }
        @Override public String pubkeyHex() { return signer.pubkeyHex(); }
        @Override public String encrypt(String plaintext, String recipientPubkeyHex) {
            return rpc.call("nip44_encrypt", List.of(recipientPubkeyHex, plaintext));
        }
        @Override public String decrypt(String payload, String senderPubkeyHex) {
            return rpc.call("nip44_decrypt", List.of(senderPubkeyHex, payload));
        }
    }

    public record Unwrapped(String senderPubkey, String content) {}

    /**
     * Wrap a DM for a recipient. The signer signs the seal; the
     * crypto encrypts. Timestamps jitter per NIP-17 (the wrap's
     * created_at is randomized up to two days back).
     */
    public static NostrEvents.SignedEvent wrap(String content, NostrSigner signer, DmCrypto crypto,
                                               String recipientPubkeyHex, long nowSeconds) {
        Map<String, Object> rumor = new java.util.LinkedHashMap<>();
        rumor.put("pubkey", signer.pubkeyHex());
        rumor.put("created_at", nowSeconds);
        rumor.put("kind", KIND_RUMOR);
        rumor.put("tags", List.of(List.of("p", recipientPubkeyHex)));
        rumor.put("content", content);
        String rumorJson = rumorJson(rumor);
        String sealedContent = crypto.encrypt(rumorJson, recipientPubkeyHex);
        NostrEvents.SignedEvent seal = signer.signEvent(nowSeconds, KIND_SEAL,
                List.of(List.of("p", recipientPubkeyHex)), sealedContent);
        byte[] ephemeral = new byte[32];
        SecureRandom random = new SecureRandom();
        while (true) {
            random.nextBytes(ephemeral);
            try { Schnorr.pubkey(ephemeral); break; } catch (IllegalArgumentException retry) { /* redraw */ }
        }
        String wrappedContent = Nip44.encrypt(sealJson(seal), ephemeral, MarketEvent.unhex(recipientPubkeyHex));
        long jittered = nowSeconds - (Math.abs(random.nextLong()) % (2L * 24 * 3600));
        return NostrEvents.sign(ephemeral, jittered, KIND_GIFT_WRAP,
                List.of(List.of("p", recipientPubkeyHex)), wrappedContent);
    }

    /**
     * Unwrap a gift wrap addressed to us. Every layer is checked:
     * the seal must verify as a signature, and the rumor inside
     * must name the seal's signer as its author. Anything else is
     * refused (null), never half-trusted.
     */
    public static Unwrapped unwrap(NostrEvents.SignedEvent giftWrap, DmCrypto crypto) {
        try {
            if (giftWrap.kind() != KIND_GIFT_WRAP) return null;
            String sealJson = crypto.decrypt(giftWrap.content(), giftWrap.pubkey());
            NostrEvents.SignedEvent seal = NostrEvents.parse(sealJson);
            if (seal == null || seal.kind() != KIND_SEAL || !NostrEvents.verify(seal)) return null;
            String rumorJson = crypto.decrypt(seal.content(), seal.pubkey());
            // The rumor carries a nested tags array — extract the two flat fields we
            // authorize on (author + content) directly; the flat codec stays flat-only.
            String author = extractStringField(rumorJson, "pubkey");
            if (author == null || !author.equals(seal.pubkey())) return null;
            String content = extractStringField(rumorJson, "content");
            return content == null ? null : new Unwrapped(seal.pubkey(), content);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static String rumorJson(Map<String, Object> rumor) {
        StringBuilder sb = new StringBuilder("{");
        sb.append("\"pubkey\":").append(Json.writeString((String) rumor.get("pubkey")));
        sb.append(",\"created_at\":").append(rumor.get("created_at"));
        sb.append(",\"kind\":").append(KIND_RUMOR);
        sb.append(",\"tags\":").append(NostrEvents.tagsJson(List.of(List.of("p", extractRecipient(rumor)))));
        sb.append(",\"content\":").append(Json.writeString((String) rumor.get("content")));
        return sb.append('}').toString();
    }

    @SuppressWarnings("unchecked")
    private static String extractRecipient(Map<String, Object> rumor) {
        List<List<String>> tags = (List<List<String>>) rumor.get("tags");
        return tags.get(0).get(1);
    }

    /** Extract one string field from a JSON object by key, tolerating nested neighbours. Null when absent/malformed. */
    private static String extractStringField(String json, String key) {
        String needle = "\"" + key + "\"";
        int at = json.indexOf(needle);
        while (at >= 0) {
            int colon = json.indexOf(':', at + needle.length());
            if (colon < 0) return null;
            int i = colon + 1;
            while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
            if (i >= json.length() || json.charAt(i) != '"') return null;
            try { return Json.parseString(json.substring(i)); }
            catch (RuntimeException ex) { return null; }
        }
        return null;
    }

    private static String sealJson(NostrEvents.SignedEvent seal) {
        return seal.toJson();
    }
}
