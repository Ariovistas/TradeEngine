package io.ariovistas.tradeengine.service;

import io.ariovistas.tradeengine.core.Canon;
import io.ariovistas.tradeengine.core.Manifest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Holds one writer per run and rebuilds every run from the journal at startup. */
@Component
class RunRegistry implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(RunRegistry.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Store store;
    private final TransactionTemplate tx;
    private final Failpoints failpoints;
    private final Metrics metrics;
    private final OutboxRelay relay;
    private final Map<String, RunWriter> writers = new ConcurrentHashMap<>();
    private volatile boolean ready;

    RunRegistry(Store store, TransactionTemplate tx, Failpoints failpoints, Metrics metrics, OutboxRelay relay) {
        this.store = store;
        this.tx = tx;
        this.failpoints = failpoints;
        this.metrics = metrics;
        this.relay = relay;
        metrics.gauge("tradeengine.runs.held", "Runs held for operator review",
                () -> writers.values().stream().filter(w -> w.hold() != null).count());
        metrics.gauge("tradeengine.runs", "Runs loaded", writers::size);
    }

    private RunWriter writer(String runId) {
        return new RunWriter(runId, store, tx, failpoints, metrics, relay::kick);
    }

    @Override
    public void run(ApplicationArguments args) {
        recoverAll();
    }

    synchronized void recoverAll() {
        ready = false;
        writers.clear();
        for (Store.RunRow row : store.runs()) {
            RunWriter w = writer(row.runId());
            long nanos = w.recover();
            writers.put(row.runId(), w);
            log.info("recovered run {} at seq {} in {} ms{}", row.runId(), row.headSeq(), nanos / 1_000_000,
                    w.hold() == null ? "" : " (HELD: " + w.hold() + ")");
        }
        ready = true;
        relay.kick();
    }

    /** Throws a run's memory away and rebuilds it from snapshot plus journal, as a restart would. */
    Map<String, Object> recoverOne(String runId) {
        get(runId);
        RunWriter w = writer(runId);
        w.recover();
        writers.put(runId, w);
        Map<String, Object> view = new LinkedHashMap<>(w.lastRecovery());
        if (w.hold() != null) view.put("runHold", w.hold());
        return view;
    }

    boolean ready() {
        return ready;
    }

    Map<String, RunWriter> all() {
        return writers;
    }

    RunWriter get(String runId) {
        RunWriter w = writers.get(runId);
        if (w == null) throw ApiException.notFound("no run " + runId);
        return w;
    }

    /** Creates a DRAFT run and returns one fresh bearer token per participant (shown once, stored as a digest). */
    synchronized Map<String, Object> create(Manifest m) {
        if (store.runExists(m.runId())) throw ApiException.conflict("RUN_EXISTS", "run " + m.runId() + " already exists");
        Map<String, String> tokens = new LinkedHashMap<>();
        Map<String, String> digests = new LinkedHashMap<>();
        for (var a : m.accounts()) {
            String token = newToken();
            tokens.put(a.accountId(), token);
            digests.put(a.accountId(), Canon.sha256(token));
        }
        tx.executeWithoutResult(s -> store.insertRun(m, digests));
        RunWriter w = writer(m.runId());
        w.recover();
        writers.put(m.runId(), w);
        Map<String, Object> participants = new LinkedHashMap<>();
        tokens.forEach(participants::put);
        return Canon.map("runId", m.runId(), "status", "DRAFT", "manifestHash", m.hash(), "genesisHash", m.genesisHash(),
                "participantTokens", participants);
    }

    /**
     * Loads an exported journal as a new run (C18). The journal must pass a full independent audit
     * first; every batch is then written exactly as exported, so hashes and the replay digest are
     * unchanged. Fresh participant tokens are issued: tokens are never part of an export.
     */
    synchronized Map<String, Object> importJournal(io.ariovistas.tradeengine.audit.Journal j) {
        Manifest m = j.manifest();
        if (store.runExists(m.runId())) throw ApiException.conflict("RUN_EXISTS", "run " + m.runId() + " already exists");
        io.ariovistas.tradeengine.audit.Auditor.Report r = io.ariovistas.tradeengine.audit.Auditor.audit(j);
        if (!r.ok()) {
            throw ApiException.badRequest("JOURNAL_REJECTED", "the journal failed its audit: "
                    + String.join("; ", r.findings().subList(0, Math.min(3, r.findings().size()))));
        }
        Map<String, String> tokens = new LinkedHashMap<>();
        Map<String, String> digests = new LinkedHashMap<>();
        for (var a : m.accounts()) {
            String token = newToken();
            tokens.put(a.accountId(), token);
            digests.put(a.accountId(), Canon.sha256(token));
        }
        tx.executeWithoutResult(s -> {
            store.insertRun(m, digests);
            io.ariovistas.tradeengine.core.Engine e = new io.ariovistas.tradeengine.core.Engine(m);
            for (io.ariovistas.tradeengine.core.Batch b : j.batches()) {
                var cmd = b.parsedCommand();
                e.apply(cmd);
                store.commit(m.runId(), "import", "import-" + b.seq(), cmd.requestHash(), b,
                        io.ariovistas.tradeengine.core.Receipts.of(b), e.status().name());
            }
        });
        RunWriter w = writer(m.runId());
        w.recover();
        writers.put(m.runId(), w);
        relay.kick();
        Map<String, Object> participants = new LinkedHashMap<>();
        tokens.forEach(participants::put);
        return Canon.map("runId", m.runId(), "status", w.read(e -> e.status().name()), "headSeq", Long.toString(r.headSeq()),
                "replayDigest", r.replayDigest(), "imported", true, "participantTokens", participants);
    }

    /** Replaces a participant's token; the old one stops working at once. Returns the new token (shown once). */
    String rotate(String runId, String accountId) {
        get(runId);
        if (!store.participantExists(runId, accountId)) throw ApiException.notFound("no participant " + accountId);
        String token = newToken();
        store.rotateParticipant(runId, accountId, Canon.sha256(token));
        return token;
    }

    void revoke(String runId, String accountId) {
        get(runId);
        if (!store.participantExists(runId, accountId)) throw ApiException.notFound("no participant " + accountId);
        store.revokeParticipant(runId, accountId);
    }

    private static String newToken() {
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        return "te_" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }
}
