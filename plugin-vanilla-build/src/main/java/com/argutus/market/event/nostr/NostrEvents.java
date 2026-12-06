package com.argutus.market.event.nostr;

import com.argutus.market.event.Json;
import com.argutus.market.event.MarketEvent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * Nostr event construction (NIP-01): the id is the SHA-256 of
 * the canonical serialization [0, pubkey, created_at, kind,
 * tags, content]; the signature is BIP-340 Schnorr over the id.
 * Shared by the receipt log (§M9) and the public price feed
 * (§M10) — one signer, two very different streams.
 */
public final class NostrEvents {
    private NostrEvents() {}

    /** Application kind for Argutus Market data (NIP-78 application-specific data range). Receipts carry a unique d-tag per event; the price book carries d="price-book" and replaces itself. */
    public static final int KIND_APP_DATA = 30078;

    public record SignedEvent(String id, String pubkey, long createdAt, int kind,
                              List<List<String>> tags, String content, String sig) {
        public String toJson() {
            return "{\"id\":\"" + id + "\",\"pubkey\":\"" + pubkey + "\",\"created_at\":" + createdAt
                    + ",\"kind\":" + kind + ",\"tags\":" + tagsJson(tags)
                    + ",\"content\":" + Json.writeString(content) + ",\"sig\":\"" + sig + "\"}";
        }
    }

    public static String tagsJson(List<List<String>> tags) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < tags.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('[');
            List<String> tag = tags.get(i);
            for (int j = 0; j < tag.size(); j++) {
                if (j > 0) sb.append(',');
                sb.append(Json.writeString(tag.get(j)));
            }
            sb.append(']');
        }
        return sb.append(']').toString();
    }

    /** The unsigned event JSON a NIP-46 bunker is asked to sign (pubkey set; id/sig are the signer's to add). */
    public static String unsignedJson(String pubkeyHex, long createdAt, int kind, List<List<String>> tags, String content) {
        return "{\"pubkey\":\"" + pubkeyHex + "\",\"created_at\":" + createdAt + ",\"kind\":" + kind
                + ",\"tags\":" + tagsJson(tags) + ",\"content\":" + Json.writeString(content) + "}";
    }

    /** Parse tolerating a missing id/sig (unsigned events, bunker requests): absent fields come back empty. */
    public static SignedEvent parseLenient(String json) {
        String pubkey = stringField(json, "pubkey");
        String content = stringField(json, "content");
        if (pubkey == null || content == null) return null;
        String id = stringField(json, "id");
        String sig = stringField(json, "sig");
        return new SignedEvent(id == null ? "" : id, pubkey, longField(json, "created_at"),
                (int) longField(json, "kind"), tagsField(json), content, sig == null ? "" : sig);
    }

    public static String computeId(String pubkeyHex, long createdAt, int kind, List<List<String>> tags, String content) {
        StringBuilder sb = new StringBuilder("[0,\"").append(pubkeyHex).append("\",").append(createdAt).append(',').append(kind).append(",[");
        for (int i = 0; i < tags.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('[');
            List<String> tag = tags.get(i);
            for (int j = 0; j < tag.size(); j++) {
                if (j > 0) sb.append(',');
                sb.append(Json.writeString(tag.get(j)));
            }
            sb.append(']');
        }
        sb.append("],").append(Json.writeString(content)).append(']');
        try {
            return MarketEvent.hex(MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static SignedEvent sign(byte[] seckey, long createdAt, int kind, List<List<String>> tags, String content) {
        String pubkey = MarketEvent.hex(Schnorr.pubkey(seckey));
        String id = computeId(pubkey, createdAt, kind, tags, content);
        byte[] sig = Schnorr.sign(MarketEvent.unhex(id), seckey);
        return new SignedEvent(id, pubkey, createdAt, kind, tags, content, MarketEvent.hex(sig));
    }

    /** Verify a received event end to end: the id recomputes and the signature verifies against it. */
    public static boolean verify(SignedEvent e) {
        if (!computeId(e.pubkey(), e.createdAt(), e.kind(), e.tags(), e.content()).equals(e.id())) return false;
        return Schnorr.verify(MarketEvent.unhex(e.id()), MarketEvent.unhex(e.pubkey()), MarketEvent.unhex(e.sig()));
    }

    /**
     * Tolerant parse of a relay's event JSON (relay messages are
     * nested; our own flat codec doesn't apply). Fields are pulled
     * by key search and the result is only ever trusted after
     * verify() — a malformed or forged event fails there, not here.
     */
    public static SignedEvent parse(String json) {
        String id = stringField(json, "id");
        String pubkey = stringField(json, "pubkey");
        String sig = stringField(json, "sig");
        String content = stringField(json, "content");
        long createdAt = longField(json, "created_at");
        int kind = (int) longField(json, "kind");
        List<List<String>> tags = tagsField(json);
        if (id == null || pubkey == null || sig == null || content == null) return null;
        return new SignedEvent(id, pubkey, createdAt, kind, tags, content, sig);
    }

    private static String stringField(String json, String field) {
        String needle = "\"" + field + "\":\"";
        int at = json.indexOf(needle);
        if (at < 0) return null;
        int start = at + needle.length();
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                char e = json.charAt(++i);
                switch (e) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> { sb.append((char) Integer.parseInt(json.substring(i + 1, i + 5), 16)); i += 4; }
                    default -> sb.append(e);
                }
            } else if (c == '"') {
                return sb.toString();
            } else sb.append(c);
        }
        return null;
    }

    private static long longField(String json, String field) {
        String needle = "\"" + field + "\":";
        int at = json.indexOf(needle);
        if (at < 0) return 0;
        int start = at + needle.length();
        int end = start;
        while (end < json.length() && (Character.isDigit(json.charAt(end)) || json.charAt(end) == '-')) end++;
        try { return Long.parseLong(json.substring(start, end)); } catch (NumberFormatException e) { return 0; }
    }

    private static List<List<String>> tagsField(String json) {
        String needle = "\"tags\":";
        int at = json.indexOf(needle);
        if (at < 0) return List.of();
        int start = json.indexOf('[', at);
        if (start < 0) return List.of();
        // Walk the tags array with a string-aware scanner.
        java.util.List<List<String>> tags = new java.util.ArrayList<>();
        int i = start + 1;
        List<String> current = null;
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == '[') { current = new java.util.ArrayList<>(); i++; }
            else if (c == ']') {
                if (current != null) { tags.add(current); current = null; i++; }
                else break; // end of the tags array
            } else if (c == '"') {
                // reuse the string scanner by slicing from here
                int end = i + 1;
                StringBuilder sb = new StringBuilder();
                while (end < json.length()) {
                    char ch = json.charAt(end);
                    if (ch == '\\' && end + 1 < json.length()) { sb.append(json.charAt(end + 1)); end += 2; }
                    else if (ch == '"') break;
                    else { sb.append(ch); end++; }
                }
                if (current != null) current.add(sb.toString());
                i = end + 1;
            } else i++;
        }
        return tags;
    }
}
