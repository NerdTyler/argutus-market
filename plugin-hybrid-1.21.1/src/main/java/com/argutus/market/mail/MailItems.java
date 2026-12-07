package com.argutus.market.mail;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The try-and-warn item logic (§M17, Tyler's ruling
 * 2026-12-06): cross-version delivery is BEST-EFFORT from the
 * portable form, and every loss is ANNOUNCED, never silent.
 * Bukkit-free: the command layer supplies what this platform
 * can do (which item keys exist, which enchant keys exist,
 * which generic component keys it can reapply) and this class
 * decides the plan and writes the warnings.
 *
 * The three outcomes for one attachment on one platform:
 *   EXACT — the escrowed original can be delivered here (its
 *     platform tag matches this server).
 *   COPY  — the original cannot, but the base key exists here:
 *     a crossed copy is rebuilt from the portable form; what
 *     carried and what did not is listed BY NAME.
 *   HELD  — the base key does not exist here at all: no copy is
 *     offered; the item stays in escrow with a warning naming
 *     it and where it can be claimed exactly.
 */
public final class MailItems {
    private MailItems() {}

    public enum Form { EXACT, COPY, HELD }

    /**
     * @param carried human-readable features that cross (or are delivered exactly)
     * @param lost    human-readable features that cannot cross, BY NAME — the warning's payload
     */
    public record Plan(Form form, List<String> carried, List<String> lost) {}

    /** The send-time warning trigger: a component-bearing attachment (it carries an exact form) crosses best-effort. */
    public static boolean needsSendWarning(MailPiece.Attachment a) {
        return a != null && a.componentBearing();
    }

    // ------------------------------------------------------------ loss valuation (the compensation fund's price list)

    /**
     * One compensable part of an attachment: what it is (by
     * name), the book key it prices from (null when the part
     * has no book existence — an unmappable component), and
     * its value from the market's own books.
     */
    public record PartValue(String label, String bookKey, double value) {}

    /**
     * The price of one book key for compensation: the live
     * book quote when the book prices it, else its
     * reference/scrap basis — an unpriced item or enchant
     * still values at its basis, never at zero-by-accident
     * and never at an invented number. Pure: the caller
     * supplies the quote/basis lookups.
     */
    public static double priceOf(String bookKey, java.util.function.Function<String, Double> quote,
                                 java.util.function.Function<String, Double> basis) {
        if (bookKey == null) return 0;
        Double q = quote == null ? null : quote.apply(bookKey);
        if (q != null && q > 0) return q;
        Double b = basis == null ? null : basis.apply(bookKey);
        return b != null && b > 0 ? b : 0;
    }

    /** A lost enchantment's worth: its enchant-book value × levels lost. */
    public static double enchantValue(String enchantKey, int level, java.util.function.Function<String, Double> quote,
                                      java.util.function.Function<String, Double> basis) {
        return priceOf(enchantKey, quote, basis) * Math.max(0, level);
    }

    /** A whole item's worth (the base-key-missing case): its item-book value × count. */
    public static double itemValue(MailPiece.Attachment a, java.util.function.Function<String, Double> quote,
                                   java.util.function.Function<String, Double> basis) {
        return priceOf(a.key(), quote, basis) * Math.max(0, a.count());
    }

    /** Everything about one attachment that could fail to cross, valued: the item itself plus every enchant on it. The send-time estimate's unit. */
    public static double valueAtRisk(MailPiece.Attachment a, java.util.function.Function<String, Double> quote,
                                     java.util.function.Function<String, Double> basis) {
        double total = itemValue(a, quote, basis);
        for (var e : a.enchants().entrySet()) total += enchantValue(e.getKey(), e.getValue(), quote, basis);
        return total;
    }

    /** The estimated total loss if a mail's attachments crossed to a platform that honoured none of it — the suggested compensation fund. */
    public static double estimatedLoss(List<MailPiece.Attachment> attachments, java.util.function.Function<String, Double> quote,
                                       java.util.function.Function<String, Double> basis) {
        double total = 0;
        if (attachments != null) for (MailPiece.Attachment a : attachments) total += valueAtRisk(a, quote, basis);
        return total;
    }

    /**
     * The parts of one attachment that did NOT cross on this
     * platform, each valued from the books — the settlement
     * screen's content and the fund's payout list. HELD (base
     * key missing): the whole item is the single part. COPY:
     * each lost enchant (book value × level) and each lost
     * component (no book existence → value 0, named but not
     * compensable). EXACT: nothing was lost.
     */
    public static List<PartValue> lostParts(MailPiece.Attachment a, Plan plan, Set<String> localEnchantKeys,
                                            Set<String> localComponentKeys, java.util.function.Function<String, Double> quote,
                                            java.util.function.Function<String, Double> basis) {
        List<PartValue> out = new ArrayList<>();
        if (plan.form() == Form.HELD) {
            out.add(new PartValue(a.display() + " (the whole item — no " + a.key() + " on this server)",
                    a.key(), itemValue(a, quote, basis)));
            return out;
        }
        if (plan.form() != Form.COPY) return out;
        a.enchants().forEach((k, lvl) -> {
            if (!localEnchantKeys.contains(k)) {
                out.add(new PartValue(enchantLabel(k, lvl), k, enchantValue(k, lvl, quote, basis)));
            }
        });
        a.components().forEach((k, v) -> {
            if (!localComponentKeys.contains(k)) {
                out.add(new PartValue("component " + k + " (no book value — not compensable)", null, 0));
            }
        });
        return out;
    }

