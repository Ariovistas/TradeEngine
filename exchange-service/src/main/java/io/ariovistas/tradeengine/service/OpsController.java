package io.ariovistas.tradeengine.service;

import io.ariovistas.tradeengine.audit.EvidenceBundle;
import io.ariovistas.tradeengine.audit.Journal;
import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Canon;
import io.ariovistas.tradeengine.core.Event;
import io.ariovistas.tradeengine.core.Instrument;
import io.ariovistas.tradeengine.core.Order;
import io.ariovistas.tradeengine.core.Snapshot;
import io.ariovistas.tradeengine.core.Trade;
import io.ariovistas.tradeengine.market.MarketView;
import io.ariovistas.tradeengine.scenario.ScenarioGenerator;
import jakarta.servlet.http.HttpServletRequest;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 1.0 endpoints: operations overview, snapshots and recovery, outbox relay controls, projection
 * reads, journal timeline, trade explanations, evidence bundles, journal import and participant
 * token rotation. Operator-only unless noted.
 */
@RestController
@RequestMapping("/api/v1")
class OpsController {

    private final RunRegistry runs;
    private final Auth auth;
    private final Store store;
    private final MarketHub hub;
    private final OutboxRelay relay;
    private final SnapshotService snapshots;

    OpsController(RunRegistry runs, Auth auth, Store store, MarketHub hub, OutboxRelay relay, SnapshotService snapshots) {
        this.runs = runs;
        this.auth = auth;
        this.store = store;
        this.hub = hub;
        this.relay = relay;
        this.snapshots = snapshots;
    }

    // ------------------------------------------------------------------ public

    @GetMapping("/scenario-profiles")
    List<Object> profiles() {
        List<Object> out = new ArrayList<>();
        Map<String, String> about = Map.of(
                "PASSIVE", "Non-crossing quotes that build depth, some cancels",
                "CROSSING", "Overlapping prices, most orders trade",
                "CANCEL_HEAVY", "Many cancels and replaces on a shallow book",
                "MIXED", "A blend of the others",
                "BURST", "Large aggressive orders that sweep several levels",
                "HOTSPOT", "Four in five orders on the first instrument");
        for (ScenarioGenerator.Profile p : ScenarioGenerator.Profile.values()) {
            out.add(Canon.map("name", p.name().toLowerCase(Locale.ROOT).replace('_', '-'), "description", about.get(p.name())));
        }
        return out;
    }

    /** Public depth from the read model, with how far it trails the authoritative head. */
    @GetMapping("/runs/{runId}/market/{symbol}")
    Map<String, Object> market(@PathVariable String runId, @PathVariable String symbol,
                               @RequestParam(defaultValue = "10") int levels, @RequestParam(defaultValue = "20") int trades) {
        RunWriter w = runs.get(runId);
        MarketView v = hub.view(runId);
        Map<String, Object> snap = v.snapshotMessage(symbol, Math.max(1, Math.min(levels, 50)), Math.max(0, Math.min(trades, 200)));
        if (snap == null) throw ApiException.notFound("no instrument " + symbol + " in run " + runId);
        long head = w.read(e -> e.seq());
        snap.put("headSeq", Long.toString(head));
        snap.put("lagSeq", Long.toString(head - v.seq()));
        snap.put("stale", head != v.seq() || v.quarantine() != null);
        if (v.quarantine() != null) snap.put("quarantine", v.quarantine());
        return snap;
    }

