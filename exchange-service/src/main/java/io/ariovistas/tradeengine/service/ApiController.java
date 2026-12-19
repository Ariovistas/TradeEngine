package io.ariovistas.tradeengine.service;

import io.ariovistas.tradeengine.audit.Auditor;
import io.ariovistas.tradeengine.audit.Journal;
import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Canon;
import io.ariovistas.tradeengine.core.Command;
import io.ariovistas.tradeengine.core.Fixtures;
import io.ariovistas.tradeengine.core.Instrument;
import io.ariovistas.tradeengine.core.Json;
import io.ariovistas.tradeengine.core.Manifest;
import io.ariovistas.tradeengine.core.Order;
import io.ariovistas.tradeengine.core.RunStatus;
import io.ariovistas.tradeengine.core.Side;
import io.ariovistas.tradeengine.core.Tif;
import io.ariovistas.tradeengine.core.Trade;
import io.ariovistas.tradeengine.scenario.ScenarioGenerator;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP contract under /api/v1. Accepted and rejected business outcomes both return 200 with a
 * durable receipt; HTTP errors are for malformed, unauthorized or unconfirmed requests.
 * Quantities and prices travel as decimal strings.
 */
@RestController
@RequestMapping("/api/v1")
class ApiController {

    private final RunRegistry runs;
    private final Auth auth;
    private final Store store;
    private final int scenarioMax;

    ApiController(RunRegistry runs, Auth auth, Store store, @Value("${tradeengine.scenario-max-commands}") int scenarioMax) {
        this.runs = runs;
        this.auth = auth;
        this.store = store;
        this.scenarioMax = scenarioMax;
    }

    // ------------------------------------------------------------------ health and runs

    @GetMapping("/health")
    ResponseEntity<Map<String, Object>> health() {
        List<Object> held = new ArrayList<>();
        runs.all().forEach((id, w) -> { if (w.hold() != null) held.add(id); });
        Map<String, Object> body = Canon.map("status", runs.ready() ? "UP" : "RECOVERING", "runs", runs.all().size(),
                "heldRuns", held, "simulationOnly", true);
        return ResponseEntity.status(runs.ready() ? 200 : 503).body(body);
    }

