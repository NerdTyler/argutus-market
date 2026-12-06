package com.argutus.market.event;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A deliberately tiny JSON codec for FLAT objects (string keys;
 * string / number / boolean values) — the only shape market
 * events (§M9) and Nostr event contents take in this plugin.
 * Nested data rides inside values as compact delimited strings
 * (the event schema's own encodings), so no general JSON parser
 * is needed and none is trusted.
 */
public final class Json {
    private Json() {}

    public static String writeObject(Map<String, ?> values) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, ?> e : values.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            writeString(sb, e.getKey());
            sb.append(':');
            Object v = e.getValue();
            if (v == null) sb.append("null");
            else if (v instanceof Number || v instanceof Boolean) sb.append(v);
            else writeString(sb, String.valueOf(v));
        }
        return sb.append('}').toString();
    }

    public static String writeString(String s) {
        StringBuilder sb = new StringBuilder();
        writeString(sb, s);
        return sb.toString();
    }

    private static void writeString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
    }

    /** Parse a flat JSON object into string-valued entries (numbers/booleans keep their literal text). Throws on malformed input. */
    public static Map<String, String> parseObject(String json) {
        Map<String, String> out = new LinkedHashMap<>();
        Cursor c = new Cursor(json);
        c.ws();
        c.expect('{');
        c.ws();
        if (c.peek() == '}') { c.i++; return out; }
        while (true) {
            c.ws();
            String key = c.string();
            c.ws();
            c.expect(':');
            c.ws();
            String value;
            if (c.peek() == '"') value = c.string();
            else {
                int start = c.i;
                while (c.i < json.length() && ",}] \t\r\n".indexOf(json.charAt(c.i)) < 0) c.i++;
                value = json.substring(start, c.i);
                if (value.equals("null")) value = null;
            }
            out.put(key, value);
            c.ws();
            char ch = c.peek();
            if (ch == ',') { c.i++; continue; }
            if (ch == '}') { c.i++; break; }
            throw new IllegalArgumentException("unexpected '" + ch + "' in JSON object");
        }
        return out;
    }

    /** Parse a JSON string literal (used for Nostr serialization checks). */
    public static String parseString(String json) {
        Cursor c = new Cursor(json);
        c.ws();
        return c.string();
    }

    private static final class Cursor {
        final String s;
        int i;
        Cursor(String s) { this.s = s; }
        void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
        char peek() { if (i >= s.length()) throw new IllegalArgumentException("unexpected end of JSON"); return s.charAt(i); }
        void expect(char ch) { if (peek() != ch) throw new IllegalArgumentException("expected '" + ch + "'"); i++; }
        String string() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (i >= s.length()) throw new IllegalArgumentException("unterminated string");
                char ch = s.charAt(i++);
                if (ch == '"') break;
                if (ch == '\\') {
                    if (i >= s.length()) throw new IllegalArgumentException("unterminated escape");
                    char e = s.charAt(i++);
                    switch (e) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'u' -> { sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; }
                        default -> throw new IllegalArgumentException("bad escape \\" + e);
                    }
                } else sb.append(ch);
            }
            return sb.toString();
        }
    }
}
