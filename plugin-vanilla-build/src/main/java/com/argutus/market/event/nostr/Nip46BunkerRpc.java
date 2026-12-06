package com.argutus.market.event.nostr;

import com.argutus.market.event.Json;
import com.argutus.market.event.MarketEvent;

import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * NIP-46 remote-signer RPC over WebSocket (SPEC §M10): requests
 * are kind-24133 events whose content is the RPC envelope
 * NIP-44-encrypted to the bunker's key; responses come back the
 * same way. This client holds an EPHEMERAL keypair (the channel
 * key — it signs nothing public and is worth nothing); the
 * market's key never leaves the bunker.
 *
 * Connection strings: bunker://&lt;remote-pubkey&gt;?relay=&lt;wss://…&gt;&amp;secret=&lt;…&gt;
 * (host config/env only — never in the repo, never in defaults).
 * Calls are serialized; the market signs rarely.
 *
 * Interop note: implemented from NIP-46 + NIP-44 and verified
 * against an in-test fake bunker speaking the same protocol
 * (BunkerSignerTest); a live third-party bunker (Amber etc.)
 * has not been driven from this code — see BUILD-NOTES.
 */
public final class Nip46BunkerRpc implements BunkerSigner.BunkerRpc {

    public record Endpoint(String remotePubkey, List<String> relays, String secret) {}

