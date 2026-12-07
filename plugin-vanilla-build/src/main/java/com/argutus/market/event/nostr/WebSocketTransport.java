package com.argutus.market.event.nostr;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * WebSocket relay transport on the JDK's built-in client — no
 * dependency. Best-effort by design: relays time out, refuse, or
 * vanish, and none of that may touch the market (the log
 * authorizes nothing; the feed is a broadcast, not a ledger).
 */
public final class WebSocketTransport implements NostrTransport {

    private final List<String> relays;
    private final long timeoutMillis;
    private final Logger logger;
    private final HttpClient client = HttpClient.newHttpClient();

    public WebSocketTransport(List<String> relays, long timeoutMillis, Logger logger) {
        this.relays = List.copyOf(relays);
        this.timeoutMillis = timeoutMillis;
        this.logger = logger;
    }

    @Override
    public boolean publish(String eventJson) {
        String id = extractEventId(eventJson);
        boolean accepted = false;
        for (String relay : relays) {
            if (publishTo(relay, eventJson, id)) accepted = true;
        }
        return accepted;
    }

    private boolean publishTo(String relay, String eventJson, String eventId) {
        CompletableFuture<Boolean> done = new CompletableFuture<>();
        WebSocket ws = null;
        try {
            ws = client.newWebSocketBuilder()
                    .connectTimeout(Duration.ofMillis(timeoutMillis))
                    .buildAsync(URI.create(relay), new WebSocket.Listener() {
                        @Override public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                            String msg = data.toString();
                            if (msg.contains("\"OK\"") && (eventId == null || msg.contains(eventId))) {
                                done.complete(msg.contains(",true") || msg.contains(", true"));
                            }
                            webSocket.request(1);
                            return null;
                        }
                        @Override public void onError(WebSocket webSocket, Throwable error) { done.complete(false); }
                    }).get(timeoutMillis, TimeUnit.MILLISECONDS);
            ws.sendText("[\"EVENT\"," + eventJson + "]", true).get(timeoutMillis, TimeUnit.MILLISECONDS);
            return done.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            logger.fine("ArgutusMarket nostr: publish to " + relay + " failed: " + ex.getMessage());
            return false;
        } finally {
            if (ws != null) try { ws.sendClose(WebSocket.NORMAL_CLOSURE, "done"); } catch (Exception ignored) {}
        }
    }

    @Override
    public List<String> fetch(int kind, List<String> authors, int limit) {
        List<String> out = new CopyOnWriteArrayList<>();
        for (String relay : relays) fetchFrom(relay, kind, authors, limit, out);
        return new ArrayList<>(out);
    }

    @Override
    public List<String> fetchSince(int kind, List<String> authors, long sinceSeconds, int limit) {
        List<String> out = new CopyOnWriteArrayList<>();
        for (String relay : relays) {
            StringBuilder filter = new StringBuilder("{\"kinds\":[").append(kind)
                    .append("],\"since\":").append(sinceSeconds).append(",\"limit\":").append(limit);
            if (authors != null && !authors.isEmpty()) {
                filter.append(",\"authors\":[");
                for (int i = 0; i < authors.size(); i++) {
                    if (i > 0) filter.append(',');
                    filter.append('"').append(authors.get(i)).append('"');
                }
                filter.append(']');
            }
            filter.append('}');
            fetchWithFilter(relay, filter.toString(), out);
        }
        return new ArrayList<>(out);
    }

    @Override
    public List<String> fetchGiftWraps(String recipientPubkeyHex, int limit) {
        List<String> out = new CopyOnWriteArrayList<>();
        String filter = "{\"kinds\":[1059],\"#p\":[\"" + recipientPubkeyHex + "\"],\"limit\":" + limit + "}";
        for (String relay : relays) fetchWithFilter(relay, filter, out);
        return new ArrayList<>(out);
    }

    private void fetchFrom(String relay, int kind, List<String> authors, int limit, List<String> out) {
        CompletableFuture<Void> eose = new CompletableFuture<>();
        WebSocket ws = null;
        try {
            StringBuilder filter = new StringBuilder("{\"kinds\":[").append(kind).append("],\"limit\":").append(limit);
            if (authors != null && !authors.isEmpty()) {
                filter.append(",\"authors\":[");
                for (int i = 0; i < authors.size(); i++) {
                    if (i > 0) filter.append(',');
                    filter.append('"').append(authors.get(i)).append('"');
                }
                filter.append(']');
            }
            filter.append('}');
            String subId = "argutus-market-fetch";
            fetchWithFilter(relay, filter.toString(), out);
        } catch (Exception ex) {
            logger.fine("ArgutusMarket nostr: fetch from " + relay + " failed: " + ex.getMessage());
        }
    }

    private void fetchWithFilter(String relay, String filter, List<String> out) {
        CompletableFuture<Void> eose = new CompletableFuture<>();
        WebSocket ws = null;
        try {
            String subId = "argutus-market-fetch";
            ws = client.newWebSocketBuilder()
                    .connectTimeout(Duration.ofMillis(timeoutMillis))
                    .buildAsync(URI.create(relay), new WebSocket.Listener() {
                        @Override public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                            String msg = data.toString();
                            if (msg.startsWith("[\"EVENT\"")) {
                                int start = msg.indexOf('{');
                                int end = msg.lastIndexOf('}');
                                if (start >= 0 && end > start) out.add(msg.substring(start, end + 1));
                            } else if (msg.startsWith("[\"EOSE\"")) {
                                eose.complete(null);
                            }
                            webSocket.request(1);
                            return null;
                        }
                        @Override public void onError(WebSocket webSocket, Throwable error) { eose.complete(null); }
                    }).get(timeoutMillis, TimeUnit.MILLISECONDS);
            ws.sendText("[\"REQ\",\"" + subId + "\"," + filter + "]", true).get(timeoutMillis, TimeUnit.MILLISECONDS);
            eose.get(timeoutMillis, TimeUnit.MILLISECONDS);
            ws.sendText("[\"CLOSE\",\"" + subId + "\"]", true);
        } catch (Exception ex) {
            logger.fine("ArgutusMarket nostr: fetch from " + relay + " failed: " + ex.getMessage());
        } finally {
            if (ws != null) try { ws.sendClose(WebSocket.NORMAL_CLOSURE, "done"); } catch (Exception ignored) {}
        }
    }

    private static String extractEventId(String eventJson) {
        String needle = "\"id\":\"";
        int at = eventJson.indexOf(needle);
        if (at < 0) return null;
        int start = at + needle.length();
        int end = eventJson.indexOf('"', start);
        return end < 0 ? null : eventJson.substring(start, end);
    }
}
