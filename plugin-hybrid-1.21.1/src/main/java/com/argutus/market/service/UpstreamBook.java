package com.argutus.market.service;

import com.argutus.market.event.MarketEvent;
import com.argutus.market.event.nostr.NostrEvents;
import com.argutus.market.event.nostr.NostrTransport;
import com.argutus.market.store.SharedMarketStore;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The upstream book feed client (§M11, seed mode): read another
 * market's PUBLIC price book (its signed kind-30078 price-book
 * event) and import it as this book's starting snapshot.
 *
 * Read-only and signature-verified: the event must be authored
 * by the configured upstream npub and verify end to end, or it
 * is rejected — unsigned or wrongly-signed book data never
 * lands. Consuming sends NOTHING anywhere: it is a subscription
 * to public signed events, full stop (no phone-home, ever).
 */
public final class UpstreamBook {
    private UpstreamBook() {}

    public record Book(long day, Map<String, SharedMarketStore.PricePoint> entries) {}

    /** Fetch and verify the upstream's current book; empty when unreachable, absent, or unverifiable. */
    public static Optional<Book> fetchBook(NostrTransport transport, String upstreamPubkeyHex) {
        List<String> raw = transport.fetch(NostrEvents.KIND_APP_DATA, List.of(upstreamPubkeyHex), 50);
        NostrEvents.SignedEvent best = null;
        for (String json : raw) {
            try {
                NostrEvents.SignedEvent e = NostrEvents.parse(json);
                if (e == null || e.kind() != NostrEvents.KIND_APP_DATA) continue;
                if (!e.pubkey().equals(upstreamPubkeyHex)) continue;
                boolean isBook = e.tags().stream().anyMatch(t -> t.size() >= 2 && t.get(0).equals("d") && t.get(1).equals("price-book"));
                if (!isBook) continue;
                if (!NostrEvents.verify(e)) continue; // forged or torn: not a book
                if (best == null || e.createdAt() > best.createdAt()) best = e;
            } catch (RuntimeException ignored) {}
        }
        if (best == null) return Optional.empty();
        return parseBook(best.content());
    }

    /**
     * Parse a price-book content payload (the §M10 feed shape):
     * {"app":"argutus-market","kind":"price-book","day":N,"items":{KEY:{"price":p,"stock":s,"elasticity":e}}}.
     * A hand scanner — the payload is nested, and the market's
     * flat codec deliberately does not grow a JSON engine for it.
     */
    public static Optional<Book> parseBook(String content) {
        try {
            if (content == null || !content.contains("\"price-book\"")) return Optional.empty();
            long day = longAfter(content, "\"day\":");
            int itemsAt = content.indexOf("\"items\":");
            if (itemsAt < 0) return Optional.empty();
            int start = content.indexOf('{', itemsAt + 8);
            if (start < 0) return Optional.empty();
            Map<String, SharedMarketStore.PricePoint> entries = new LinkedHashMap<>();
            int i = start + 1;
            while (i < content.length()) {
                // read one "KEY":{...} member
                int q1 = content.indexOf('"', i);
                if (q1 < 0) break;
                int q2 = content.indexOf('"', q1 + 1);
                if (q2 < 0) break;
                String key = content.substring(q1 + 1, q2);
                int objStart = content.indexOf('{', q2);
                if (objStart < 0) break;
                int objEnd = matchingBrace(content, objStart);
                if (objEnd < 0) break;
                String obj = content.substring(objStart, objEnd + 1);
                double price = doubleAfter(obj, "\"price\":");
                double stock = doubleAfter(obj, "\"stock\":");
                double elasticity = doubleAfter(obj, "\"elasticity\":");
                if (price > 0) {
                    entries.put(key, new SharedMarketStore.PricePoint(price, Math.max(0, stock),
                            Double.isNaN(elasticity) ? SharedMarketStore.REFERENCE_ELASTICITY : elasticity));
                }
                i = objEnd + 1;
                // a closing brace of the items object ends the walk
                int next = i;
                while (next < content.length() && Character.isWhitespace(content.charAt(next))) next++;
                if (next < content.length() && content.charAt(next) == '}') break;
            }
            if (entries.isEmpty()) return Optional.empty();
            return Optional.of(new Book(day, entries));
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    private static int matchingBrace(String s, int open) {
        int depth = 0;
        boolean inString = false;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inString) {
                if (c == '\\') i++;
                else if (c == '"') inString = false;
            } else if (c == '"') inString = true;
            else if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return i;
        }
        return -1;
    }

    private static long longAfter(String s, String needle) {
        double d = doubleAfter(s, needle);
        return Double.isNaN(d) ? 0 : (long) d;
    }

    private static double doubleAfter(String s, String needle) {
        int at = s.indexOf(needle);
        if (at < 0) return Double.NaN;
        int start = at + needle.length();
        int end = start;
        while (end < s.length() && "+-0123456789.eE".indexOf(s.charAt(end)) >= 0) end++;
        try { return Double.parseDouble(s.substring(start, end)); } catch (NumberFormatException e) { return Double.NaN; }
    }
}