    @PostMapping(path = "/runs", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Map<String, Object>> createRun(HttpServletRequest req, @RequestBody Map<String, Object> body) {
        Auth.Caller c = auth.admin(req, null);
        only(body, Set.of("fixture", "runId", "manifest"));
        Manifest m;
        try {
            if (body.get("manifest") != null) {
                // re-parse through the strict canonical reader so numbers must be decimal strings
                m = Manifest.fromCanon(Json.parseObject(Canon.json(stringsOnly(body.get("manifest")))));
            } else {
                String fixture = text(body, "fixture", "demo");
                String runId = text(body, "runId", fixture + "-01");
                m = Fixtures.byName(fixture, runId);
            }
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_MANIFEST", e.getMessage());
        }
        Map<String, Object> created = runs.create(m);
        store.audit(c.actor(), m.runId(), "CREATE_RUN", "OK");
        return ResponseEntity.status(201).body(created);
    }

    @GetMapping("/runs")
    List<Object> listRuns() {
        List<Object> out = new ArrayList<>();
        runs.all().values().stream().sorted((a, b) -> a.runId.compareTo(b.runId)).forEach(w -> out.add(summary(w)));
        return out;
    }

    @GetMapping("/runs/{runId}")
    Map<String, Object> getRun(@PathVariable String runId) {
        return summary(runs.get(runId));
    }

    private Map<String, Object> summary(RunWriter w) {
        return w.read(e -> {
            List<Object> instruments = new ArrayList<>();
            for (Instrument i : e.manifest().instruments()) instruments.add(i.toCanon());
            Map<String, Object> m = Canon.map("runId", e.runId(), "status", e.status().name(), "headSeq", s(e.seq()),
                    "lastHash", e.lastHash(), "openOrders", s(e.openOrderCount()), "trades", s(e.trades().size()),
                    "instruments", Json.parse(Canon.json(instruments)), "accounts", s(e.manifest().accounts().size()),
                    "simulationOnly", true);
            if (w.hold() != null) m.put("hold", w.hold());
            return m;
        });
    }

    @GetMapping("/runs/{runId}/whoami")
    Map<String, Object> whoami(HttpServletRequest req, @PathVariable String runId) {
        runs.get(runId);
        Auth.Caller c = auth.require(req, runId);
        return Canon.map("runId", runId, "role", c.admin() ? "operator" : "participant",
                "accountId", c.accountId());
    }

    // ------------------------------------------------------------------ commands

    @PostMapping(path = "/runs/{runId}/lifecycle", consumes = MediaType.APPLICATION_JSON_VALUE)
    Map<String, Object> lifecycle(HttpServletRequest req, @PathVariable String runId,
                                  @RequestHeader("Idempotency-Key") String key, @RequestBody Map<String, Object> body) {
        RunWriter w = runs.get(runId);
        Auth.Caller c = auth.admin(req, runId);
        only(body, Set.of("action"));
        Command.Lifecycle.Action action = enumValue(Command.Lifecycle.Action.class, body.get("action"), "action");
        Map<String, Object> r = w.submit(c.actor(), key(key), new Command.Lifecycle(action));
        store.audit(c.actor(), runId, "LIFECYCLE_" + action, String.valueOf(r.get("outcome")));
        return r;
    }

    @PostMapping(path = "/runs/{runId}/orders", consumes = MediaType.APPLICATION_JSON_VALUE)
    Map<String, Object> newOrder(HttpServletRequest req, @PathVariable String runId,
                                 @RequestHeader("Idempotency-Key") String key, @RequestBody Map<String, Object> body) {
        RunWriter w = runs.get(runId);
        Auth.Caller c = participant(req, runId);
        only(body, Set.of("accountId", "symbol", "side", "limitTicks", "lots", "tif"));
        String account = text(body, "accountId", c.accountId());
        if (!account.equals(c.accountId())) throw ApiException.forbidden("this token belongs to account " + c.accountId());
        Command cmd = new Command.NewOrder(account, required(body, "symbol"), enumValue(Side.class, body.get("side"), "side"),
                decimal(body, "limitTicks"), decimal(body, "lots"), tif(body));
        return w.submit(c.actor(), key(key), cmd);
    }

    @PostMapping("/runs/{runId}/orders/{orderId}/cancel")
    Map<String, Object> cancel(HttpServletRequest req, @PathVariable String runId, @PathVariable String orderId,
                               @RequestHeader("Idempotency-Key") String key,
                               @RequestBody(required = false) Map<String, Object> body) {
        RunWriter w = runs.get(runId);
        Auth.Caller c = participant(req, runId);
        if (body != null) only(body, Set.of());
        requireOwnOrder(w, orderId, c);
        return w.submit(c.actor(), key(key), new Command.Cancel(c.accountId(), orderId));
    }

    @PostMapping(path = "/runs/{runId}/orders/{orderId}/replace", consumes = MediaType.APPLICATION_JSON_VALUE)
    Map<String, Object> replace(HttpServletRequest req, @PathVariable String runId, @PathVariable String orderId,
                                @RequestHeader("Idempotency-Key") String key, @RequestBody Map<String, Object> body) {
        RunWriter w = runs.get(runId);
        Auth.Caller c = participant(req, runId);
        only(body, Set.of("limitTicks", "lots", "tif"));
        requireOwnOrder(w, orderId, c);
        return w.submit(c.actor(), key(key),
                new Command.Replace(c.accountId(), orderId, decimal(body, "limitTicks"), decimal(body, "lots"), tif(body)));
    }

    @GetMapping("/runs/{runId}/receipts/{key}")
    Map<String, Object> receipt(HttpServletRequest req, @PathVariable String runId, @PathVariable String key) {
        runs.get(runId);
        Auth.Caller c = auth.require(req, runId);
        Store.CommandRow row = store.findCommand(runId, c.actor(), key(key));
        if (row == null) throw ApiException.notFound("no committed command with this key for this caller");
        return Json.parseObject(row.receipt());
    }

    // ------------------------------------------------------------------ queries

    @GetMapping("/runs/{runId}/book/{symbol}")
    Map<String, Object> book(@PathVariable String runId, @PathVariable String symbol,
                             @RequestParam(defaultValue = "10") int levels) {
        Map<String, Object> d = runs.get(runId).read(e -> e.depth(symbol, Math.max(1, Math.min(levels, 50))));
        if (d == null) throw ApiException.notFound("no instrument " + symbol + " in run " + runId);
        d.put("stale", false);
        return d;
    }

    @GetMapping("/runs/{runId}/trades")
    Map<String, Object> trades(@PathVariable String runId, @RequestParam(defaultValue = "0") long afterSeq,
                               @RequestParam(defaultValue = "50") int limit, @RequestParam(required = false) String symbol) {
        int max = Math.max(1, Math.min(limit, 500));
        return runs.get(runId).read(e -> {
            List<Object> out = new ArrayList<>();
            List<Trade> all = e.trades();
            // newest first, bounded page
            for (int i = all.size() - 1; i >= 0 && out.size() < max; i--) {
                Trade t = all.get(i);
                if (t.seq() <= afterSeq) break;
                if (symbol == null || symbol.equals(t.symbol())) out.add(t.toPublicView());
            }
            return Canon.map("asOfSeq", s(e.seq()), "trades", out);
        });
    }

    @GetMapping("/runs/{runId}/accounts/{accountId}/portfolio")
    Map<String, Object> portfolio(HttpServletRequest req, @PathVariable String runId, @PathVariable String accountId) {
        RunWriter w = runs.get(runId);
        ownerOrAdmin(req, runId, accountId);
        Map<String, Object> p = w.read(e -> e.portfolio(accountId));
        if (p == null) throw ApiException.notFound("no account " + accountId);
        return p;
    }

    @GetMapping("/runs/{runId}/accounts/{accountId}/orders")
    Map<String, Object> orders(HttpServletRequest req, @PathVariable String runId, @PathVariable String accountId,
                               @RequestParam(required = false) String status, @RequestParam(defaultValue = "100") int limit) {
        RunWriter w = runs.get(runId);
        ownerOrAdmin(req, runId, accountId);
        int max = Math.max(1, Math.min(limit, 500));
        return w.read(e -> {
            if (!e.hasAccount(accountId)) throw ApiException.notFound("no account " + accountId);
            List<Object> out = new ArrayList<>();
            List<Order> mine = e.ordersOf(accountId);
            for (int i = mine.size() - 1; i >= 0 && out.size() < max; i--) {
                Order o = mine.get(i);
                if (status == null || o.status().name().equalsIgnoreCase(status)) out.add(o.toView());
            }
            return Canon.map("accountId", accountId, "asOfSeq", s(e.seq()), "orders", out);
        });
    }

    // ------------------------------------------------------------------ scenario, audit, export

    @PostMapping(path = "/runs/{runId}/scenarios", consumes = MediaType.APPLICATION_JSON_VALUE)
    Map<String, Object> scenario(HttpServletRequest req, @PathVariable String runId, @RequestBody Map<String, Object> body) {
        RunWriter w = runs.get(runId);
        Auth.Caller c = auth.admin(req, runId);
        only(body, Set.of("profile", "seed", "commands"));
        ScenarioGenerator.Profile profile;
        try {
            profile = ScenarioGenerator.Profile.parse(text(body, "profile", "mixed"));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_PROFILE", "profile must be passive, crossing, cancel-heavy, mixed, burst or hotspot");
        }
        long seed = body.containsKey("seed") ? decimal(body, "seed") : 42;
        long count = body.containsKey("commands") ? decimal(body, "commands") : 1000;
        if (count < 1 || count > scenarioMax) {
            throw ApiException.badRequest("TOO_MANY_COMMANDS", "commands must be 1.." + scenarioMax);
        }
        Object[] state = w.read(e -> new Object[] {e.manifest(), e.seq(), e.status()});
        if (state[2] != RunStatus.ACTIVE) throw ApiException.conflict("RUN_NOT_ACTIVE", "activate the run first");
        ScenarioGenerator.Trace t = ScenarioGenerator.generate((Manifest) state[0], profile, seed, (int) count, false,
                (Long) state[1]);
        long start = System.nanoTime();
        long accepted = 0;
        long rejected = 0;
        long trades = 0;
        String prefix = "scn-" + t.hash().substring(0, 12) + "-";
        for (int i = 0; i < t.commands().size(); i++) {
            Map<String, Object> r = w.submit("scenario", prefix + i, t.commands().get(i));
            if (Batch.ACCEPTED.equals(r.get("outcome"))) accepted++;
            else rejected++;
            if (r.get("fills") instanceof List<?> f) trades += f.size();
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        store.audit(c.actor(), runId, "SCENARIO", profile + " x" + count);
        return Canon.map("profile", profile.name(), "seed", s(seed), "traceHash", t.hash(), "submitted", s(t.commands().size()),
                "accepted", s(accepted), "rejected", s(rejected), "fillsAsTaker", s(trades), "elapsedMs", s(ms),
                "durableCommandsPerSecond", s(ms == 0 ? t.commands().size() : t.commands().size() * 1000L / ms),
                "headSeq", w.read(e -> s(e.seq())),
                "note", "Synthetic workload on this machine. Each command is its own durable transaction. Not a benchmark.");
    }

    @GetMapping("/runs/{runId}/audit")
    Map<String, Object> audit(HttpServletRequest req, @PathVariable String runId) {
        RunWriter w = runs.get(runId);
        Auth.Caller c = auth.admin(req, runId);
        Auditor.Report r = Auditor.audit(store.manifest(runId), store.batches(runId));
        Map<String, Object> view = r.toView();
        String live = w.read(e -> e.stateDigest());
        view.put("liveDigest", live);
        view.put("liveMatchesReplay", live.equals(r.replayDigest()));
        view.put("outboxPending", s(store.outboxPending(runId)));
        store.audit(c.actor(), runId, "AUDIT", r.ok() ? "OK" : "FINDINGS");
        return view;
    }

    @GetMapping(path = "/runs/{runId}/export", produces = "application/x-ndjson")
    String export(HttpServletRequest req, @PathVariable String runId) {
        runs.get(runId);
        Auth.Caller c = auth.admin(req, runId);
        store.audit(c.actor(), runId, "EXPORT", "OK");
        return new Journal(store.manifest(runId), store.batches(runId)).toJsonLines();
    }

    // ------------------------------------------------------------------ helpers

    private Auth.Caller participant(HttpServletRequest req, String runId) {
        Auth.Caller c = auth.require(req, runId);
        if (c.admin()) throw ApiException.forbidden("orders are placed with a participant token, not the operator token");
        return c;
    }

    private void ownerOrAdmin(HttpServletRequest req, String runId, String accountId) {
        Auth.Caller c = auth.require(req, runId);
        if (!c.admin() && !accountId.equals(c.accountId())) throw ApiException.forbidden("not your account");
    }

    private static void requireOwnOrder(RunWriter w, String orderId, Auth.Caller c) {
        String owner = w.read(e -> {
            Order o = e.order(orderId);
            return o == null ? null : o.accountId();
        });
        if (owner != null && !owner.equals(c.accountId())) throw ApiException.forbidden("not your order");
    }

    private static void only(Map<String, Object> body, Set<String> allowed) {
        for (String k : body.keySet()) {
            if (!allowed.contains(k)) throw ApiException.badRequest("UNKNOWN_FIELD", "unknown field '" + k + "'");
        }
    }

    private static String key(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,80}")) {
            throw ApiException.badRequest("BAD_IDEMPOTENCY_KEY", "Idempotency-Key must be 1-80 of A-Z a-z 0-9 . _ : -");
        }
        return key;
    }

