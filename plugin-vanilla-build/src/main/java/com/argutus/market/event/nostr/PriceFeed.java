package com.argutus.market.event.nostr;

import com.argutus.market.event.Json;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * The public price feed (SPEC §M10) — ON BY DEFAULT, one config
 * switch turns it off.
 *
 * The market publishes its price book as signed public events
 * from its own identity (§M10) to a short list of well-known
 * public relays (config-overridable): a fresh install is
 * broadcasting its prices on Nostr out of the box, and anyone
 * can follow the market like a person.
 *
 * CONTENT FENCE, absolute: prices and book state ONLY — item
 * quotes, book stock, the market day, the lifecycle state.
 * Never balances, never per-player trades, never ledger data:
 * those are receipts (§M9) and they travel a different stream
 * to the owner's relays only.
 *
 * The book rides kind 30078 with d="price-book": a parameterized
 * replaceable document, so relays keep the CURRENT book, not a
 * history. Updates publish when any quote moves beyond the
 * configured threshold, or on the configured interval.
 */
public final class PriceFeed {

    /** One item's public quote line. */
    public record Quote(String key, double price, double stock, double buy, double sell, double elasticity) {}

    private final NostrSigner signer;
    private final NostrTransport transport;
    private final boolean enabled;
    private final long intervalMillis;
    private final double moveThresholdFraction;
    private final Logger logger;
    private Map<String, Double> lastPrices = Map.of();
    private long lastPublishMillis = 0;

    public PriceFeed(NostrSigner signer, NostrTransport transport, boolean enabled,
                     long intervalMillis, double moveThresholdPercent, Logger logger) {
        this.signer = signer;
        this.transport = transport;
        this.enabled = enabled;
        this.intervalMillis = intervalMillis;
        this.moveThresholdFraction = Math.max(0, moveThresholdPercent) / 100.0;
        this.logger = logger;
    }

    public boolean enabled() { return enabled; }

    /** The kind-0 profile: the market presenting itself. Published on enable; replaceable, so re-publishing is harmless. */
    public void publishProfile() {
        if (!enabled) return;
        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put("name", "Argutus Market");
        profile.put("about", "A Minecraft market's price book, posted live. Prices and book state only — follow for quotes.");
        NostrEvents.SignedEvent e = signer.signEvent(System.currentTimeMillis() / 1000,
                0, List.of(), Json.writeObject(profile));
        if (transport.publish(e.toJson())) {
            logger.info("ArgutusMarket: published the market's Nostr profile (npub " + signer.npub() + ").");
        }
    }

    /**
     * Publish the current book when it is due: the interval has
     * elapsed, or any quote moved at least the threshold since
     * the last publication (or the quoted set changed). Returns
     * true when a publication happened.
     */
    public boolean maybePublish(List<Quote> quotes, String state, long day, long nowMillis) {
        if (!enabled) return false;
        Map<String, Double> prices = new LinkedHashMap<>();
        for (Quote q : quotes) prices.put(q.key(), q.price());
        boolean due = nowMillis - lastPublishMillis >= intervalMillis;
        boolean moved = !prices.keySet().equals(lastPrices.keySet());
        if (!moved) {
            for (Map.Entry<String, Double> e : prices.entrySet()) {
                double before = lastPrices.getOrDefault(e.getKey(), 0.0);
                double after = e.getValue();
                if (before <= 0 || Math.abs(after - before) / before >= moveThresholdFraction) { moved = true; break; }
            }
        }
        if (!due && !moved) return false;
        StringBuilder items = new StringBuilder("{");
        boolean first = true;
        for (Quote q : quotes) {
            if (!first) items.append(',');
            first = false;
            items.append(Json.writeString(q.key())).append(":{")
                    .append("\"price\":").append(num(q.price()))
                    .append(",\"stock\":").append(num(q.stock()))
                    .append(",\"buy\":").append(num(q.buy()))
                    .append(",\"sell\":").append(num(q.sell()))
                    .append(",\"elasticity\":").append(num(q.elasticity()))
                    .append('}');
        }
        items.append('}');
        String content = "{\"app\":\"argutus-market\",\"kind\":\"price-book\",\"day\":" + day
                + ",\"state\":" + Json.writeString(state) + ",\"items\":" + items + "}";
        NostrEvents.SignedEvent e = signer.signEvent(nowMillis / 1000,
                NostrEvents.KIND_APP_DATA,
                List.of(List.of("d", "price-book"), List.of("t", "argutus-market")),
                content);
        boolean accepted = transport.publish(e.toJson());
        if (accepted) {
            lastPrices = prices;
            lastPublishMillis = nowMillis;
            logger.fine("ArgutusMarket price feed: published the book (" + quotes.size() + " items, day " + day + ").");
        }
        return accepted;
    }

    private static String num(double v) {
        return String.valueOf(Math.round(v * 10_000.0) / 10_000.0);
    }
}
