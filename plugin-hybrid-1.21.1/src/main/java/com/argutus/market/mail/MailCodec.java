package com.argutus.market.mail;

import com.argutus.market.event.EventData;
import com.argutus.market.event.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The mail wire encoding (§M17): a MailPiece as ONE flat JSON
 * object — the NIP-17 rumor content. Attachments ride as
 * newline-joined flat JSON objects of their own (the Json
 * codec escapes raw newlines inside values, so the join is
 * unambiguous); maps inside an attachment use the event
 * schema's delimited encodings. The exact-form payload is
 * base64 — opaque bytes, never interpreted on the wire.
 *
 * This content exists ONLY inside gift wraps (encrypted) and
 * in the local mail store. It never appears in the receipt
 * log, the price feed, or any public stream.
 */
public final class MailCodec {
    private MailCodec() {}

    public static String encode(MailPiece p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mail", "1");
        m.put("id", p.id().toString());
        m.put("from", p.from().toString());
        m.put("from-name", p.fromName());
        m.put("to", p.to().toString());
        m.put("to-name", p.toName());
        m.put("created", p.createdAtMillis());
        m.put("expires", p.expiresAtMillis());
        m.put("body", p.body());
        m.put("money", EventData.num(p.money()));
        m.put("fund", EventData.num(p.fund()));
        List<String> atts = new ArrayList<>();
        for (MailPiece.Attachment a : p.attachments()) atts.add(encodeAttachment(a));
        m.put("items", String.join("\n", atts));
        return Json.writeObject(m);
    }

    private static String encodeAttachment(MailPiece.Attachment a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", a.key());
        m.put("count", a.count());
        m.put("enchants", encodeIntMap(a.enchants()));
        if (a.displayName() != null) m.put("name", a.displayName());
        m.put("lore", String.join("\n", a.lore()));
        m.put("damage", EventData.num(a.damageFraction()));
        m.put("unbreakable", a.unbreakable() ? "1" : "0");
        m.put("components", Json.writeObject(new LinkedHashMap<>(a.components())));
        if (a.exactPlatform() != null) m.put("exact-platform", a.exactPlatform());
        if (a.exactData() != null) m.put("exact-data", a.exactData());
        m.put("display", a.display());
        return Json.writeObject(m);
    }

    /** Decode a wrap's content. Null when it is not a mail payload (a link proof, a trend report, noise). */
    public static MailPiece decode(String content) {
        if (content == null) return null;
        Map<String, String> m;
        try { m = Json.parseObject(content); } catch (RuntimeException bad) { return null; }
        if (!"1".equals(m.get("mail"))) return null;
        try {
            List<MailPiece.Attachment> atts = new ArrayList<>();
            String items = m.getOrDefault("items", "");
            if (!items.isBlank()) {
                for (String line : items.split("\n")) {
                    MailPiece.Attachment a = decodeAttachment(line);
                    if (a != null) atts.add(a);
                }
            }
            return new MailPiece(
                    UUID.fromString(m.get("id")),
                    UUID.fromString(m.get("from")),
                    m.getOrDefault("from-name", ""),
                    UUID.fromString(m.get("to")),
                    m.getOrDefault("to-name", ""),
                    Long.parseLong(m.getOrDefault("created", "0")),
                    Long.parseLong(m.getOrDefault("expires", "0")),
                    m.getOrDefault("body", ""),
                    Double.parseDouble(m.getOrDefault("money", "0")),
                    Double.parseDouble(m.getOrDefault("fund", "0")),
                    atts);
        } catch (RuntimeException bad) {
            return null;
        }
    }

    private static MailPiece.Attachment decodeAttachment(String json) {
        Map<String, String> m;
        try { m = Json.parseObject(json); } catch (RuntimeException bad) { return null; }
        Map<String, String> comps = new LinkedHashMap<>();
        String compText = m.getOrDefault("components", "");
        if (!compText.isBlank()) {
            try { comps.putAll(Json.parseObject(compText)); } catch (RuntimeException ignored) {}
        }
        String loreText = m.getOrDefault("lore", "");
        return new MailPiece.Attachment(
                m.getOrDefault("key", ""),
                parseInt(m.get("count"), 0),
                decodeIntMap(m.getOrDefault("enchants", "")),
                m.get("name"),
                loreText.isBlank() ? List.of() : List.of(loreText.split("\n")),
                parseDouble(m.get("damage"), 0),
                "1".equals(m.getOrDefault("unbreakable", "0")),
                comps,
                m.get("exact-platform"),
                m.get("exact-data"),
                m.getOrDefault("display", ""));
    }

    private static String encodeIntMap(Map<String, Integer> map) {
        StringBuilder sb = new StringBuilder();
        map.forEach((k, v) -> {
            if (sb.length() > 0) sb.append(';');
            sb.append(k).append('=').append(v);
        });
        return sb.toString();
    }

    private static Map<String, Integer> decodeIntMap(String encoded) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (encoded == null || encoded.isBlank()) return out;
        for (String part : encoded.split(";")) {
            int eq = part.indexOf('=');
            if (eq < 0) continue;
            try { out.put(part.substring(0, eq), Integer.parseInt(part.substring(eq + 1))); }
            catch (NumberFormatException ignored) {}
        }
        return out;
    }

    private static int parseInt(String s, int fallback) {
        try { return s == null ? fallback : Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return fallback; }
    }

    private static double parseDouble(String s, double fallback) {
        try { return s == null ? fallback : Double.parseDouble(s.trim()); } catch (NumberFormatException e) { return fallback; }
    }
}