    /** Why a trade happened at its price: the plan's "explain this fill" view. Public (no account ids). */
    @GetMapping("/runs/{runId}/trades/{tradeId}/explain")
    Map<String, Object> explain(@PathVariable String runId, @PathVariable String tradeId) {
        return runs.get(runId).read(e -> {
            Trade t = null;
            for (Trade x : e.trades()) if (x.tradeId().equals(tradeId)) t = x;
            if (t == null) throw ApiException.notFound("no trade " + tradeId);
            Order maker = e.order(t.makerOrderId());
            Order taker = e.order(t.takerOrderId());
            Instrument ins = e.manifest().instrument(t.symbol());
            long improvementTicks = Math.abs(taker.limitTicks() - t.priceTicks());
            long improvementMinor = Math.multiplyExact(Math.multiplyExact(improvementTicks, t.lots()),
                    Math.multiplyExact(ins.tickValueMinor(), ins.lotSize()));
            String verb = t.aggressorSide().name().equals("BUY") ? "buy" : "sell";
            String why = "The incoming " + verb + " order (limit " + taker.limitTicks() + ", accepted at seq "
                    + taker.acceptanceSeq() + ") crossed the resting order accepted at seq " + maker.acceptanceSeq()
                    + " with limit " + maker.limitTicks() + ". Trades execute at the resting order's price, so the price is "
                    + t.priceTicks() + ". Among resting orders the best price goes first, then the earliest at that price.";
            return Canon.map("tradeId", t.tradeId(), "seq", Long.toString(t.seq()), "symbol", t.symbol(),
                    "lots", Long.toString(t.lots()), "priceTicks", Long.toString(t.priceTicks()),
                    "aggressorSide", t.aggressorSide().name(),
                    "maker", Canon.map("orderId", maker.id(), "side", maker.side().name(), "limitTicks", Long.toString(maker.limitTicks()),
                            "acceptedSeq", Long.toString(maker.acceptanceSeq())),
                    "taker", Canon.map("orderId", taker.id(), "side", taker.side().name(), "limitTicks", Long.toString(taker.limitTicks()),
                            "acceptedSeq", Long.toString(taker.acceptanceSeq()), "tif", taker.tif().name()),
                    "priceImprovementTicks", Long.toString(improvementTicks),
                    "priceImprovementMinor", Long.toString(improvementMinor),
                    "rule", "price-time priority; execution at the resting price",
                    "explanation", why);
        });
    }

    // ------------------------------------------------------------------ operator

    @GetMapping("/ops/overview")
    Map<String, Object> overview(HttpServletRequest req) {
        auth.admin(req, null);
        List<Object> list = new ArrayList<>();
        runs.all().values().stream().sorted((a, b) -> a.runId.compareTo(b.runId)).forEach(w -> {
            long head = w.read(e -> e.seq());
            MarketView v = hub.loadedView(w.runId);
            list.add(Canon.map("runId", w.runId, "status", w.read(e -> e.status().name()), "headSeq", Long.toString(head),
                    "hold", w.hold(), "outboxPending", Long.toString(store.outboxPending(w.runId)),
                    "projectionSeq", v == null ? null : Long.toString(v.seq()),
                    "projectionLag", v == null ? null : Long.toString(head - v.seq()),
                    "projectionQuarantine", v == null ? null : v.quarantine(),
                    "latestSnapshotSeq", Long.toString(store.latestSnapshotSeq(w.runId)),
                    "lastRecovery", w.lastRecovery()));
        });
        var rt = ManagementFactory.getRuntimeMXBean();
        var mem = Runtime.getRuntime();
        return Canon.map("simulationOnly", true, "ready", runs.ready(), "runs", list,
                "relayPaused", relay.paused(), "outboxPendingTotal", Long.toString(store.outboxPendingTotal()),
                "wsSessions", Long.toString(hub.sessions()), "uptimeSeconds", Long.toString(rt.getUptime() / 1000),
                "heapUsedMb", Long.toString((mem.totalMemory() - mem.freeMemory()) >> 20),
                "recentAudit", new ArrayList<Object>(store.recentAudit(20)));
    }

    @PostMapping("/runs/{runId}/snapshots")
    Map<String, Object> snapshot(HttpServletRequest req, @PathVariable String runId) {
        Auth.Caller c = auth.admin(req, runId);
        Snapshot s = snapshots.take(runId);
        store.audit(c.actor(), runId, "SNAPSHOT", "seq " + s.seq());
        return Canon.map("runId", runId, "seq", Long.toString(s.seq()), "sha256", s.sha256(), "stateDigest", s.stateDigest(),
                "bytes", Long.toString(s.body().length()));
    }

