package io.ariovistas.tradeengine.service;

import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Canon;
import io.ariovistas.tradeengine.core.Json;
import io.ariovistas.tradeengine.core.Manifest;
import io.ariovistas.tradeengine.core.Snapshot;
import io.ariovistas.tradeengine.audit.EvidenceBundle;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Plain JDBC over the journal tables. Transactions are opened by the run writer. */
@Repository
class Store {
    private final JdbcTemplate jdbc;

    Store(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record RunRow(String runId, String state, long headSeq, String lastHash) {}

    record CommandRow(long seq, String requestHash, String receipt) {}

    void insertRun(Manifest m, Map<String, String> tokenDigests) {
        jdbc.update("INSERT INTO runs (run_id, state, head_seq, last_hash, manifest_hash, rule_version) VALUES (?,?,?,?,?,?)",
                m.runId(), "DRAFT", 0L, m.genesisHash(), m.hash(), Manifest.RULE_VERSION);
        jdbc.update("INSERT INTO manifests (run_id, body, hash) VALUES (?,?,?)", m.runId(), Canon.json(m.toCanon()), m.hash());
        tokenDigests.forEach((account, digest) -> jdbc.update(
                "INSERT INTO participants (run_id, account_id, token_digest) VALUES (?,?,?)", m.runId(), account, digest));
    }

    boolean runExists(String runId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM runs WHERE run_id = ?", Integer.class, runId);
        return n != null && n > 0;
    }

    List<RunRow> runs() {
        return jdbc.query("SELECT run_id, state, head_seq, last_hash FROM runs ORDER BY created_at, run_id",
                (rs, i) -> new RunRow(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4)));
    }

    RunRow run(String runId) {
        List<RunRow> rows = jdbc.query("SELECT run_id, state, head_seq, last_hash FROM runs WHERE run_id = ?",
                (rs, i) -> new RunRow(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4)), runId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Locks the run row for the rest of the transaction: the fence against a second writer. */
    RunRow lockRun(String runId) {
        return jdbc.queryForObject("SELECT run_id, state, head_seq, last_hash FROM runs WHERE run_id = ? FOR UPDATE",
                (rs, i) -> new RunRow(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4)), runId);
    }

    Manifest manifest(String runId) {
        String body = jdbc.queryForObject("SELECT body FROM manifests WHERE run_id = ?", String.class, runId);
        return Manifest.fromCanon(Json.parseObject(body));
    }

    List<Batch> batches(String runId) {
        return jdbc.query("SELECT body FROM event_batches WHERE run_id = ? ORDER BY seq",
                (rs, i) -> Batch.fromCanon(Json.parseObject(rs.getString(1))), runId);
    }

    CommandRow findCommand(String runId, String actor, String key) {
        List<CommandRow> rows = jdbc.query(
                "SELECT seq, request_hash, receipt FROM commands WHERE run_id = ? AND actor = ? AND idem_key = ?",
                (rs, i) -> new CommandRow(rs.getLong(1), rs.getString(2), rs.getString(3)), runId, actor, key);
        return rows.isEmpty() ? null : rows.get(0);
    }

    void commit(String runId, String actor, String key, String requestHash, Batch b, Map<String, Object> receipt,
                String newState) {
        jdbc.update("INSERT INTO commands (run_id, seq, actor, idem_key, request_hash, body, outcome, receipt) "
                        + "VALUES (?,?,?,?,?,?,?,?)", runId, b.seq(), actor, key, requestHash, Canon.json(b.command()),
                b.outcome(), Canon.json(receipt));
        jdbc.update("INSERT INTO event_batches (run_id, seq, prev_hash, hash, body) VALUES (?,?,?,?,?)",
                runId, b.seq(), b.prevHash(), b.hash(), Canon.json(b.toCanon()));
        jdbc.update("INSERT INTO outbox (run_id, seq, digest) VALUES (?,?,?)", runId, b.seq(), b.hash());
        int n = jdbc.update("UPDATE runs SET head_seq = ?, last_hash = ?, state = ? WHERE run_id = ? AND head_seq = ?",
                b.seq(), b.hash(), newState, runId, b.seq() - 1);
        if (n != 1) throw new IllegalStateException("run head moved underneath the writer");
    }

    String participant(String runId, String tokenDigest) {
        List<String> rows = jdbc.queryForList(
                "SELECT account_id FROM participants WHERE run_id = ? AND token_digest = ? AND revoked_at IS NULL",
                String.class, runId, tokenDigest);
        return rows.isEmpty() ? null : rows.get(0);
    }

    long outboxPending(String runId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM outbox WHERE run_id = ? AND sent_at IS NULL", Long.class, runId);
        return n == null ? 0 : n;
    }

    void audit(String actor, String runId, String action, String result) {
        jdbc.update("INSERT INTO audit_log (actor, run_id, action, result) VALUES (?,?,?,?)", actor, runId, action, result);
    }

    // ------------------------------------------------------------------ 1.0 additions

    Batch batch(String runId, long seq) {
        List<Batch> rows = jdbc.query("SELECT body FROM event_batches WHERE run_id = ? AND seq = ?",
                (rs, i) -> Batch.fromCanon(Json.parseObject(rs.getString(1))), runId, seq);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<Batch> batchesAfter(String runId, long afterSeq, int limit) {
        return jdbc.query("SELECT body FROM event_batches WHERE run_id = ? AND seq > ? ORDER BY seq LIMIT ?",
                (rs, i) -> Batch.fromCanon(Json.parseObject(rs.getString(1))), runId, afterSeq, limit);
    }

    void insertSnapshot(Snapshot s) {
        jdbc.update("INSERT INTO snapshots (run_id, seq, last_hash, state_digest, sha256, body) VALUES (?,?,?,?,?,?)",
                s.runId(), s.seq(), s.lastHash(), s.stateDigest(), s.sha256(), s.body());
    }

    boolean snapshotExists(String runId, long seq) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM snapshots WHERE run_id = ? AND seq = ?", Integer.class, runId, seq);
        return n != null && n > 0;
    }

