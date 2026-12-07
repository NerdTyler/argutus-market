package com.argutus.market.mail;

import com.argutus.market.store.AtomicFiles;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The mail store (§M17): host-LOCAL persistence for everything
 * mail-shaped — open pieces per mailbox, the seen-id set (a
 * re-delivered wrap never re-files), pending claims that
 * arrived before their piece did, the identity directory
 * (UUID ↔ username ↔ linked npub), link challenges, the
 * sender outbox, and the expiry-processed set (the refund
 * fence). Replication between instances is the sync layer's
 * job (wraps for content, receipt events for claims); this
 * file is one instance's desk, in the plugin data folder —
 * deliberately NOT the shared market store.
 */
public final class MailStore {

    public record DirEntry(String name, String npubHex, long stamp) {}

    /** A claim that synced in before its piece arrived: applied to the piece at filing time, never paid twice. fundPaid/fundReturned carry the compensation fund's state the same way. */
    public record PendingClaim(boolean money, Map<Integer, String> forms, boolean expired,
                               double fundPaid, boolean fundReturned) {
        public PendingClaim(boolean money, Map<Integer, String> forms, boolean expired) {
            this(money, forms, expired, 0, false);
        }
    }

    public record Challenge(String npubHex, String code, long expiresAtMillis) {}

    private final File file;
    private final Map<UUID, MailPiece> pieces = new LinkedHashMap<>();
    private final Set<String> seen = new LinkedHashSet<>();
    private final Map<String, PendingClaim> pendingClaims = new LinkedHashMap<>();
    private final Map<UUID, DirEntry> directory = new LinkedHashMap<>();
    private final Map<UUID, Challenge> challenges = new LinkedHashMap<>();
    private final Set<String> outbox = new LinkedHashSet<>();
    private final Set<String> expiryProcessed = new LinkedHashSet<>();

    public MailStore(File mailDir) {
        this.file = new File(mailDir, "mail.yml");
    }

    // ------------------------------------------------------------ pieces

    /** File a piece. False when its id was already seen (a retry, a second instance's echo) — filing is idempotent. */
    public synchronized boolean file(MailPiece piece) {
        if (piece == null || seen.contains(piece.id().toString())) return false;
        seen.add(piece.id().toString());
        pieces.put(piece.id(), piece);
        return true;
    }

    public synchronized MailPiece piece(UUID id) { return pieces.get(id); }

    public synchronized void removePiece(UUID id) { pieces.remove(id); }

    public synchronized boolean seen(UUID id) { return seen.contains(id.toString()); }

    /** One mailbox: the player's open pieces, oldest first (stable inbox numbering). */
    public synchronized List<MailPiece> piecesFor(UUID player) {
        List<MailPiece> out = new ArrayList<>();
        for (MailPiece p : pieces.values()) if (p.to().equals(player)) out.add(p);
        out.sort(Comparator.comparingLong(MailPiece::createdAtMillis).thenComparing(p -> p.id().toString()));
        return out;
    }

    public synchronized List<MailPiece> allPieces() { return new ArrayList<>(pieces.values()); }

    // ------------------------------------------------------------ pending claims (claim events that outran their wrap)

    public synchronized void recordPendingClaim(String mailId, PendingClaim claim) {
        PendingClaim prev = pendingClaims.get(mailId);
        if (prev == null) { pendingClaims.put(mailId, claim); return; }
        Map<Integer, String> forms = new LinkedHashMap<>(prev.forms());
        forms.putAll(claim.forms());
        pendingClaims.put(mailId, new PendingClaim(
                prev.money() || claim.money(), forms, prev.expired() || claim.expired(),
                prev.fundPaid() + claim.fundPaid(), prev.fundReturned() || claim.fundReturned()));
    }

    public synchronized PendingClaim takePendingClaim(String mailId) {
        return pendingClaims.remove(mailId);
    }

    // ------------------------------------------------------------ the identity directory

