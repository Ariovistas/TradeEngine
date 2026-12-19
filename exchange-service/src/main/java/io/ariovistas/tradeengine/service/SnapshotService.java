package io.ariovistas.tradeengine.service;

import io.ariovistas.tradeengine.core.Snapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Takes a verified snapshot of each run every {@code tradeengine.snapshot.every} committed
 * batches (C10) and keeps the newest few. A snapshot is only a recovery shortcut: the journal stays
 * the record, and a snapshot that fails any check on load is skipped.
 */
@Component
class SnapshotService {
    private static final Logger log = LoggerFactory.getLogger(SnapshotService.class);

    private final RunRegistry runs;
    private final Store store;
    private final Metrics metrics;
    private final long every;
    private final int keep;

    SnapshotService(RunRegistry runs, Store store, Metrics metrics,
                    @Value("${tradeengine.snapshot.every:1000}") long every,
                    @Value("${tradeengine.snapshot.keep:3}") int keep) {
        this.runs = runs;
        this.store = store;
        this.metrics = metrics;
        this.every = every;
        this.keep = keep;
    }

    @Scheduled(fixedDelayString = "${tradeengine.snapshot.check-ms:5000}", initialDelayString = "${tradeengine.snapshot.check-ms:5000}")
    void tick() {
        if (every <= 0 || !runs.ready()) return;
        runs.all().forEach((id, w) -> {
            if (w.hold() != null) return;
            try {
                long head = w.read(e -> e.seq());
                if (head - Math.max(0, store.latestSnapshotSeq(id)) >= every) take(id);
            } catch (RuntimeException e) {
                log.warn("snapshot of run {} failed: {}", id, e.toString());
            }
        });
    }

    /** Takes one snapshot now; returns it (or the existing one at the same sequence). */
    synchronized Snapshot take(String runId) {
        RunWriter w = runs.get(runId);
        if (w.hold() != null) throw ApiException.conflict("RUN_HELD", "a held run is not snapshotted");
        long t0 = System.nanoTime();
        Snapshot s = w.snapshot();
        if (!store.snapshotExists(runId, s.seq())) {
            store.insertSnapshot(s);
            store.pruneSnapshots(runId, keep);
            log.info("run {}: snapshot at seq {} ({} bytes)", runId, s.seq(), s.body().length());
        }
        metrics.snapshot(System.nanoTime() - t0);
        return s;
    }
}
