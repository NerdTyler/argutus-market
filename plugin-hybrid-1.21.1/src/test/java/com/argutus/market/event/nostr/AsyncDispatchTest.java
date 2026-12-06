package com.argutus.market.event.nostr;

import com.argutus.market.event.MarketEvent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * THE 0.1.2 THREADING FIX, pinned: the Nostr transports BLOCK
 * (WebSocket round trips with timeouts), so no caller of the
 * receipt log or the price feed may ever touch one directly.
 * Both classes reach their transport ONLY through the dispatch
 * executor seam — proven here with an executor that captures
 * work instead of running it: until the queue drains, the
 * transport has seen NOTHING (not even the receipt log's
 * chain-resume fetch). Draining runs the work, in order, and
 * the receipt chain still links.
 */
class AsyncDispatchTest {

    /** An executor that queues and runs only when told — the seam made visible. */
    private static final class CapturingExecutor implements Executor {
        final List<Runnable> queue = new ArrayList<>();
        @Override public void execute(Runnable r) { queue.add(r); }
        void drain() {
            List<Runnable> work = new ArrayList<>(queue);
            queue.clear();
            work.forEach(Runnable::run);
        }
    }

    private static final class RecordingTransport implements NostrTransport {
        final List<String> published = new ArrayList<>();
        int fetches;
        @Override public boolean publish(String eventJson) { published.add(eventJson); return true; }
        @Override public List<String> fetch(int kind, List<String> authors, int limit) { fetches++; return List.of(); }
        @Override public List<String> fetchGiftWraps(String recipientPubkeyHex, int limit) { fetches++; return List.of(); }
    }

    private static LocalSigner signer() {
        byte[] secret = new byte[32];
        secret[31] = 77;
        return new LocalSigner(secret, NostrSigner.Mode.AUTO);
    }

    @Test
    void receiptsNeverTouchTheTransportOnTheCallerThread() {
        RecordingTransport relay = new RecordingTransport();
        CapturingExecutor exec = new CapturingExecutor();
        NostrEventLog log = new NostrEventLog(signer(), relay, "async", Set.of(), Logger.getLogger("test"), exec);

        MarketEvent returned = log.append(MarketEvent.TRADE_SELL, Map.of("item", "OAK_LOG"), 1_700_000_000_000L);
        assertNull(returned, "an async dispatch cannot hand the event back — the caller must not wait for it");
        assertTrue(relay.published.isEmpty(), "publish must not happen on the caller thread");
        assertEquals(0, relay.fetches, "even the chain-resume fetch must not happen on the caller thread");
        assertEquals(1, exec.queue.size());

        exec.drain();
        assertEquals(1, relay.published.size());
        MarketEvent first = MarketEvent.fromJson(NostrEvents.parse(relay.published.get(0)).content());
        assertEquals(1, first.seq());
        assertEquals(MarketEvent.GENESIS, first.prevId());

        // The chain still links across dispatched appends, in submission order.
        log.append(MarketEvent.TRADE_BUY, Map.of("item", "COBBLESTONE"), 1_700_000_060_000L);
        assertEquals(1, relay.published.size(), "the second append is queued, not published");
        exec.drain();
        assertEquals(2, relay.published.size());
        MarketEvent second = MarketEvent.fromJson(NostrEvents.parse(relay.published.get(1)).content());
        assertEquals(2, second.seq());
        assertEquals(first.id(), second.prevId());
    }

    @Test
    void receiptsWithASameThreadExecutorStaySynchronous() {
        RecordingTransport relay = new RecordingTransport();
        NostrEventLog log = new NostrEventLog(signer(), relay, "sync", Set.of(), Logger.getLogger("test"), Runnable::run);
        MarketEvent e = log.append(MarketEvent.TRADE_SELL, Map.of("item", "OAK_LOG"), 1_700_000_000_000L);
        assertNotNull(e, "the test/embedding wiring still returns the stored event");
        assertEquals(1, relay.published.size());
    }

    @Test
    void feedPublishesOnlyThroughTheExecutor() {
        RecordingTransport relay = new RecordingTransport();
        CapturingExecutor exec = new CapturingExecutor();
        PriceFeed feed = new PriceFeed(signer(), relay, true, 0, 0, Logger.getLogger("test"), exec);

        feed.publishProfile();
        assertTrue(relay.published.isEmpty(), "the profile publish must be dispatched, not inline");
        exec.drain();
        assertEquals(1, relay.published.size());
        assertEquals(0, NostrEvents.parse(relay.published.get(0)).kind());

        boolean dispatched = feed.maybePublish(
                List.of(new PriceFeed.Quote("OAK_LOG", 1.0, 100, 1.0, 1.0, 0.5)),
                "MIRRORING", 100, 1_700_000_000_000L);
        assertTrue(dispatched);
        assertEquals(1, relay.published.size(), "the book publish waits for the executor too");
        exec.drain();
        assertEquals(2, relay.published.size());
        assertTrue(NostrEvents.parse(relay.published.get(1)).content().contains("\"price-book\""));
    }

    @Test
    void feedWithASameThreadExecutorPublishesInline() {
        RecordingTransport relay = new RecordingTransport();
        PriceFeed feed = new PriceFeed(signer(), relay, true, 0, 0, Logger.getLogger("test"), Runnable::run);
        assertTrue(feed.maybePublish(
                List.of(new PriceFeed.Quote("OAK_LOG", 1.0, 100, 1.0, 1.0, 0.5)),
                "MIRRORING", 100, 1_700_000_000_000L));
        assertEquals(1, relay.published.size());
    }
}
