package io.ariovistas.tradeengine.service;

import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Canon;
import io.ariovistas.tradeengine.market.MarketView;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Transactional outbox relay (C11). The writer inserts one outbox row in the same transaction as
 * each batch; this relay delivers pending rows in sequence order to the consumers and marks them
 * sent. Delivery is at least once: a crash between delivery and marking sends the row again, and
 * consumers drop it by sequence and hash.
 *
 * <p>Consumers here are the in-process market view (always) and, optionally, an NDJSON file per
 * run that stands in for an external topic. No external broker is contacted.
 */
@Component
class OutboxRelay {
    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final Store store;
    private final MarketHub hub;
    private final Metrics metrics;
    private final Path fileSinkDir;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "outbox-relay");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean queued = new AtomicBoolean();
    private volatile boolean paused;

    OutboxRelay(Store store, MarketHub hub, Metrics metrics,
                @Value("${tradeengine.outbox.file-sink:false}") boolean fileSink,
                @Value("${tradeengine.data-dir}") String dataDir) {
        this.store = store;
        this.hub = hub;
        this.metrics = metrics;
        this.fileSinkDir = fileSink ? Path.of(dataDir, "outbox") : null;
        metrics.gauge("tradeengine.outbox.pending", "Outbox rows not yet delivered", store::outboxPendingTotal);
    }

    /** Asks for a drain soon. Many kicks while one is queued collapse into one drain. */
    void kick() {
        if (queued.compareAndSet(false, true)) {
            worker.execute(() -> {
                queued.set(false);
                drain();
            });
        }
    }

    @Scheduled(fixedDelayString = "${tradeengine.outbox.poll-ms:1000}")
    void poll() {
        kick();
    }

    /** Operator drill: stop delivering (rows pile up, projections lag) until resumed. */
    void pause(boolean p) {
        paused = p;
        if (!p) kick();
    }

    boolean paused() {
        return paused;
    }

    synchronized int drain() {
        if (paused) return 0;
        int delivered = 0;
        Set<String> stopped = new HashSet<>();
        for (int round = 0; round < 50; round++) {
            List<Store.OutboxRow> rows = store.pendingOutbox(500);
            if (rows.isEmpty()) break;
            int before = delivered;
            for (Store.OutboxRow row : rows) {
                if (stopped.contains(row.runId())) continue;
                try {
                    Batch b = store.batch(row.runId(), row.seq());
                    if (b == null || !b.hash().equals(row.digest())) throw new IllegalStateException("outbox digest does not match batch");
                    MarketView.Result r = hub.publish(b);
                    if (r.status() == MarketView.Status.GAP) {
                        stopped.add(row.runId()); // an earlier row is still pending; wait for it
                        continue;
                    }
                    if (fileSinkDir != null) appendToFile(b);
                    store.markSent(row.runId(), row.seq());
                    metrics.relayed();
                    delivered++;
                } catch (RuntimeException | IOException e) {
                    log.warn("relay: run {} seq {} failed: {}", row.runId(), row.seq(), e.toString());
                    store.markFailed(row.runId(), row.seq(), e.toString());
                    metrics.relayFailure();
                    stopped.add(row.runId()); // keep order per run: do not deliver later rows past a failed one
                }
            }
            if (delivered == before) break;
        }
        return delivered;
    }

    private void appendToFile(Batch b) throws IOException {
        Files.createDirectories(fileSinkDir);
        Files.writeString(fileSinkDir.resolve(b.runId() + ".ndjson"), Canon.json(b.toCanon()) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }
}
