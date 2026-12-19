package io.ariovistas.tradeengine.walkthrough;

import io.ariovistas.tradeengine.audit.Auditor;
import io.ariovistas.tradeengine.audit.Journal;
import io.ariovistas.tradeengine.core.Json;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Scripted end-to-end walkthrough of the plan's worked example against a running exchange service.
 *
 * <pre>
 *   run     creates a fresh demo run and walks it: sell, buy, fill, cancel, retries, refusals, audit, export
 *   verify  after a restart, checks that the same run came back unchanged (head, balances, digest)
 * </pre>
 *
 * The state file holds the run id, head and digest only. Participant tokens are never written to disk.
 */
public final class Walkthrough {

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .proxy(HttpClient.Builder.NO_PROXY).build();
    private final String base;
    private final String admin;
    private final List<String> failures = new ArrayList<>();
    private int step;

    public Walkthrough(String base, String adminToken) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.admin = adminToken;
    }

    public record Res(int status, Map<String, Object> body, String raw) {
        public String s(String k) {
            Object v = body.get(k);
            return v == null ? null : String.valueOf(v);
        }
    }

    // ------------------------------------------------------------------ http

    public Res send(String method, String path, String token, String key, String json) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + "/api/v1" + path)).timeout(Duration.ofSeconds(60));
        if (token != null) b.header("Authorization", "Bearer " + token);
        if (key != null) b.header("Idempotency-Key", key);
        if (json != null) b.header("Content-Type", "application/json");
        b.method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
        try {
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            Map<String, Object> body = Map.of();
            String raw = r.body();
            String type = r.headers().firstValue("Content-Type").orElse("");
            if (raw != null && raw.startsWith("{") && type.startsWith("application/json")) body = Json.parseObject(raw);
            return new Res(r.statusCode(), body, raw);
        } catch (IOException e) {
            throw new IllegalStateException("cannot reach " + base + " (" + e.getMessage() + "). Is the service running?");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted");
        }
    }

    public Res get(String path, String token) { return send("GET", path, token, null, null); }

    public Res post(String path, String token, String key, String json) { return send("POST", path, token, key, json); }

    static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    // ------------------------------------------------------------------ reporting

    void title(String text) {
        step++;
        System.out.printf("%n%2d. %s%n", step, text);
    }

    void info(String text) { System.out.println("    " + text); }

    void check(boolean ok, String what) {
        System.out.println("    " + (ok ? "PASS " : "FAIL ") + what);
        if (!ok) failures.add(step + ". " + what);
    }

    void expect(Object actual, Object expected, String what) {
        boolean ok = Objects.equals(String.valueOf(actual), String.valueOf(expected));
        check(ok, what + (ok ? " = " + expected : " expected " + expected + " but got " + actual));
    }

    // ------------------------------------------------------------------ phase 1

    @SuppressWarnings("unchecked")
    public int run(String runId, Path stateFile, int labCommands) throws IOException {
        System.out.println("TradeEngine walkthrough (SIMULATION ONLY: synthetic accounts, no real orders) against " + base);

        title("Service health");
        Res h = get("/health", null);
        expect(h.status(), 200, "HTTP status");
        expect(h.s("status"), "UP", "status");

        title("Create run " + runId + " from the demo fixture (A has 1000 cash, B has 10 SIM-A)");
        Res c = post("/runs", admin, null, "{\"fixture\":\"demo\",\"runId\":\"" + runId + "\"}");
        expect(c.status(), 201, "HTTP status");
        if (c.status() != 201) return finish(stateFile, null);
        Map<String, Object> tokens = (Map<String, Object>) c.body().get("participantTokens");
        String a = (String) tokens.get("A");
        String b = (String) tokens.get("B");
        info("manifest hash " + c.s("manifestHash").substring(0, 16) + "..., participant tokens issued (kept in memory only)");
        Res noAuth = post("/runs", null, null, "{\"fixture\":\"demo\",\"runId\":\"x-" + runId + "\"}");
        expect(noAuth.status(), 401, "creating a run without the operator token is refused");

        title("Activate the run");
        Res act = post("/runs/" + runId + "/lifecycle", admin, "activate-1", "{\"action\":\"ACTIVATE\"}");
        expect(act.s("outcome"), "ACCEPTED", "outcome");
        String orders = "/runs/" + runId + "/orders";

        title("B sells 4 SIM-A at 100 (rests on the book)");
        Res sell = post(orders, b, "b-sell-1", order("B", "SELL", "100", "4", "GTC"));
        expect(sell.s("outcome"), "ACCEPTED", "outcome");
        expect(sell.s("status"), "OPEN", "order status");
        Map<String, Object> pb = portfolio(runId, b);
        expect(shares(pb, "available"), "6", "B SIM-A available");
        expect(shares(pb, "reserved"), "4", "B SIM-A reserved");

        title("A buys 6 SIM-A at 105: fills 4 at the resting price 100, 2 lots rest");
        Res buy = post(orders, a, "a-buy-1", order("A", "BUY", "105", "6", "GTC"));
        expect(buy.s("outcome"), "ACCEPTED", "outcome");
        expect(buy.s("filledLots"), "4", "filled lots");
        List<Object> fills = (List<Object>) buy.body().get("fills");
        Map<String, Object> f0 = (Map<String, Object>) fills.get(0);
        expect(f0.get("priceTicks"), "100", "trade price (resting order sets the price)");
        String aOrder = buy.s("orderId");
        Map<String, Object> pa = portfolio(runId, a);
        expect(pa.get("cashAvailable"), "390", "A cash available");
        expect(pa.get("cashReserved"), "210", "A cash reserved (2 lots x 105)");
        expect(shares(pa, "available"), "4", "A SIM-A shares");
        pb = portfolio(runId, b);
        expect(pb.get("cashAvailable"), "400", "B cash");
        Res book = get("/runs/" + runId + "/book/SIM-A", null);
        List<Object> bids = (List<Object>) book.body().get("bids");
        expect(bids.size(), 1, "bid levels");
        expect(((Map<String, Object>) bids.get(0)).get("priceTicks"), "105", "best bid");
        expect(((List<Object>) book.body().get("asks")).size(), 0, "ask levels");
        Res tape = get("/runs/" + runId + "/trades", null);
        String tapeRaw = tape.raw();
        check(!tapeRaw.contains("\"accountId\"") && !tapeRaw.contains("\"buyer"), "public trade tape shows no account ids");

        title("A cancels the resting 2 lots: reservation released");
        Res cancel = post(orders + "/" + aOrder + "/cancel", a, "a-cancel-1", null);
        expect(cancel.s("status"), "CANCELED", "order status");
        expect(cancel.s("canceledLots"), "2", "canceled lots");
        pa = portfolio(runId, a);
        expect(pa.get("cashAvailable"), "600", "A cash available");
        expect(pa.get("cashReserved"), "0", "A cash reserved");

        title("Retry the cancel with the same idempotency key (as after a lost response)");
        Res again = post(orders + "/" + aOrder + "/cancel", a, "a-cancel-1", null);
        expect(again.s("seq"), cancel.s("seq"), "same receipt sequence");
        expect(again.s("replayed"), "true", "served from the saved receipt");
        pa = portfolio(runId, a);
        expect(pa.get("cashAvailable"), "600", "A cash unchanged (no second release)");
        Res lookup = get("/runs/" + runId + "/receipts/a-cancel-1", a);
        expect(lookup.s("seq"), cancel.s("seq"), "receipt lookup by key");

        title("Refusals that must not change anything");
        Res reuse = post(orders, a, "a-buy-1", order("A", "BUY", "105", "7", "GTC"));
        expect(reuse.status(), 409, "same key with a different body is refused");
        expect(reuse.s("code"), "KEY_REUSED", "error code");
        Res cross = post(orders + "/" + aOrder + "/cancel", b, "b-cancel-a", null);
        expect(cross.status(), 403, "B cannot cancel A's order");
        Res cross2 = get("/runs/" + runId + "/accounts/A/portfolio", b);
        expect(cross2.status(), 403, "B cannot read A's portfolio");
        Res numeric = post(orders, a, "a-bad-number",
                "{\"accountId\":\"A\",\"symbol\":\"SIM-A\",\"side\":\"BUY\",\"limitTicks\":105,\"lots\":\"1\",\"tif\":\"GTC\"}");
        expect(numeric.status(), 400, "JSON number for a decimal field is refused (decimals travel as strings)");
        Res unknown = post(orders, a, "a-bad-field",
                "{\"accountId\":\"A\",\"symbol\":\"SIM-A\",\"side\":\"BUY\",\"limitTicks\":\"105\",\"lots\":\"1\",\"tif\":\"GTC\",\"leverage\":\"10\"}");
        expect(unknown.status(), 400, "unknown field is refused");
        Res broke = post(orders, a, "a-too-big", order("A", "BUY", "1000", "1", "GTC"));
        expect(broke.s("reason"), "INSUFFICIENT_CASH", "order beyond available cash is rejected and journaled");
        Res head = get("/runs/" + runId, null);
        info("run head is now seq " + head.s("headSeq"));

        title("Operator audit: hash chain, conservation, reservations and full re-execution");
        Res audit = get("/runs/" + runId + "/audit", admin);
        expect(audit.s("ok"), "true", "audit ok");
        Map<String, Object> totals = (Map<String, Object>) audit.body().get("totals");
        Map<String, Object> genesis = (Map<String, Object>) audit.body().get("genesisTotals");
        info("totals " + totals + " (genesis " + genesis + ")");
        check(totals.equals(genesis), "cash and share totals equal genesis");
        expect(audit.s("liveMatchesReplay"), "true", "live state digest equals replay digest");
        String digest = audit.s("replayDigest");

        title("Export the journal and audit it offline with the same independent checker");
        Res export = get("/runs/" + runId + "/export", admin);
        expect(export.status(), 200, "export status");
        Auditor.Report offline = Auditor.audit(Journal.parse(export.raw()));
        check(offline.ok(), "offline audit ok " + (offline.ok() ? "" : offline.findings()));
        expect(offline.replayDigest(), digest, "offline replay digest");

        String labRun = null;
        if (labCommands > 0) {
            labRun = "lab-" + runId;
            title("Seeded lab workload: " + labCommands + " generated commands on " + labRun);
            Res lc = post("/runs", admin, null, "{\"fixture\":\"lab\",\"runId\":\"" + labRun + "\"}");
            expect(lc.status(), 201, "lab run created");
            post("/runs/" + labRun + "/lifecycle", admin, "activate-1", "{\"action\":\"ACTIVATE\"}");
            Res sc = post("/runs/" + labRun + "/scenarios", admin, null,
                    "{\"profile\":\"mixed\",\"seed\":\"7\",\"commands\":\"" + labCommands + "\"}");
            expect(sc.status(), 200, "scenario status");
            info("accepted " + sc.s("accepted") + ", rejected " + sc.s("rejected") + ", in " + sc.s("elapsedMs")
                    + " ms (" + sc.s("durableCommandsPerSecond") + " durable commands/s on this machine, not a benchmark)");
            Res la = get("/runs/" + labRun + "/audit", admin);
            expect(la.s("ok"), "true", "lab audit ok");
            expect(la.s("liveMatchesReplay"), "true", "lab live digest equals replay digest");
        }

        Map<String, Object> state = new LinkedHashMap<>();
        state.put("runId", runId);
        state.put("headSeq", head.s("headSeq"));
        state.put("digest", digest);
        state.put("aCash", "600");
        if (labRun != null) {
            state.put("labRunId", labRun);
            state.put("labHeadSeq", get("/runs/" + labRun, null).s("headSeq"));
            state.put("labDigest", get("/runs/" + labRun + "/audit", admin).s("replayDigest"));
        }
        return finish(stateFile, state);
    }

    // ------------------------------------------------------------------ phase 2

    public int verify(Path stateFile) throws IOException {
        Map<String, Object> st = Json.parseObject(Files.readString(stateFile));
        String runId = (String) st.get("runId");
        System.out.println("TradeEngine restart check (SIMULATION ONLY) for run " + runId + " against " + base);

        title("Service came back and recovered from the journal");
        Res h = get("/health", null);
        expect(h.s("status"), "UP", "status");
        Res run = get("/runs/" + runId, null);
        expect(run.s("headSeq"), st.get("headSeq"), "head sequence");
        check(run.body().get("hold") == null, "run is not held");

        title("Balances and book survived the restart");
        Res p = get("/runs/" + runId + "/accounts/A/portfolio", admin);
        expect(p.s("cashAvailable"), st.get("aCash"), "A cash available");
        expect(p.s("cashReserved"), "0", "A cash reserved");
        Res book = get("/runs/" + runId + "/book/SIM-A", null);
        expect(((List<?>) book.body().get("bids")).size(), 0, "no resting bids");

        title("Audit after restart");
        Res audit = get("/runs/" + runId + "/audit", admin);
        expect(audit.s("ok"), "true", "audit ok");
        expect(audit.s("replayDigest"), st.get("digest"), "replay digest unchanged");
        expect(audit.s("liveMatchesReplay"), "true", "recovered live state equals replay");
        if (st.get("labRunId") instanceof String lab) {
            Res lr = get("/runs/" + lab, null);
            expect(lr.s("headSeq"), st.get("labHeadSeq"), "lab head sequence");
            Res la = get("/runs/" + lab + "/audit", admin);
            expect(la.s("replayDigest"), st.get("labDigest"), "lab replay digest unchanged");
        }
        return finish(null, null);
    }

    // ------------------------------------------------------------------ try it in the browser

    /** Creates an active demo run with one resting ask and prints both participant tokens for the browser terminal. */
    @SuppressWarnings("unchecked")
    public int tryIt(String runId) {
        Res c = post("/runs", admin, null, "{\"fixture\":\"demo\",\"runId\":\"" + runId + "\"}");
        if (c.status() != 201) {
            System.out.println("Could not create run " + runId + ": " + c.raw());
            return 1;
        }
        Map<String, Object> tokens = (Map<String, Object>) c.body().get("participantTokens");
        post("/runs/" + runId + "/lifecycle", admin, "activate-1", "{\"action\":\"ACTIVATE\"}");
        post("/runs/" + runId + "/orders", (String) tokens.get("B"), "b-sell-1", order("B", "SELL", "100", "4", "GTC"));
        System.out.println("Run " + runId + " is active (SIMULATION ONLY). B is offering 4 SIM-A at 100.");
        System.out.println("Open " + base + "/ , pick run " + runId + ", and paste a participant token:");
        System.out.println("  A (1000 cash):  " + tokens.get("A"));
        System.out.println("  B (10 SIM-A):   " + tokens.get("B"));
        System.out.println("These tokens are printed once for this local demo and are not saved anywhere.");
        return 0;
    }

    // ------------------------------------------------------------------ helpers

    public static String order(String account, String side, String limit, String lots, String tif) {
        return "{\"accountId\":\"" + account + "\",\"symbol\":\"SIM-A\",\"side\":\"" + side + "\",\"limitTicks\":\"" + limit
                + "\",\"lots\":\"" + lots + "\",\"tif\":\"" + tif + "\"}";
    }

    Map<String, Object> portfolio(String runId, String token) {
        String who = get("/runs/" + runId + "/whoami", token).s("accountId");
        return get("/runs/" + runId + "/accounts/" + enc(who) + "/portfolio", token).body();
    }

    @SuppressWarnings("unchecked")
    static Object shares(Map<String, Object> p, String bucket) {
        return ((Map<String, Object>) ((Map<String, Object>) p.get("shares")).get("SIM-A")).get(bucket);
    }

    int finish(Path stateFile, Map<String, Object> state) throws IOException {
        if (stateFile != null && state != null && failures.isEmpty()) {
            if (stateFile.getParent() != null) Files.createDirectories(stateFile.getParent());
            Files.writeString(stateFile, io.ariovistas.tradeengine.core.Canon.json(state) + "\n");
            System.out.println("\nSaved run id, head and digest to " + stateFile + " (no tokens).");
        }
        if (failures.isEmpty()) {
            System.out.println("\nWALKTHROUGH PASSED (" + step + " steps)");
            return 0;
        }
        System.out.println("\nWALKTHROUGH FAILED:");
        failures.forEach(f -> System.out.println("  " + f));
        return 1;
    }

    public List<String> failures() { return failures; }

    // ------------------------------------------------------------------ main

    public static void main(String[] args) throws Exception {
        String mode = "run";
        String base = "http://127.0.0.1:8074";
        String token = System.getenv("TRADEENGINE_ADMIN_TOKEN");
        String runId = "demo-" + Long.toString(System.currentTimeMillis(), 36);
        Path state = Path.of("data", "walkthrough-state.json");
        int lab = 0;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "run", "verify", "try" -> mode = args[i];
                case "--base" -> base = args[++i];
                case "--admin-token-file" -> token = Files.readString(Path.of(args[++i])).trim();
                case "--run-id" -> runId = args[++i];
                case "--state" -> state = Path.of(args[++i]);
                case "--lab" -> lab = Integer.parseInt(args[++i]);
                case "-h", "--help" -> {
                    System.out.println("usage: walkthrough [run|verify|try] [--base URL] [--admin-token-file FILE]"
                            + " [--run-id ID] [--state FILE] [--lab COMMANDS]\n"
                            + "The operator token comes from TRADEENGINE_ADMIN_TOKEN or --admin-token-file.");
                    return;
                }
                default -> {
                    System.err.println("unknown argument " + args[i] + " (try --help)");
                    System.exit(2);
                }
            }
        }
        if (token == null || token.isBlank()) {
            Path def = Path.of("data", "admin.token");
            if (Files.exists(def)) token = Files.readString(def).trim();
        }
        if (token == null || token.isBlank()) {
            System.err.println("No operator token. Set TRADEENGINE_ADMIN_TOKEN or pass --admin-token-file data/admin.token.");
            System.exit(2);
        }
        Walkthrough w = new Walkthrough(base, token);
        int code;
        try {
            code = switch (mode) {
                case "verify" -> w.verify(state);
                case "try" -> w.tryIt(runId.replaceFirst("^demo-", "try-"));
                default -> w.run(runId, state, lab);
            };
        } catch (IllegalStateException e) {
            System.err.println("\n" + e.getMessage());
            code = 1;
        }
        System.exit(code);
    }
}
