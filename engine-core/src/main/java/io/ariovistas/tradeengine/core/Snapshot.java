package io.ariovistas.tradeengine.core;

import java.util.List;
import java.util.Map;

/**
 * A verified copy of a run's full state at one committed sequence (capability C10). Recovery
 * loads the newest snapshot whose checksum, manifest, rule version and state digest all check out,
 * then re-executes only the journal tail after it. A snapshot that fails any check is ignored and
 * recovery falls back to an older one or to genesis; the journal itself is never changed.
 *
 * @param body     canonical JSON of {@link Engine#snapshotState()}
 * @param sha256   SHA-256 of {@code body}
 * @param stateDigest the engine's {@link Engine#stateDigest()} at that sequence
 */
public record Snapshot(String runId, long seq, String lastHash, String stateDigest, String body, String sha256) {

    public static final int SCHEMA_VERSION = 1;

    public static Snapshot of(Engine e) {
        String body = Canon.json(e.snapshotState());
        return new Snapshot(e.runId(), e.seq(), e.lastHash(), e.stateDigest(), body, Canon.sha256(body));
    }

    /** Checks the checksum and rebuilds the engine; throws {@link IllegalArgumentException} on any mismatch. */
    public Engine restore(Manifest manifest) {
        if (!Canon.sha256(body).equals(sha256)) throw new IllegalArgumentException("snapshot checksum mismatch");
        Engine e = Engine.restore(manifest, Json.parseObject(body));
        if (e.seq() != seq || !e.lastHash().equals(lastHash)) {
            throw new IllegalArgumentException("snapshot header does not match its body");
        }
        if (!e.stateDigest().equals(stateDigest)) throw new IllegalArgumentException("restored state digest mismatch");
        return e;
    }

    /**
     * Recovers from the newest usable snapshot plus the journal tail. {@code snapshots} may be in
     * any order; {@code batches} is the full committed journal. Each tail batch is re-executed and
     * must reproduce the stored hash.
     */
    public static Recovery recover(Manifest manifest, List<Snapshot> snapshots, List<Batch> batches) {
        java.util.List<Snapshot> sorted = new java.util.ArrayList<>(snapshots);
        sorted.sort((a, b) -> Long.compare(b.seq(), a.seq()));
        java.util.List<String> skipped = new java.util.ArrayList<>();
        Engine engine = null;
        Snapshot used = null;
        for (Snapshot s : sorted) {
            if (s.seq() > batches.size()) {
                skipped.add("seq " + s.seq() + ": beyond the journal head");
                continue;
            }
            if (s.seq() > 0 && !batches.get((int) s.seq() - 1).hash().equals(s.lastHash())) {
                skipped.add("seq " + s.seq() + ": does not match the journal hash at that sequence");
                continue;
            }
            try {
                engine = s.restore(manifest);
                used = s;
                break;
            } catch (RuntimeException ex) {
                skipped.add("seq " + s.seq() + ": " + ex.getMessage());
            }
        }
        if (engine == null) engine = new Engine(manifest);
        long from = engine.seq();
        for (int i = (int) from; i < batches.size(); i++) {
            Batch b = batches.get(i);
            Batch again = engine.apply(b.parsedCommand());
            if (!again.hash().equals(b.hash())) {
                return new Recovery(engine, used, from, i, skipped, "journal mismatch at seq " + b.seq());
            }
        }
        return new Recovery(engine, used, from, batches.size() - (int) from, skipped, null);
    }

    /**
     * @param fromSeq  the sequence recovery started replaying after (0 = genesis)
     * @param replayed tail batches re-executed
     * @param skipped  snapshots that were ignored and why
     * @param hold     non-null if the journal itself did not re-execute; the run must not accept commands
     */
    public record Recovery(Engine engine, Snapshot snapshot, long fromSeq, long replayed, List<String> skipped, String hold) {
        public Map<String, Object> toView() {
            return Canon.map("fromSeq", Long.toString(fromSeq), "replayed", Long.toString(replayed),
                    "snapshotSeq", snapshot == null ? null : Long.toString(snapshot.seq()),
                    "skippedSnapshots", new java.util.ArrayList<Object>(skipped), "hold", hold);
        }
    }
}
