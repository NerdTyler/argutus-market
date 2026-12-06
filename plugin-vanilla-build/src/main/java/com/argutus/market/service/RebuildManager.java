package com.argutus.market.service;

import com.argutus.market.event.EventLogPort;
import com.argutus.market.event.MarketEvent;
import com.argutus.market.store.SharedMarketStore;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * The admin rebuild workflow (SPEC §M9): run a rebuild into a
 * candidate held on disk, report its diff, and — only on a
 * separate explicit act — promote the candidate over the live
 * books. Promotion copies the candidate's files into the shared
 * store, drops the live shard cache, reloads, re-syncs the
 * service state, and logs itself as an event. The live books are
 * never touched by the rebuild itself.
 */
public final class RebuildManager {

    private final SharedMarketStore liveStore;
    private final MarketService service;
    private final File sharedDir;
    private final File candidateDir;
    private final java.util.function.Supplier<Map<String, Double>> referenceTable;
    private final java.util.function.DoubleSupplier defaultReferencePrice;
    private final int snapshotRetentionDays;
    private final Logger logger;
    private MarketRebuild.Report lastReport;

    public RebuildManager(SharedMarketStore liveStore, MarketService service, File sharedDir, File candidateDir,
                          java.util.function.Supplier<Map<String, Double>> referenceTable,
                          java.util.function.DoubleSupplier defaultReferencePrice,
                          int snapshotRetentionDays, Logger logger) {
        this.liveStore = liveStore;
        this.service = service;
        this.sharedDir = sharedDir;
        this.candidateDir = candidateDir;
        this.referenceTable = referenceTable;
        this.defaultReferencePrice = defaultReferencePrice;
        this.snapshotRetentionDays = snapshotRetentionDays;
        this.logger = logger;
    }

    public record Outcome(boolean ok, String message, MarketRebuild.Report report) {}

    /** Replay the log into a fresh candidate and diff it against live. Live books are untouched. */
    public Outcome runRebuild() {
        try {
            deleteRecursively(candidateDir.toPath());
            List<MarketEvent> stream = service.events().replay();
            if (stream.isEmpty()) {
                return new Outcome(false, "The event stream is empty — nothing to rebuild from.", null);
            }
            MarketRebuild.Report report = MarketRebuild.rebuild(stream, candidateDir,
                    referenceTable.get(), defaultReferencePrice.getAsDouble(), snapshotRetentionDays);
            List<String> diffs = MarketRebuild.diff(liveStore, report.candidate());
            lastReport = new MarketRebuild.Report(report.eventsApplied(), report.chain(), diffs, report.candidate());
            return new Outcome(true, "Rebuild complete.", lastReport);
        } catch (IOException | RuntimeException ex) {
            logger.warning("ArgutusMarket rebuild failed: " + ex);
            return new Outcome(false, "Rebuild failed: " + ex.getMessage(), null);
        }
    }

    public MarketRebuild.Report lastReport() { return lastReport; }

    /**
     * Promote the held candidate over the live books. Refused
     * when the candidate differs from live (a faithful rebuild
     * is the only candidate worth promoting — anything else is a
     * discrepancy to investigate, not to install).
     */
    public Outcome promoteCandidate(String actorName, long nowMillis) {
        if (lastReport == null) {
            return new Outcome(false, "No rebuild candidate is held — run /market rebuild first.", null);
        }
        if (!lastReport.differences().isEmpty()) {
            return new Outcome(false, "Refused: the candidate differs from the live books in " + lastReport.differences().size()
                    + " place(s). A rebuild that does not reproduce the books is a discrepancy to investigate, not a state to install.", lastReport);
        }
        try {
            copyFile(new File(candidateDir, "market-book.yml"), new File(sharedDir, "market-book.yml"));
            File candidatePlayers = new File(candidateDir, "players");
            File livePlayers = new File(sharedDir, "players");
            livePlayers.mkdirs();
            // Remove live shards the candidate does not know (a faithful candidate knows every player; this keeps the copy exact regardless).
            try (Stream<Path> s = Files.list(livePlayers.toPath())) {
                for (Path p : s.toList()) {
                    if (!new File(candidatePlayers, p.getFileName().toString()).isFile()) Files.deleteIfExists(p);
                }
            }
            if (candidatePlayers.isDirectory()) {
                try (Stream<Path> s = Files.list(candidatePlayers.toPath())) {
                    for (Path p : s.toList()) {
                        Files.copy(p, new File(livePlayers, p.getFileName().toString()).toPath(), StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
            liveStore.invalidateShardCache();
            liveStore.load();
            service.evaluate(nowMillis);
            service.events().append(MarketEvent.REBUILD_PROMOTED,
                    Map.of("actor", actorName, "events", String.valueOf(lastReport.eventsApplied())), nowMillis);
            logger.warning("ArgutusMarket: rebuild candidate PROMOTED by " + actorName + " — the live books were replaced by a verified replay of "
                    + lastReport.eventsApplied() + " committed events.");
            MarketRebuild.Report done = lastReport;
            lastReport = null;
            return new Outcome(true, "Candidate promoted: the live books now stand exactly as the event stream replays them.", done);
        } catch (IOException | RuntimeException ex) {
            logger.warning("ArgutusMarket candidate promotion failed: " + ex);
            return new Outcome(false, "Candidate promotion failed: " + ex.getMessage(), lastReport);
        }
    }

    private static void copyFile(File from, File to) throws IOException {
        if (from.isFile()) Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