    /** Observe/refresh a directory entry; latest stamp wins (a rename on one server reaches the others through the DIRECTORY_UPDATE stream). */
    public synchronized void directoryPut(UUID player, String name, String npubHex, long stamp) {
        DirEntry prev = directory.get(player);
        if (prev != null && prev.stamp() > stamp) return;
        directory.put(player, new DirEntry(
                name != null ? name : (prev == null ? "" : prev.name()),
                npubHex != null ? npubHex : (prev == null ? null : prev.npubHex()),
                stamp));
    }

    public synchronized DirEntry directoryEntry(UUID player) { return directory.get(player); }

    public synchronized UUID byName(String name) {
        if (name == null) return null;
        UUID best = null;
        long bestStamp = -1;
        for (Map.Entry<UUID, DirEntry> e : directory.entrySet()) {
            if (e.getValue().name().equalsIgnoreCase(name) && e.getValue().stamp() > bestStamp) {
                best = e.getKey();
                bestStamp = e.getValue().stamp();
            }
        }
        return best;
    }

    public synchronized UUID byNpub(String npubHex) {
        if (npubHex == null) return null;
        for (Map.Entry<UUID, DirEntry> e : directory.entrySet()) {
            if (npubHex.equals(e.getValue().npubHex())) return e.getKey();
        }
        return null;
    }

    // ------------------------------------------------------------ link challenges

    public synchronized void putChallenge(UUID player, Challenge challenge) { challenges.put(player, challenge); }

    public synchronized Challenge challenge(UUID player) { return challenges.get(player); }

    public synchronized void clearChallenge(UUID player) { challenges.remove(player); }

    /** The player whose live challenge matches this npub + code, or null. Expired challenges never match. */
    public synchronized UUID matchChallenge(String npubHex, String code, long nowMillis) {
        for (Map.Entry<UUID, Challenge> e : challenges.entrySet()) {
            Challenge c = e.getValue();
            if (c.npubHex().equals(npubHex) && c.code().equals(code) && nowMillis < c.expiresAtMillis()) {
                return e.getKey();
            }
        }
        return null;
    }

    // ------------------------------------------------------------ outbox + expiry fences

    public synchronized void outboxAdd(UUID mailId) { outbox.add(mailId.toString()); }

    public synchronized void outboxRemove(String mailId) { outbox.remove(mailId); }

    public synchronized List<String> outboxIds() { return List.copyOf(outbox); }

    public synchronized boolean expiryProcessed(String mailId) { return expiryProcessed.contains(mailId); }

    public synchronized void markExpiryProcessed(String mailId) { expiryProcessed.add(mailId); }

    // ------------------------------------------------------------ persistence

    public synchronized void save() {
        try {
            YamlConfiguration y = new YamlConfiguration();
            Map<String, Object> root = toMap();
            root.forEach(y::set);
            AtomicFiles.saveYaml(y, file);
        } catch (Exception ignored) {}
    }

    public synchronized void load() {
        if (!file.isFile()) return;
        try {
            YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
            fromMap(com.argutus.market.store.SharedMarketStore.toPlainMap(y));
        } catch (RuntimeException ignored) {
            // A torn mail file loads as an empty desk; wraps on the relays re-file what matters.
        }
    }