    /** Newest first. */
    List<Snapshot> snapshots(String runId, int limit) {
        return jdbc.query("SELECT run_id, seq, last_hash, state_digest, body, sha256 FROM snapshots WHERE run_id = ? "
                        + "ORDER BY seq DESC LIMIT ?",
                (rs, i) -> new Snapshot(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getString(6)), runId, limit);
    }

    record SnapshotInfo(long seq, String sha256, long bytes, String createdAt) {}

    List<SnapshotInfo> snapshotInfo(String runId) {
        return jdbc.query("SELECT seq, sha256, LENGTH(body), created_at FROM snapshots WHERE run_id = ? ORDER BY seq DESC",
                (rs, i) -> new SnapshotInfo(rs.getLong(1), rs.getString(2), rs.getLong(3), String.valueOf(rs.getTimestamp(4))),
                runId);
    }

    long latestSnapshotSeq(String runId) {
        Long n = jdbc.queryForObject("SELECT COALESCE(MAX(seq), -1) FROM snapshots WHERE run_id = ?", Long.class, runId);
        return n == null ? -1 : n;
    }

    /** Keeps the newest {@code keep} snapshots of a run. Snapshots are a cache, never the record. */
    int pruneSnapshots(String runId, int keep) {
        List<Long> seqs = jdbc.queryForList("SELECT seq FROM snapshots WHERE run_id = ? ORDER BY seq DESC", Long.class, runId);
        int n = 0;
        for (int i = keep; i < seqs.size(); i++) n += jdbc.update("DELETE FROM snapshots WHERE run_id = ? AND seq = ?", runId, seqs.get(i));
        return n;
    }

    /** Test helper and operator drill: corrupt a stored snapshot body so recovery has to skip it. */
    int corruptSnapshot(String runId, long seq) {
        return jdbc.update("UPDATE snapshots SET body = CONCAT(body, ' ') WHERE run_id = ? AND seq = ?", runId, seq);
    }

    record OutboxRow(String runId, long seq, String digest, int attempts) {}

    List<OutboxRow> pendingOutbox(int limit) {
        return jdbc.query("SELECT run_id, seq, digest, attempts FROM outbox WHERE sent_at IS NULL ORDER BY run_id, seq LIMIT ?",
                (rs, i) -> new OutboxRow(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getInt(4)), limit);
    }

    void markSent(String runId, long seq) {
        jdbc.update("UPDATE outbox SET sent_at = CURRENT_TIMESTAMP, attempts = attempts + 1, last_error = NULL "
                + "WHERE run_id = ? AND seq = ?", runId, seq);
    }

    void markFailed(String runId, long seq, String error) {
        jdbc.update("UPDATE outbox SET attempts = attempts + 1, last_error = ? WHERE run_id = ? AND seq = ?",
                error.length() > 200 ? error.substring(0, 200) : error, runId, seq);
    }

    long outboxPendingTotal() {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM outbox WHERE sent_at IS NULL", Long.class);
        return n == null ? 0 : n;
    }

    void projectionHead(String runId, String consumer, long seq, String hash, String status, String detail) {
        int n = jdbc.update("UPDATE projection_heads SET applied_seq = ?, applied_hash = ?, status = ?, detail = ?, "
                + "updated_at = CURRENT_TIMESTAMP WHERE run_id = ? AND consumer = ?", seq, hash, status, detail, runId, consumer);
        if (n == 0) {
            jdbc.update("INSERT INTO projection_heads (run_id, consumer, applied_seq, applied_hash, status, detail) "
                    + "VALUES (?,?,?,?,?,?)", runId, consumer, seq, hash, status, detail);
        }
    }

    List<Map<String, Object>> projectionHeads(String runId) {
        return jdbc.queryForList("SELECT consumer, applied_seq, applied_hash, status, detail FROM projection_heads "
                + "WHERE run_id = ? ORDER BY consumer", runId);
    }

    boolean participantExists(String runId, String accountId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM participants WHERE run_id = ? AND account_id = ?",
                Integer.class, runId, accountId);
        return n != null && n > 0;
    }

    void rotateParticipant(String runId, String accountId, String digest) {
        jdbc.update("UPDATE participants SET token_digest = ?, rotated_at = CURRENT_TIMESTAMP, revoked_at = NULL "
                + "WHERE run_id = ? AND account_id = ?", digest, runId, accountId);
    }

    void revokeParticipant(String runId, String accountId) {
        jdbc.update("UPDATE participants SET revoked_at = CURRENT_TIMESTAMP WHERE run_id = ? AND account_id = ?", runId, accountId);
    }

    List<Map<String, Object>> participants(String runId) {
        return jdbc.queryForList("SELECT account_id, revoked_at, rotated_at FROM participants WHERE run_id = ? ORDER BY account_id",
                runId);
    }

    List<EvidenceBundle.Action> auditActions(String runId) {
        return jdbc.query("SELECT at, actor, action, result FROM audit_log WHERE run_id = ? ORDER BY audit_id",
                (rs, i) -> new EvidenceBundle.Action(String.valueOf(rs.getTimestamp(1)), rs.getString(2), rs.getString(3),
                        rs.getString(4)), runId);
    }

    List<Map<String, Object>> recentAudit(int limit) {
        return jdbc.queryForList("SELECT at, actor, run_id, action, result FROM audit_log ORDER BY audit_id DESC LIMIT ?", limit);
    }
}
