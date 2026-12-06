package com.argutus.market.event;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The §M9 event schema's delimited encodings: flat-string event
 * data carries tables as "KEY=p,q,e;KEY2=p,q,e" (price tables)
 * and "uuid=amount;uuid=amount" (balance tables). Deterministic
 * (insertion order preserved), parseable without a JSON engine,
 * and identical in the file log and on the relays.
 */
public final class EventData {
    private EventData() {}

    public static String encodePrices(Map<String, double[]> table) {
        StringBuilder sb = new StringBuilder();
        table.forEach((k, v) -> {
            if (sb.length() > 0) sb.append(';');
            sb.append(k).append('=').append(num(v[0])).append(',').append(num(v[1])).append(',').append(num(v[2]));
        });
        return sb.toString();
    }

    public static Map<String, double[]> decodePrices(String encoded) {
        Map<String, double[]> out = new LinkedHashMap<>();
        if (encoded == null || encoded.isBlank()) return out;
        for (String part : encoded.split(";")) {
            int eq = part.indexOf('=');
            if (eq < 0) continue;
            String[] nums = part.substring(eq + 1).split(",");
            if (nums.length != 3) continue;
            out.put(part.substring(0, eq), new double[]{
                    Double.parseDouble(nums[0]), Double.parseDouble(nums[1]), Double.parseDouble(nums[2])});
        }
        return out;
    }

    public static String encodeBalances(Map<UUID, Double> balances) {
        StringBuilder sb = new StringBuilder();
        balances.forEach((k, v) -> {
            if (sb.length() > 0) sb.append(';');
            sb.append(k).append('=').append(num(v));
        });
        return sb.toString();
    }

    public static Map<UUID, Double> decodeBalances(String encoded) {
        Map<UUID, Double> out = new LinkedHashMap<>();
        if (encoded == null || encoded.isBlank()) return out;
        for (String part : encoded.split(";")) {
            int eq = part.indexOf('=');
            if (eq < 0) continue;
            try {
                out.put(UUID.fromString(part.substring(0, eq)), Double.parseDouble(part.substring(eq + 1)));
            } catch (IllegalArgumentException ignored) {}
        }
        return out;
    }

    /** Full-precision round-trip formatting (event data must rebuild EXACTLY, so no rounding here). */
    public static String num(double v) {
        return Double.toString(v);
    }
}
