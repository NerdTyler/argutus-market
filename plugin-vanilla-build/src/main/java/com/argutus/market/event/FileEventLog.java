package com.argutus.market.event;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * The file event log (SPEC §M9) — the default implementation,
 * the one every server gets: nobody is forced onto Nostr to
 * have a memory.
 *
 * Each instance appends to its OWN file in the shared events
 * directory (events/<instance-id>.jsonl, one JSON event per
 * line), so the two cross-server instances never contend over
 * one file; replay merges every instance's file. The chain is
 * per instance and resumes across restarts from the file's
 * last line.
 */
public final class FileEventLog implements EventLogPort {

    private final File eventsDir;
    private final File ownFile;
    private final String instanceId;
    private final Logger logger;
    private long nextSeq = 1;
    private String lastId = MarketEvent.GENESIS;

    public FileEventLog(File eventsDir, String instanceId, Logger logger) {
        this.eventsDir = eventsDir;
        this.instanceId = instanceId;
        this.logger = logger;
        this.ownFile = new File(eventsDir, sanitize(instanceId) + ".jsonl");
        resume();
    }

    private void resume() {
        List<MarketEvent> mine = readFile(ownFile);
        for (MarketEvent e : mine) {
            if (e.instanceId().equals(instanceId) && e.seq() >= nextSeq) {
                nextSeq = e.seq() + 1;
                lastId = e.id();
            }
        }
    }

    @Override
    public synchronized MarketEvent append(String type, Map<String, String> data, long timestampMillis) {
        try {
            MarketEvent e = MarketEvent.create(nextSeq, instanceId, timestampMillis, type, data, lastId);
            eventsDir.mkdirs();
            Files.writeString(ownFile.toPath(), e.toJson() + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            nextSeq++;
            lastId = e.id();
            return e;
        } catch (IOException | RuntimeException ex) {
            logger.warning("ArgutusMarket event log: append failed (" + ex.getMessage() + ") — the act stands; its memory is missing.");
            return null;
        }
    }

    @Override
    public List<MarketEvent> replay() {
        List<MarketEvent> out = new ArrayList<>();
        File[] files = eventsDir.listFiles((d, n) -> n.endsWith(".jsonl"));
        if (files != null) {
            for (File f : files) out.addAll(readFile(f));
        }
        return EventChain.replayOrder(out);
    }

    private List<MarketEvent> readFile(File f) {
        List<MarketEvent> out = new ArrayList<>();
        if (!f.isFile()) return out;
        try {
            for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                String t = line.trim();
                if (t.isEmpty()) continue;
                try { out.add(MarketEvent.fromJson(t)); }
                catch (RuntimeException badLine) { /* a torn line is skipped; chain verification will report the gap */ }
            }
        } catch (IOException ignored) {}
        return out;
    }

    @Override public String instanceId() { return instanceId; }

    private static String sanitize(String id) {
        String s = id == null ? "" : id.replaceAll("[^A-Za-z0-9._-]", "_");
        return s.isEmpty() ? "instance" : s;
    }
}
