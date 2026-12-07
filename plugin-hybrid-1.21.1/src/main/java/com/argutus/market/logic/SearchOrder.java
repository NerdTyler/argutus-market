package com.argutus.market.logic;

import java.util.List;
import java.util.Locale;

/**
 * The /search order vocabulary (§M20, 0.4.0 — GAP-8).
 *
 * Divinity's ItemList matches the order argument
 * case-insensitively against alias lists — alphabetical:
 * ALPHABETICAL / ALPHA / A; price: PRICE / P / VALUE / V;
 * stock: STOCK / S / AMOUNT — and a leading {@code +} or
 * {@code -} sets ascending / descending. An unrecognised
 * order is a usage ERROR there; Argutus 0.3.x silently fell
 * back to name order, returning a differently-sorted list
 * with no warning. Here an unknown word parses to null and
 * the caller errors, Divinity's way.
 *
 * Bare-word defaults keep the port's standing directions:
 * name ascending, price descending, stock descending. The
 * word {@code name} itself stays accepted (the port's own
 * superset — it was the only vocabulary 0.3.x had).
 */
public final class SearchOrder {
    private SearchOrder() {}

    public enum Field { NAME, PRICE, STOCK }

    public record Order(Field field, boolean ascending) {}

    /** Parse one order word; null when Divinity would call it a usage error. */
    public static Order parse(String word) {
        if (word == null) return null;
        String w = word.trim().toLowerCase(Locale.ROOT);
        if (w.isEmpty()) return null;
        Boolean ascending = null;
        if (w.startsWith("+")) { ascending = Boolean.TRUE; w = w.substring(1); }
        else if (w.startsWith("-")) { ascending = Boolean.FALSE; w = w.substring(1); }
        Field field = switch (w) {
            case "alphabetical", "alpha", "a", "name" -> Field.NAME;
            case "price", "p", "value", "v" -> Field.PRICE;
            case "stock", "s", "amount" -> Field.STOCK;
            default -> null;
        };
        if (field == null) return null;
        boolean asc = ascending != null ? ascending : field == Field.NAME;
        return new Order(field, asc);
    }

    /** The words tab completion offers at the order position. */
    public static List<String> vocabulary() {
        return List.of("alphabetical", "price", "stock", "+price", "-price", "+stock", "-stock", "name");
    }
}
