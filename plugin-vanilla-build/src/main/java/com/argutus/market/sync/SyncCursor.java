package com.argutus.market.sync;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * The relay sync engine's durable cursor (§M16): how far this
 * instance has confirmed its own chain ON the relays (the
 * outbox watermark), how far back its apply window reaches
 * (the last applied event's created_at), and which event ids
 * it has already applied (the idempotence set — applying is
 * absolute-state by construction, and the set keeps replays
 * from doing even that work twice). Host-local state: it lives
 * in the plugin data folder, never in the shared store (two
 * instances sharing a cursor would corrupt both).
 */
public final class SyncCursor {

    /** The applied-id set is bounded: ids older than the backfill window can never be re-fetched anyway. */
    public static final int MAX_APPLIED_IDS = 8192;

    private long publishedSeq = 0;
    private long lastAppliedCreatedAtSeconds = 0;
    private final LinkedHashSet<String> appliedIds = new LinkedHashSet<>();

    public long publishedSeq() { return publishedSeq; }

    public void setPublishedSeq(long seq) { publishedSeq = Math.max(publishedSeq, seq); }

    public long lastAppliedCreatedAtSeconds() { return lastAppliedCreatedAtSeconds; }

    public void setLastAppliedCreatedAtSeconds(long seconds) {
        lastAppliedCreatedAtSeconds = Math.max(lastAppliedCreatedAtSeconds, seconds);
    }

    public boolean isApplied(String eventId) { return appliedIds.contains(eventId); }

    public void markApplied(String eventId) {
        appliedIds.add(eventId);
        while (appliedIds.size() > MAX_APPLIED_IDS) {
            var it = appliedIds.iterator();
            it.next();
            it.remove();
        }
    }

    public int appliedCount() { return appliedIds.size(); }

    // ------------------------------------------------------------ persistence (plain lines; no YAML dependency)

    public void save(File file) {
        StringBuilder sb = new StringBuilder();
        sb.append("published-seq=").append(publishedSeq).append('\n');
        sb.append("last-applied-created=").append(lastAppliedCreatedAtSeconds).append('\n');
        for (String id : appliedIds) sb.append("applied=").append(id).append('\n');
        try {
            File parent = file.getAbsoluteFile().getParentFile();
            if (parent != null) parent.mkdirs();
            File tmp = new File(parent, file.getName() + ".tmp");
            Files.writeString(tmp.toPath(), sb.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp.toPath(), file.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {
            // A lost cursor costs a re-fetch + idempotent re-apply, never correctness.
        }
    }

    public static SyncCursor load(File file) {
        SyncCursor c = new SyncCursor();
        if (!file.isFile()) return c;
        try {
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                String t = line.trim();
                try {
                    if (t.startsWith("published-seq=")) c.publishedSeq = Long.parseLong(t.substring(14));
                    else if (t.startsWith("last-applied-created=")) c.lastAppliedCreatedAtSeconds = Long.parseLong(t.substring(21));
                    else if (t.startsWith("applied=")) c.appliedIds.add(t.substring(8));
                } catch (NumberFormatException ignored) {}
            }
        } catch (IOException ignored) {}
        return c;
    }

    /** Test/embedding view of the applied set. */
    public List<String> appliedIds() { return List.copyOf(appliedIds); }
}