    synchronized Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Object> ps = new ArrayList<>();
        for (MailPiece p : pieces.values()) ps.add(p.toMap());
        m.put("pieces", ps);
        m.put("seen", new ArrayList<>(seen));
        Map<String, Object> pc = new LinkedHashMap<>();
        pendingClaims.forEach((id, c) -> {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("money", c.money());
            cm.put("expired", c.expired());
            cm.put("fund-paid", c.fundPaid());
            cm.put("fund-returned", c.fundReturned());
            Map<String, Object> forms = new LinkedHashMap<>();
            c.forms().forEach((i, f) -> forms.put(String.valueOf(i), f));
            cm.put("forms", forms);
            pc.put(id, cm);
        });
        m.put("pending-claims", pc);
        Map<String, Object> dir = new LinkedHashMap<>();
        directory.forEach((id, e) -> {
            Map<String, Object> em = new LinkedHashMap<>();
            em.put("name", e.name());
            if (e.npubHex() != null) em.put("npub", e.npubHex());
            em.put("stamp", e.stamp());
            dir.put(id.toString(), em);
        });
        m.put("directory", dir);
        Map<String, Object> ch = new LinkedHashMap<>();
        challenges.forEach((id, c) -> {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("npub", c.npubHex());
            cm.put("code", c.code());
            cm.put("expires", c.expiresAtMillis());
            ch.put(id.toString(), cm);
        });
        m.put("challenges", ch);
        m.put("outbox", new ArrayList<>(outbox));
        m.put("expiry-processed", new ArrayList<>(expiryProcessed));
        return m;
    }

    /** A string leaf of a loosely-typed persistence map ("" when absent) — Map<?,?> has no usable getOrDefault. */
    private static String str(Map<?, ?> m, String key) {
        Object v = m.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    @SuppressWarnings("unchecked")
    synchronized void fromMap(Map<String, Object> m) {
        pieces.clear();
        seen.clear();
        pendingClaims.clear();
        directory.clear();
        challenges.clear();
        outbox.clear();
        expiryProcessed.clear();
        if (m == null) return;
        if (m.get("pieces") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> pm) {
                    MailPiece p = MailPiece.fromMap((Map<String, Object>) pm);
                    if (p != null) { pieces.put(p.id(), p); seen.add(p.id().toString()); }
                }
            }
        }
        if (m.get("seen") instanceof List<?> list) for (Object o : list) if (o != null) seen.add(String.valueOf(o));
        if (m.get("pending-claims") instanceof Map<?, ?> pcm) {
            pcm.forEach((k, v) -> {
                if (k instanceof String ks && v instanceof Map<?, ?> cm) {
                    Map<Integer, String> forms = new LinkedHashMap<>();
                    if (cm.get("forms") instanceof Map<?, ?> fm) {
                        fm.forEach((fk, fv) -> {
                            try { forms.put(Integer.parseInt(String.valueOf(fk)), String.valueOf(fv)); }
                            catch (NumberFormatException ignored) {}
                        });
                    }
                    pendingClaims.put(ks, new PendingClaim(
                            Boolean.TRUE.equals(cm.get("money")), forms, Boolean.TRUE.equals(cm.get("expired")),
                            cm.get("fund-paid") instanceof Number fn ? fn.doubleValue() : 0,
                            Boolean.TRUE.equals(cm.get("fund-returned"))));
                }
            });
        }
        if (m.get("directory") instanceof Map<?, ?> dm) {
            dm.forEach((k, v) -> {
                if (k instanceof String ks && v instanceof Map<?, ?> em) {
                    try {
                        directory.put(UUID.fromString(ks), new DirEntry(
                                str(em, "name"),
                                em.get("npub") instanceof String ns ? ns : null,
                                em.get("stamp") instanceof Number sn ? sn.longValue() : 0));
                    } catch (IllegalArgumentException ignored) {}
                }
            });
        }
        if (m.get("challenges") instanceof Map<?, ?> cm) {
            cm.forEach((k, v) -> {
                if (k instanceof String ks && v instanceof Map<?, ?> em) {
                    try {
                        challenges.put(UUID.fromString(ks), new Challenge(
                                str(em, "npub"),
                                str(em, "code"),
                                em.get("expires") instanceof Number en ? en.longValue() : 0));
                    } catch (IllegalArgumentException ignored) {}
                }
            });
        }
        if (m.get("outbox") instanceof List<?> list) for (Object o : list) if (o != null) outbox.add(String.valueOf(o));
        if (m.get("expiry-processed") instanceof List<?> list) for (Object o : list) if (o != null) expiryProcessed.add(String.valueOf(o));
    }
}