    private static long decimal(Map<String, Object> body, String field) {
        Object v = body.get(field);
        if (!(v instanceof String s) || !s.matches("0|[1-9][0-9]{0,17}")) {
            throw ApiException.badRequest("INVALID_NUMBER", field + " must be a whole number sent as a string, e.g. \"105\"");
        }
        return Long.parseLong(s);
    }

    private static String required(Map<String, Object> body, String field) {
        Object v = body.get(field);
        if (!(v instanceof String s) || s.isBlank() || s.length() > 64) {
            throw ApiException.badRequest("MISSING_FIELD", field + " is required");
        }
        return s;
    }

    private static String text(Map<String, Object> body, String field, String dflt) {
        Object v = body.get(field);
        if (v == null) {
            if (dflt == null) throw ApiException.badRequest("MISSING_FIELD", field + " is required");
            return dflt;
        }
        if (!(v instanceof String s) || s.length() > 64) throw ApiException.badRequest("INVALID_FIELD", field + " must be a string");
        return s;
    }

    private static Tif tif(Map<String, Object> body) {
        return body.get("tif") == null ? Tif.GTC : enumValue(Tif.class, body.get("tif"), "tif");
    }

    private static <E extends Enum<E>> E enumValue(Class<E> type, Object v, String field) {
        if (!(v instanceof String s)) throw ApiException.badRequest("MISSING_FIELD", field + " is required");
        try {
            return Enum.valueOf(type, s.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_FIELD", field + " is not valid");
        }
    }

    /** Manifest numbers must be decimal strings; reject JSON numbers before canonical parsing. */
    @SuppressWarnings("unchecked")
    private static Object stringsOnly(Object v) {
        if (v instanceof Number) throw new IllegalArgumentException("numbers in a manifest must be decimal strings");
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            ((Map<String, Object>) m).forEach((k, x) -> out.put(k, stringsOnly(x)));
            return out;
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            l.forEach(x -> out.add(stringsOnly(x)));
            return out;
        }
        return v;
    }

    private static String s(long v) {
        return Long.toString(v);
    }
}