    @GetMapping("/runs/{runId}/snapshots")
    Map<String, Object> listSnapshots(HttpServletRequest req, @PathVariable String runId) {
        auth.admin(req, runId);
        runs.get(runId);
        List<Object> out = new ArrayList<>();
        for (Store.SnapshotInfo i : store.snapshotInfo(runId)) {
            out.add(Canon.map("seq", Long.toString(i.seq()), "sha256", i.sha256(), "bytes", Long.toString(i.bytes()),
                    "createdAt", i.createdAt()));
        }
        return Canon.map("runId", runId, "snapshots", out);
    }

    /** Rebuilds one run's memory from snapshot plus journal, as a restart would, and reports how. */
    @PostMapping("/runs/{runId}/recover")
    Map<String, Object> recover(HttpServletRequest req, @PathVariable String runId) {
        Auth.Caller c = auth.admin(req, runId);
        Map<String, Object> v = runs.recoverOne(runId);
        store.audit(c.actor(), runId, "RECOVER", v.get("runHold") == null ? "OK" : "HELD");
        return v;
    }

    @GetMapping("/runs/{runId}/recovery")
    Map<String, Object> recovery(HttpServletRequest req, @PathVariable String runId) {
        auth.admin(req, runId);
        return runs.get(runId).lastRecovery();
    }

    @PostMapping("/ops/relay/{action}")
    Map<String, Object> relayControl(HttpServletRequest req, @PathVariable String action) {
        Auth.Caller c = auth.admin(req, null);
        switch (action) {
            case "pause" -> relay.pause(true);
            case "resume" -> relay.pause(false);
            case "drain" -> relay.drain();
            default -> throw ApiException.badRequest("INVALID_ACTION", "action must be pause, resume or drain");
        }
        store.audit(c.actor(), null, "RELAY_" + action.toUpperCase(Locale.ROOT), "OK");
        return Canon.map("paused", relay.paused(), "outboxPendingTotal", Long.toString(store.outboxPendingTotal()));
    }

    @GetMapping("/runs/{runId}/projection")
    Map<String, Object> projection(HttpServletRequest req, @PathVariable String runId) {
        auth.admin(req, runId);
        RunWriter w = runs.get(runId);
        MarketView v = hub.view(runId);
        long head = w.read(e -> e.seq());
        return Canon.map("runId", runId, "headSeq", Long.toString(head), "projectionSeq", Long.toString(v.seq()),
                "lagSeq", Long.toString(head - v.seq()), "quarantine", v.quarantine(),
                "outboxPending", Long.toString(store.outboxPending(runId)), "consumers", new ArrayList<Object>(store.projectionHeads(runId)));
    }

    @PostMapping("/runs/{runId}/projection/rebuild")
    Map<String, Object> rebuild(HttpServletRequest req, @PathVariable String runId) {
        Auth.Caller c = auth.admin(req, runId);
        runs.get(runId);
        Map<String, Object> r = hub.rebuild(runId);
        store.audit(c.actor(), runId, "PROJECTION_REBUILD", "OK");
        return r;
    }

    @GetMapping("/runs/{runId}/journal")
    Map<String, Object> journal(HttpServletRequest req, @PathVariable String runId, @RequestParam(defaultValue = "0") long afterSeq,
                                @RequestParam(defaultValue = "50") int limit) {
        auth.admin(req, runId);
        runs.get(runId);
        List<Object> out = new ArrayList<>();
        long next = afterSeq;
        for (Batch b : store.batchesAfter(runId, afterSeq, Math.max(1, Math.min(limit, 500)))) {
            List<Object> events = new ArrayList<>();
            for (Event ev : b.events()) events.add(ev.line());
            out.add(Canon.map("seq", Long.toString(b.seq()), "hash", b.hash(), "prevHash", b.prevHash(), "outcome", b.outcome(),
                    "command", b.command(), "events", events, "deltas", Long.toString(b.deltas().size())));
            next = b.seq();
        }
        return Canon.map("runId", runId, "afterSeq", Long.toString(afterSeq), "nextAfterSeq", Long.toString(next), "batches", out);
    }