    public static Endpoint parse(String connectionString) {
        String s = connectionString.trim();
        if (s.startsWith("env:")) {
            String v = System.getenv(s.substring(4).trim());
            if (v == null || v.isBlank()) throw new IllegalArgumentException("environment variable " + s.substring(4).trim() + " is not set");
            s = v.trim();
        }
        if (!s.startsWith("bunker://")) throw new IllegalArgumentException("not a bunker:// connection string");
        String rest = s.substring("bunker://".length());
        int q = rest.indexOf('?');
        String pubkey = (q < 0 ? rest : rest.substring(0, q)).trim().toLowerCase(java.util.Locale.ROOT);
        if (!pubkey.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("bunker:// must carry the remote signer's hex pubkey");
        List<String> relays = new ArrayList<>();
        String secret = null;
        if (q >= 0) {
            for (String pair : rest.substring(q + 1).split("&")) {
                int eq = pair.indexOf('=');
                if (eq < 0) continue;
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                if (k.equals("relay")) relays.add(v);
                else if (k.equals("secret")) secret = v;
            }
        }
        if (relays.isEmpty()) throw new IllegalArgumentException("bunker:// carries no relay");
        return new Endpoint(pubkey, List.copyOf(relays), secret);
    }

    private final Endpoint endpoint;
    private final byte[] clientKey;
    private final String clientPubkey;
    private final long timeoutMillis;
    private final Logger logger;
    private final HttpClient http = HttpClient.newHttpClient();
    private final Map<String, CompletableFuture<String>> pending = new ConcurrentHashMap<>();
    private WebSocket socket;
    private boolean connected;

    public Nip46BunkerRpc(Endpoint endpoint, long timeoutMillis, Logger logger) {
        this.endpoint = endpoint;
        this.timeoutMillis = timeoutMillis;
        this.logger = logger;
        SecureRandom random = new SecureRandom();
        byte[] key = new byte[32];
        while (true) {
            random.nextBytes(key);
            try { Schnorr.pubkey(key); break; } catch (IllegalArgumentException retry) { /* redraw */ }
        }
        this.clientKey = key;
        this.clientPubkey = MarketEvent.hex(Schnorr.pubkey(key));
    }

    @Override
    public synchronized String call(String method, List<String> params) {
        ensureConnected();
        String id = UUID.randomUUID().toString();
        StringBuilder payload = new StringBuilder("{\"id\":").append(Json.writeString(id))
                .append(",\"method\":").append(Json.writeString(method)).append(",\"params\":[");
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) payload.append(',');
            payload.append(Json.writeString(params.get(i)));
        }
        payload.append("]}");
        CompletableFuture<String> future = new CompletableFuture<>();
        pending.put(id, future);
        try {
            String encrypted = Nip44.encrypt(payload.toString(), clientKey, MarketEvent.unhex(endpoint.remotePubkey()));
            NostrEvents.SignedEvent request = NostrEvents.sign(clientKey, System.currentTimeMillis() / 1000,
                    24133, List.of(List.of("p", endpoint.remotePubkey())), encrypted);
            socket.sendText("[\"EVENT\"," + request.toJson() + "]", true).get(timeoutMillis, TimeUnit.MILLISECONDS);
            String responseJson = future.get(timeoutMillis, TimeUnit.MILLISECONDS);
            Map<String, String> response = Json.parseObject(responseJson);
            String error = response.get("error");
            if (error != null && !error.isBlank() && !"null".equals(error)) {
                throw new IllegalStateException("bunker refused " + method + ": " + error);
            }
            String result = response.get("result");
            if (result == null) throw new IllegalStateException("bunker response to " + method + " carried no result");
            return result;
        } catch (Exception ex) {
            throw new IllegalStateException("bunker call " + method + " failed: " + ex.getMessage(), ex);
        } finally {
            pending.remove(id);
        }
    }

    private void ensureConnected() {
        if (socket != null && connected) return;
        Exception last = null;
        for (String relay : endpoint.relays()) {
            try {
                openSocket(relay);
                String filter = "{\"kinds\":[24133],\"authors\":[\"" + endpoint.remotePubkey() + "\"],\"#p\":[\"" + clientPubkey + "\"]}";
                socket.sendText("[\"REQ\",\"argutus-bunker\"," + filter + "]", true).get(timeoutMillis, TimeUnit.MILLISECONDS);
                List<String> params = new ArrayList<>();
                params.add(endpoint.remotePubkey());
                if (endpoint.secret() != null && !endpoint.secret().isBlank()) params.add(endpoint.secret());
                String ack = callLocked("connect", params);
                if (!"ack".equals(ack)) throw new IllegalStateException("bunker connect answered '" + ack + "'");
                connected = true;
                return;
            } catch (Exception ex) {
                last = ex;
                closeSocket();
            }
        }
        throw new IllegalStateException("could not reach the bunker on any configured relay: " + (last == null ? "?" : last.getMessage()));
    }

    /** The connect handshake runs inside ensureConnected, before the connected flag — same machinery, no recursion into ensure. */
    private String callLocked(String method, List<String> params) {
        String id = UUID.randomUUID().toString();
        StringBuilder payload = new StringBuilder("{\"id\":").append(Json.writeString(id))
                .append(",\"method\":").append(Json.writeString(method)).append(",\"params\":[");
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) payload.append(',');
            payload.append(Json.writeString(params.get(i)));
        }
        payload.append("]}");
        CompletableFuture<String> future = new CompletableFuture<>();
        pending.put(id, future);
        try {
            String encrypted = Nip44.encrypt(payload.toString(), clientKey, MarketEvent.unhex(endpoint.remotePubkey()));
            NostrEvents.SignedEvent request = NostrEvents.sign(clientKey, System.currentTimeMillis() / 1000,
                    24133, List.of(List.of("p", endpoint.remotePubkey())), encrypted);
            socket.sendText("[\"EVENT\"," + request.toJson() + "]", true).get(timeoutMillis, TimeUnit.MILLISECONDS);
            Map<String, String> response = Json.parseObject(future.get(timeoutMillis, TimeUnit.MILLISECONDS));
            String result = response.get("result");
            if (result == null) throw new IllegalStateException("bunker connect carried no result");
            return result;
        } catch (Exception ex) {
            throw new IllegalStateException("bunker connect failed: " + ex.getMessage(), ex);
        } finally {
            pending.remove(id);
        }
    }

    private void openSocket(String relay) throws Exception {
        StringBuilder buffer = new StringBuilder();
        socket = http.newWebSocketBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMillis))
                .buildAsync(URI.create(relay), new WebSocket.Listener() {
                    @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                        buffer.append(data);
                        if (last) {
                            handleMessage(buffer.toString());
                            buffer.setLength(0);
                        }
                        ws.request(1);
                        return null;
                    }
                    @Override public void onError(WebSocket ws, Throwable error) {
                        pending.values().forEach(f -> f.completeExceptionally(error));
                    }
                }).get(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    private void handleMessage(String msg) {
        if (!msg.startsWith("[\"EVENT\"")) return;
        int start = msg.indexOf('{');
        int end = msg.lastIndexOf('}');
        if (start < 0 || end <= start) return;
        try {
            NostrEvents.SignedEvent e = NostrEvents.parse(msg.substring(start, end + 1));
            if (e == null || e.kind() != 24133 || !e.pubkey().equals(endpoint.remotePubkey())) return;
            if (!NostrEvents.verify(e)) return;
            String plain = Nip44.decrypt(e.content(), clientKey, MarketEvent.unhex(endpoint.remotePubkey()));
            Map<String, String> response = Json.parseObject(plain);
            String id = response.get("id");
            CompletableFuture<String> f = id == null ? null : pending.get(id);
            if (f != null) f.complete(plain);
        } catch (RuntimeException ex) {
            logger.fine("ArgutusMarket bunker: undecodable response ignored (" + ex.getMessage() + ")");
        }
    }

    private void closeSocket() {
        if (socket != null) try { socket.sendClose(WebSocket.NORMAL_CLOSURE, "bye"); } catch (Exception ignored) {}
        socket = null;
        connected = false;
    }
}
