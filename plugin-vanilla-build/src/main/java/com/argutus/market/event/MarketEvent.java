package com.argutus.market.event;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One committed economic act, remembered (SPEC §M9).
 *
 * The store DECIDES; the events REMEMBER. Every committed act —
 * a trade, a balance sweep, a settlement, a promotion, a
 * handback — appends exactly one of these, carrying everything
 * the admin rebuild tool needs to reconstruct the books: who,
 * what item, how many, at what price, the balance delta, and
 * the RESULTING state of every book the act touched.
 *
 * TAMPER-EVIDENCE: events form a per-instance hash chain. Each
 * event's id is the SHA-256 of its canonical form, which names
 * the previous event's id — rewrite or drop a link and the
 * chain no longer verifies.
 *
 * The data map is flat strings by design (see Json): numbers in
 * plain text, nested tables in the schema's delimited encodings.
 */
public record MarketEvent(long seq, String instanceId, long timestampMillis, String type,
                          Map<String, String> data, String prevId, String id) {

    public static final String GENESIS = "";

    // Event types (SPEC §M9 schema).
    public static final String TRADE_BUY = "TRADE_BUY";
    public static final String TRADE_SELL = "TRADE_SELL";
    public static final String PRICE_SNAPSHOT = "PRICE_SNAPSHOT";
    public static final String BALANCE_SNAPSHOT = "BALANCE_SNAPSHOT";
    public static final String SETTLE = "SETTLE";
    public static final String PROMOTION = "PROMOTION";
    public static final String HANDBACK = "HANDBACK";
    public static final String REBUILD_PROMOTED = "REBUILD_PROMOTED";
    public static final String TRANSFER = "TRANSFER";
    public static final String ADMIN_BALANCE = "ADMIN_BALANCE";
    public static final String PRICE_OVERRIDE = "PRICE_OVERRIDE";
    public static final String STOCK_SET = "STOCK_SET";
    public static final String BAN_SET = "BAN_SET";
    // 0.4.1 (§M21): the modded-item registry scan's seeding act.
    public static final String MODDED_SCAN = "MODDED_SCAN";
    // 0.3.0 (§M16): the decoupling acts.
    public static final String DIVINITY_IMPORT = "DIVINITY_IMPORT";
    public static final String STANDALONE_START = "STANDALONE_START";
    // 0.3.0 (§M17): mail acts — metadata only in the log; mail CONTENT
    // never rides the receipt stream (it travels NIP-17-wrapped, §M17).
    public static final String MAIL_SENT = "MAIL_SENT";
    public static final String MAIL_CLAIM = "MAIL_CLAIM";
    public static final String MAIL_DELIVERED = "MAIL_DELIVERED";
    public static final String MAIL_EXPIRED = "MAIL_EXPIRED";
    public static final String MAIL_FUND_RETURN = "MAIL_FUND_RETURN";
    public static final String DIRECTORY_UPDATE = "DIRECTORY_UPDATE";

    /** The id of an event with these fields: SHA-256 over the canonical form (which embeds prevId — the chain link). */
    public static String computeId(long seq, String instanceId, long timestampMillis, String type,
                                   Map<String, String> data, String prevId) {
        String canonical = seq + "\n" + instanceId + "\n" + timestampMillis + "\n" + type + "\n"
                + Json.writeObject(new LinkedHashMap<>(data)) + "\n" + prevId;
        return sha256Hex(canonical);
    }

    public static MarketEvent create(long seq, String instanceId, long timestampMillis, String type,
                                     Map<String, String> data, String prevId) {
        Map<String, String> copy = new LinkedHashMap<>(data);
        return new MarketEvent(seq, instanceId, timestampMillis, type, copy, prevId,
                computeId(seq, instanceId, timestampMillis, type, copy, prevId));
    }

    /** The wire form (one JSON object): the file log's line, and the Nostr event's content. */
    public String toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("seq", seq);
        m.put("instance", instanceId);
        m.put("ts", timestampMillis);
        m.put("type", type);
        m.put("prev", prevId);
        m.put("id", id);
        m.put("data", Json.writeObject(new LinkedHashMap<>(data)));
        return Json.writeObject(m);
    }

    public static MarketEvent fromJson(String json) {
        Map<String, String> m = Json.parseObject(json);
        Map<String, String> data = m.get("data") == null ? Map.of() : Json.parseObject(m.get("data"));
        return new MarketEvent(
                Long.parseLong(m.getOrDefault("seq", "0")),
                m.getOrDefault("instance", ""),
                Long.parseLong(m.getOrDefault("ts", "0")),
                m.getOrDefault("type", ""),
                data,
                m.getOrDefault("prev", GENESIS),
                m.getOrDefault("id", ""));
    }

    public boolean idValid() {
        return id.equals(computeId(seq, instanceId, timestampMillis, type, data, prevId));
    }

    public static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return hex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        return sb.toString();
    }

    public static byte[] unhex(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
