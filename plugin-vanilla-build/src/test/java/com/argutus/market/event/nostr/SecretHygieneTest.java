package com.argutus.market.event.nostr;

import com.argutus.market.event.CompositeEventLog;
import com.argutus.market.event.FileEventLog;
import com.argutus.market.event.MarketEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * THE SECRET-HYGIENE GUARANTEE (§M10), as a test: with a known
 * operator key in the signer, run the market's output paths —
 * receipt events to the file log and to a (fake) relay, the
 * price feed, the profile — and assert the secret appears in
 * NONE of them, in neither hex nor nsec form. The key is read
 * once into the signer; no output path carries it.
 */
class SecretHygieneTest {

    @TempDir File dir;

    private static final class CapturingTransport implements NostrTransport {
        final List<String> published = new ArrayList<>();
        @Override public boolean publish(String eventJson) { published.add(eventJson); return true; }
        @Override public List<String> fetch(int kind, List<String> authors, int limit) { return List.of(); }
    }

    @Test
    void theSecretAppearsInNoOutputPath() throws Exception {
        byte[] secret = new byte[32];
        secret[31] = 77;
        String secretHex = MarketEvent.hex(secret);
        String secretNsec = Bech32.encode("nsec", Bech32.convertBits(secret, 8, 5, true));
        LocalSigner signer = new LocalSigner(secret, NostrSigner.Mode.OWN_KEY);

        CapturingTransport relay = new CapturingTransport();
        File eventsDir = new File(dir, "events");
        var log = new CompositeEventLog(List.of(
                new FileEventLog(eventsDir, "hygiene", Logger.getLogger("test")),
                new NostrEventLog(signer, relay, "hygiene", java.util.Set.of(), Logger.getLogger("test"))));
        log.append(MarketEvent.TRADE_SELL, Map.of(
                "player", "11111111-1111-1111-1111-111111111111", "item", "OAK_LOG", "qty", "5",
                "unit", "1.0", "total", "5.0", "real", "0", "day", "1",
                "shadow-after", "995.0", "balance-after", "5.0"), 1_700_000_000_000L);

        PriceFeed feed = new PriceFeed(signer, relay, true, 0, 0, Logger.getLogger("test"));
        feed.publishProfile();
        assertTrue(feed.maybePublish(List.of(new PriceFeed.Quote("OAK_LOG", 1.0, 995, 1.0, 1.0, 0.5)), "OUTAGE", 1, 1_700_000_100_000L));

        StringBuilder everything = new StringBuilder();
        for (String json : relay.published) everything.append(json).append('\n');
        try (var walk = Files.walk(eventsDir.toPath())) {
            for (var p : walk.filter(Files::isRegularFile).toList()) everything.append(Files.readString(p)).append('\n');
        }
        assertFalse(everything.toString().contains(secretHex), "the secret hex leaked into an output");
        assertFalse(everything.toString().contains(secretNsec), "the secret nsec leaked into an output");
        // Sanity: the outputs really do carry the market's PUBLIC identity — the thing that is supposed to be public.
        assertTrue(everything.toString().contains(signer.pubkeyHex()));
    }
}
