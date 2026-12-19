package io.ariovistas.tradeengine.service;

import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Command;
import io.ariovistas.tradeengine.core.Engine;
import io.ariovistas.tradeengine.core.Json;
import io.ariovistas.tradeengine.core.Manifest;
import io.ariovistas.tradeengine.core.Receipts;
import io.ariovistas.tradeengine.core.Snapshot;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The one authoritative writer for a run. Commands are applied strictly one at a time:
 * lock the run row, check the database head equals the in-memory head, check the idempotency key,
 * apply the command to the engine, write command + batch + outbox and advance the head, commit.
 *
 * <p>If anything fails after the engine changed, the writer throws its in-memory state away and
 * rebuilds it from the committed journal, then checks whether the command actually committed.
 * Memory is never trusted over the database.
 */
final class RunWriter {
    private static final Logger log = LoggerFactory.getLogger(RunWriter.class);
    static final int MAX_WAITING = 256;

    final String runId;
    private final Store store;
    private final TransactionTemplate tx;
    private final Failpoints failpoints;
    private final ReentrantLock lock = new ReentrantLock(true);
    private final Semaphore admission = new Semaphore(MAX_WAITING);
    private final Metrics metrics;
    private final Runnable onCommit;
    private Engine engine;
    private volatile String hold;
    private volatile Map<String, Object> lastRecovery = Map.of();

    RunWriter(String runId, Store store, TransactionTemplate tx, Failpoints failpoints, Metrics metrics, Runnable onCommit) {
        this.runId = runId;
        this.store = store;
        this.tx = tx;
        this.failpoints = failpoints;
        this.metrics = metrics;
        this.onCommit = onCommit;
    }

    /**
     * Rebuilds memory from the newest verified snapshot plus the journal tail (C10). Each tail
     * batch is re-executed and must reproduce its stored hash; a snapshot that fails any check is
     * skipped. With no usable snapshot the whole journal is re-executed from genesis.
     */
    long recover() {
        lock.lock();
        try {
            long start = System.nanoTime();
            Manifest m = store.manifest(runId);
            List<Batch> batches = store.batches(runId);
            Store.RunRow row = store.run(runId);
            Snapshot.Recovery rec = Snapshot.recover(m, store.snapshots(runId, 3), batches);
            Engine e = rec.engine();
            long nanos = System.nanoTime() - start;
            Map<String, Object> view = rec.toView();
            view.put("elapsedMs", Long.toString(nanos / 1_000_000));
            view.put("headSeq", Long.toString(e.seq()));
            lastRecovery = view;
            metrics.recovery(nanos);
            if (!rec.skipped().isEmpty()) log.warn("run {}: skipped snapshots {}", runId, rec.skipped());
            if (rec.hold() != null) {
                engine = e;
                hold = rec.hold();
                metrics.invariantFailure();
                log.error("run {} held: {}", runId, hold);
                return nanos;
            }
            if (row == null || row.headSeq() != e.seq() || !row.lastHash().equals(e.lastHash())) {
                engine = e;
                hold = "run head does not match the journal";
                metrics.invariantFailure();
                log.error("run {} held: {}", runId, hold);
                return nanos;
            }
            engine = e;
            hold = null;
            return nanos;
        } finally {
            lock.unlock();
        }
    }

    Map<String, Object> lastRecovery() {
        return lastRecovery;
    }

    /** A verified copy of the current state, taken under the writer lock so it is a committed head. */
    Snapshot snapshot() {
        lock.lock();
        try {
            return Snapshot.of(engine);
        } finally {
            lock.unlock();
        }
    }

    String hold() {
        return hold;
    }

    /** Applies one command durably and returns its receipt (the saved one for a repeated key). */
    Map<String, Object> submit(String actor, String key, Command cmd) {
        if (!admission.tryAcquire()) throw ApiException.busy();
        try {
            lock.lock();
            try {
                return submitLocked(actor, key, cmd);
            } finally {
                lock.unlock();
            }
        } finally {
            admission.release();
        }
    }

    private Map<String, Object> submitLocked(String actor, String key, Command cmd) {
        if (hold != null) throw ApiException.unavailable("RUN_HELD", "run is held for operator review: " + hold, null);
        String requestHash = cmd.requestHash();
        String lookup = "/api/v1/runs/" + runId + "/receipts/" + key;
        long before = engine.seq();
        long t0 = System.nanoTime();
        try {
            Map<String, Object> receipt = tx.execute(status -> {
                Store.RunRow row = store.lockRun(runId);
                if (row.headSeq() != engine.seq() || !row.lastHash().equals(engine.lastHash())) {
                    throw new StaleWriter();
                }
                Store.CommandRow existing = store.findCommand(runId, actor, key);
                if (existing != null) {
                    if (!existing.requestHash().equals(requestHash)) {
                        throw ApiException.conflict("KEY_REUSED", "this Idempotency-Key was already used with a different request");
                    }
                    Map<String, Object> saved = Json.parseObject(existing.receipt());
                    saved.put("replayed", true);
                    metrics.replayedKey();
                    return saved;
                }
                Batch b = engine.apply(cmd);
                Map<String, Object> r = Receipts.of(b);
                store.commit(runId, actor, key, requestHash, b, r, engine.status().name());
                failpoints.beforeCommit();
                return r;
            });
            failpoints.afterCommit();
            if (engine.seq() != before) {
                metrics.committed(Batch.ACCEPTED.equals(receipt.get("outcome")), System.nanoTime() - t0);
                onCommit.run();
            }
            return receipt;
        } catch (ApiException e) {
            if (engine.seq() != before) recover();
            throw e;
        } catch (StaleWriter e) {
            recover();
            throw ApiException.unavailable("STALE_WRITER", "the writer was behind the journal and has reloaded; retry with the same key", lookup);
        } catch (RuntimeException e) {
            log.warn("run {}: commit outcome unknown for key, reloading from the journal ({})", runId, e.toString());
            recover();
            Store.CommandRow saved = store.findCommand(runId, actor, key);
            if (saved != null && saved.requestHash().equals(requestHash)) {
                Map<String, Object> r = Json.parseObject(saved.receipt());
                r.put("recovered", true);
                return r;
            }
            throw ApiException.unavailable("COMMIT_UNCONFIRMED",
                    "the command was not confirmed as committed; look up the receipt, then retry with the same key", lookup);
        }
    }

    /** Runs a read against a consistent engine state. */
    <T> T read(Function<Engine, T> f) {
        lock.lock();
        try {
            return f.apply(engine);
        } finally {
            lock.unlock();
        }
    }

    private static final class StaleWriter extends RuntimeException {
        StaleWriter() {
            super("stale writer", null, false, false);
        }
    }
}