    public static Plan plan(MailPiece.Attachment a, String localPlatform,
                            Predicate<String> keyExists, Set<String> localEnchantKeys,
                            Set<String> localComponentKeys) {
        List<String> carried = new ArrayList<>();
        List<String> lost = new ArrayList<>();
        if (a.exactData() != null && a.exactPlatform() != null && a.exactPlatform().equals(localPlatform)) {
            carried.add(a.display());
            a.enchants().forEach((k, lvl) -> carried.add(enchantLabel(k, lvl)));
            if (a.displayName() != null) carried.add("custom name");
            if (!a.lore().isEmpty()) carried.add("lore");
            if (a.damageFraction() > 0) carried.add("wear");
            a.components().keySet().forEach(k -> carried.add("component " + k));
            return new Plan(Form.EXACT, carried, lost);
        }
        if (a.exactData() == null) {
            // A plain attachment: key + count IS its exact form — it delivers exactly anywhere the key exists, and is held where it does not.
            if (!keyExists.test(a.key())) return new Plan(Form.HELD, carried, lost);
            carried.add(a.display());
            return new Plan(Form.EXACT, carried, lost);
        }
        if (!keyExists.test(a.key())) {
            return new Plan(Form.HELD, carried, lost);
        }
        carried.add(a.display());
        a.enchants().forEach((k, lvl) -> {
            if (localEnchantKeys.contains(k)) carried.add(enchantLabel(k, lvl));
            else lost.add("enchant " + k);
        });
        if (a.displayName() != null) carried.add("custom name «" + a.displayName() + "»");
        if (!a.lore().isEmpty()) carried.add("lore (" + a.lore().size() + " line" + (a.lore().size() == 1 ? "" : "s") + ")");
        if (a.damageFraction() > 0) carried.add("wear (" + Math.round(a.damageFraction() * 100) + "% worn)");
        if (a.unbreakable()) carried.add("unbreakable");
        a.components().forEach((k, v) -> {
            if (localComponentKeys.contains(k)) carried.add("component " + k);
            else lost.add("component " + k);
        });
        return new Plan(Form.COPY, carried, lost);
    }

    /**
     * The claim-time crossing report — the ruling's core text.
     * One line names what carried; every loss gets its own
     * line, by name. (The caller adds the "original is spent"
     * line once the copy is actually taken.)
     */
    public static List<String> crossingReport(MailPiece.Attachment a, Plan plan, String originPlatform) {
        List<String> lines = new ArrayList<>();
        if (plan.form() == Form.COPY) {
            lines.add("Crossed from " + originPlatform + ": " + String.join(", ", plan.carried()) + " carried.");
            for (String loss : plan.lost()) lines.add(loss + " could not cross.");
        }
        return lines;
    }

    /** The escrow warning for a HELD attachment: names the item and where the exact original can be claimed. */
    public static String heldWarning(MailPiece.Attachment a) {
        return a.display() + " is held in escrow — this server has no " + a.key()
                + ". Claim the exact original on " + (a.exactPlatform() == null ? "its origin server" : a.exactPlatform()) + ".";
    }

    /** "enchant:sharpness" + 5 → "Sharpness V". Modded keys keep their namespace in the label (they are named, not hidden). */
    public static String enchantLabel(String enchantKey, int level) {
        String path = enchantKey != null && enchantKey.startsWith("enchant:")
                ? enchantKey.substring("enchant:".length()) : String.valueOf(enchantKey);
        String pretty;
        int colon = path.lastIndexOf(':');
        if (colon >= 0) {
            pretty = path.substring(0, colon) + ":" + prettify(path.substring(colon + 1));
        } else {
            pretty = prettify(path);
        }
        return pretty + " " + roman(level);
    }

    private static String prettify(String path) {
        StringBuilder sb = new StringBuilder();
        for (String word : path.split("_")) {
            if (word.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(word.charAt(0)));
            if (word.length() > 1) sb.append(word.substring(1));
        }
        return sb.toString();
    }

    public static String roman(int n) {
        if (n <= 0) return String.valueOf(n);
        int[] values = {10, 9, 5, 4, 1};
        String[] glyphs = {"X", "IX", "V", "IV", "I"};
        StringBuilder sb = new StringBuilder();
        int rest = n;
        for (int i = 0; i < values.length; i++) {
            while (rest >= values[i]) { sb.append(glyphs[i]); rest -= values[i]; }
        }
        return sb.toString();
    }
}
