package com.argutus.market.logic;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * The /sellall argument grammar (§M20, 0.4.0 — GAP-7).
 *
 * Divinity takes ONE argument, split on commas; a leading
 * {@code !} makes the WHOLE list an exclusion list:
 * {@code /sellall !dirt,stone} sells everything EXCEPT dirt
 * and stone. Argutus 0.3.x parsed space-separated arguments
 * with a per-item {@code !}, so the Divinity form
 * {@code !dirt,stone} produced one exclude-key "dirt,stone"
 * that matched nothing — and EVERYTHING sold, the protected
 * items included. That direction was dangerous, not just
 * divergent.
 *
 * The unified grammar (a superset holding both shapes):
 * each whitespace argument is split on commas; a leading
 * {@code !} on an argument marks every part of THAT
 * argument as an exclusion; otherwise every part is an
 * inclusion. So {@code !dirt,stone}, {@code dirt,stone},
 * {@code dirt stone}, {@code !dirt stone} and
 * {@code dirt,!stone} all mean what a Divinity player
 * means. Names resolve through the caller's resolver
 * (canonical keys + the alias table); blank parts drop.
 */
public final class SellAllList {
    private SellAllList() {}

    public record Parsed(List<String> include, List<String> exclude) {}

    public static Parsed parse(String[] args, Function<String, String> resolver) {
        List<String> include = new ArrayList<>();
        List<String> exclude = new ArrayList<>();
        if (args != null) {
            for (String arg : args) {
                if (arg == null) continue;
                String a = arg.trim();
                if (a.isEmpty()) continue;
                boolean excl = a.startsWith("!");
                if (excl) a = a.substring(1);
                for (String part : a.split(",")) {
                    String name = part.trim();
                    if (name.isEmpty()) continue;
                    String key = resolver.apply(name);
                    if (key == null || key.isEmpty()) continue;
                    (excl ? exclude : include).add(key);
                }
            }
        }
        return new Parsed(List.copyOf(include), List.copyOf(exclude));
    }
}