    @GetMapping(path = "/runs/{runId}/evidence", produces = "application/zip")
    ResponseEntity<byte[]> evidence(HttpServletRequest req, @PathVariable String runId) {
        Auth.Caller c = auth.admin(req, runId);
        runs.get(runId);
        store.audit(c.actor(), runId, "EVIDENCE", "OK");
        byte[] zip = EvidenceBundle.build(new Journal(store.manifest(runId), store.batches(runId)), store.auditActions(runId));
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + runId + "-evidence.zip\"")
                .contentType(MediaType.parseMediaType("application/zip")).body(zip);
    }

    @PostMapping(path = "/evidence/verify", consumes = {"application/zip", MediaType.APPLICATION_OCTET_STREAM_VALUE})
    Map<String, Object> verifyEvidence(HttpServletRequest req, @RequestBody byte[] zip) {
        auth.admin(req, null);
        if (zip.length > 64 * 1024 * 1024) throw ApiException.badRequest("TOO_LARGE", "bundle is larger than 64 MB");
        return EvidenceBundle.verify(zip).toView();
    }

    @PostMapping(path = "/runs/import", consumes = {"application/x-ndjson", MediaType.TEXT_PLAIN_VALUE})
    ResponseEntity<Map<String, Object>> importJournal(HttpServletRequest req, @RequestBody byte[] body) {
        Auth.Caller c = auth.admin(req, null);
        if (body.length > 256 * 1024 * 1024) throw ApiException.badRequest("TOO_LARGE", "journal is larger than 256 MB");
        Journal j;
        try {
            j = Journal.parse(new String(body, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw ApiException.badRequest("INVALID_JOURNAL", "not a TradeEngine journal: " + e.getMessage());
        }
        Map<String, Object> r = runs.importJournal(j);
        store.audit(c.actor(), j.manifest().runId(), "IMPORT", "OK seq " + r.get("headSeq"));
        return ResponseEntity.status(201).body(r);
    }

    @GetMapping("/runs/{runId}/participants")
    Map<String, Object> participants(HttpServletRequest req, @PathVariable String runId) {
        auth.admin(req, runId);
        runs.get(runId);
        List<Object> out = new ArrayList<>();
        for (Map<String, Object> row : store.participants(runId)) {
            out.add(Canon.map("accountId", String.valueOf(row.get("account_id")),
                    "revoked", row.get("revoked_at") != null, "rotatedAt", row.get("rotated_at") == null ? null : String.valueOf(row.get("rotated_at"))));
        }
        return Canon.map("runId", runId, "participants", out);
    }

    @PostMapping("/runs/{runId}/participants/{accountId}/rotate")
    Map<String, Object> rotate(HttpServletRequest req, @PathVariable String runId, @PathVariable String accountId) {
        Auth.Caller c = auth.admin(req, runId);
        String token = runs.rotate(runId, accountId);
        store.audit(c.actor(), runId, "TOKEN_ROTATE", accountId);
        return Canon.map("runId", runId, "accountId", accountId, "token", token, "note", "shown once; the old token no longer works");
    }

    @PostMapping("/runs/{runId}/participants/{accountId}/revoke")
    Map<String, Object> revoke(HttpServletRequest req, @PathVariable String runId, @PathVariable String accountId) {
        Auth.Caller c = auth.admin(req, runId);
        runs.revoke(runId, accountId);
        store.audit(c.actor(), runId, "TOKEN_REVOKE", accountId);
        return Canon.map("runId", runId, "accountId", accountId, "revoked", true);
    }
}
