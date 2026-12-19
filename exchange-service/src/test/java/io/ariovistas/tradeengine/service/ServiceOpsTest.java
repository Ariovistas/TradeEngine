package io.ariovistas.tradeengine.service;

import io.ariovistas.tradeengine.audit.EvidenceBundle;
import io.ariovistas.tradeengine.audit.Journal;
import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Command;
import io.ariovistas.tradeengine.core.Engine;
import io.ariovistas.tradeengine.core.Fixtures;
import io.ariovistas.tradeengine.core.Json;
import io.ariovistas.tradeengine.core.Manifest;
import io.ariovistas.tradeengine.market.MarketDataClient;
import io.ariovistas.tradeengine.scenario.ScenarioGenerator;
import io.ariovistas.tradeengine.walkthrough.Walkthrough;
import io.ariovistas.tradeengine.walkthrough.Walkthrough.Res;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 1.0 operations against the real service: snapshots and recovery, the outbox relay and read
 * model, the market-data WebSocket, trade explanations, evidence bundles, journal import, token
 * rotation, security headers and metrics. Synthetic data only.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
class ServiceOpsTest {

    static final int PORT = ExchangeServiceTest.freePort();
    static final String BASE = "http://127.0.0.1:" + PORT;
    static final String ADMIN = "test-operator-token-ops-0123456789";
    static final String DATA = ExchangeServiceTest.tempDir();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("server.port", () -> PORT);
        r.add("tradeengine.admin-token", () -> ADMIN);
        r.add("tradeengine.data-dir", () -> DATA);
        r.add("tradeengine.snapshot.every", () -> "0");
        r.add("tradeengine.outbox.file-sink", () -> "true");
        r.add("spring.datasource.url", () -> "jdbc:h2:mem:tradeengine-ops;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;"
                + "DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
    }

    @Autowired Store store;
    @Autowired OutboxRelay relay;

    final Walkthrough http = new Walkthrough(BASE, ADMIN);
    final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    static int n;

    @SuppressWarnings("unchecked")
    String[] demoRun() {
        String runId = "ops-" + (++n) + "-" + Long.toString(System.nanoTime(), 36);
        Res c = http.post("/runs", ADMIN, null, "{\"fixture\":\"demo\",\"runId\":\"" + runId + "\"}");
        assertEquals(201, c.status(), c.raw());
        Map<String, Object> t = (Map<String, Object>) c.body().get("participantTokens");
        http.post("/runs/" + runId + "/lifecycle", ADMIN, "act", "{\"action\":\"ACTIVATE\"}");
        return new String[] {runId, (String) t.get("A"), (String) t.get("B")};
    }

    String labRun(String profile, int commands) {
        String runId = "opslab-" + (++n) + "-" + Long.toString(System.nanoTime(), 36);
        assertEquals(201, http.post("/runs", ADMIN, null, "{\"fixture\":\"lab\",\"runId\":\"" + runId + "\"}").status());
        http.post("/runs/" + runId + "/lifecycle", ADMIN, "act", "{\"action\":\"ACTIVATE\"}");
        Res sc = http.post("/runs/" + runId + "/scenarios", ADMIN, null,
                "{\"profile\":\"" + profile + "\",\"seed\":\"3\",\"commands\":\"" + commands + "\"}");
        assertEquals(200, sc.status(), sc.raw());
        return runId;
    }

    void workedExample(String[] r) {
        assertEquals("ACCEPTED", http.post("/runs/" + r[0] + "/orders", r[2], "s1", Walkthrough.order("B", "SELL", "100", "4", "GTC")).s("outcome"));
        assertEquals("ACCEPTED", http.post("/runs/" + r[0] + "/orders", r[1], "b1", Walkthrough.order("A", "BUY", "105", "6", "GTC")).s("outcome"));
    }

    static void eventually(BooleanSupplier ok, String what) {
        long end = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < end) {
            if (ok.getAsBoolean()) return;
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        fail("timed out waiting for " + what);
    }

    HttpResponse<byte[]> raw(String method, String path, String token, String type, byte[] body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(BASE + path)).timeout(Duration.ofSeconds(60));
        if (token != null) b.header("Authorization", "Bearer " + token);
        if (type != null) b.header("Content-Type", type);
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    // ------------------------------------------------------------------ snapshots and recovery

    @Test
    void recoveryStartsFromTheNewestSnapshotAndReplaysOnlyTheTail() {
        String runId = labRun("mixed", 300);
        Res snap = http.post("/runs/" + runId + "/snapshots", ADMIN, null, null);
        assertEquals(200, snap.status(), snap.raw());
        assertEquals("301", snap.s("seq"));
        http.post("/runs/" + runId + "/scenarios", ADMIN, null, "{\"profile\":\"crossing\",\"seed\":\"9\",\"commands\":\"120\"}");
        String before = http.get("/runs/" + runId + "/audit", ADMIN).s("liveDigest");
        Res rec = http.post("/runs/" + runId + "/recover", ADMIN, null, null);
        assertEquals(200, rec.status(), rec.raw());
        assertEquals("301", rec.s("fromSeq"));
        assertEquals("120", rec.s("replayed"));
        assertNull(rec.s("hold"));
        Res audit = http.get("/runs/" + runId + "/audit", ADMIN);
        assertEquals(before, audit.s("liveDigest"));
        assertEquals("true", audit.s("liveMatchesReplay"));
        assertEquals("301", http.get("/runs/" + runId + "/recovery", ADMIN).s("fromSeq"));
    }

    @Test
    void aCorruptSnapshotIsSkippedAndRecoveryFallsBackToGenesis() {
        String runId = labRun("passive", 150);
        assertEquals(200, http.post("/runs/" + runId + "/snapshots", ADMIN, null, null).status());
        assertEquals(1, store.corruptSnapshot(runId, 151));
        Res rec = http.post("/runs/" + runId + "/recover", ADMIN, null, null);
        assertEquals("0", rec.s("fromSeq"));
        assertEquals("151", rec.s("replayed"));
        assertTrue(rec.raw().contains("checksum"), rec.raw());
        assertEquals("true", http.get("/runs/" + runId + "/audit", ADMIN).s("liveMatchesReplay"));
    }

    @Test
    void snapshotsAreListedForTheOperatorOnly() {
        String[] r = demoRun();
        workedExample(r);
        http.post("/runs/" + r[0] + "/snapshots", ADMIN, null, null);
        Res list = http.get("/runs/" + r[0] + "/snapshots", ADMIN);
        assertTrue(list.raw().contains("\"seq\":\"3\""), list.raw());
        assertEquals(403, http.get("/runs/" + r[0] + "/snapshots", r[1]).status());
        assertEquals(401, http.post("/runs/" + r[0] + "/snapshots", null, null, null).status());
    }

    // ------------------------------------------------------------------ outbox and read model

    @Test
    void theRelayDrainsTheOutboxAndTheReadModelCatchesUp() {
        String[] r = demoRun();
        workedExample(r);
        eventually(() -> store.outboxPending(r[0]) == 0, "outbox drained");
        Res m = http.get("/runs/" + r[0] + "/market/SIM-A", null);
        assertEquals("0", m.s("lagSeq"));
        assertEquals("false", m.s("stale"));
        Res book = http.get("/runs/" + r[0] + "/book/SIM-A", null);
        assertEquals(book.body().get("bids"), m.body().get("bids"));
        assertEquals(book.body().get("asks"), m.body().get("asks"));
        Res p = http.get("/runs/" + r[0] + "/projection", ADMIN);
        assertTrue(p.raw().contains("market-view"), p.raw());
    }

    @Test
    void pausingTheRelayMakesTheReadModelLagUntilResumed() {
        String[] r = demoRun();
        eventually(() -> store.outboxPending(r[0]) == 0, "activation relayed");
        assertEquals(200, http.post("/ops/relay/pause", ADMIN, null, null).status());
        try {
            workedExample(r);
            Res m = http.get("/runs/" + r[0] + "/market/SIM-A", null);
            assertEquals("2", m.s("lagSeq"));
            assertEquals("true", m.s("stale"));
        } finally {
            http.post("/ops/relay/resume", ADMIN, null, null);
        }
        eventually(() -> "0".equals(http.get("/runs/" + r[0] + "/market/SIM-A", null).s("lagSeq")), "read model caught up");
        assertEquals(400, http.post("/ops/relay/explode", ADMIN, null, null).status());
    }

    @Test
    void theFileSinkReceivesEveryBatchInOrder() throws IOException {
        String[] r = demoRun();
        workedExample(r);
        eventually(() -> store.outboxPending(r[0]) == 0, "outbox drained");
        java.nio.file.Path f = java.nio.file.Path.of(dataDir(), "outbox", r[0] + ".ndjson");
        List<String> lines = java.nio.file.Files.readAllLines(f);
        assertEquals(3, lines.size());
        for (int i = 0; i < lines.size(); i++) assertEquals(i + 1, Batch.fromCanon(Json.parseObject(lines.get(i))).seq());
    }

    String dataDir() {
        return DATA;
    }

    @Test
    void projectionRebuildIsOperatorOnly() {
        String[] r = demoRun();
        assertEquals(403, http.post("/runs/" + r[0] + "/projection/rebuild", r[1], null, null).status());
        Res ok = http.post("/runs/" + r[0] + "/projection/rebuild", ADMIN, null, null);
        assertEquals(200, ok.status());
        assertEquals("1", ok.s("seq"));
    }

    // ------------------------------------------------------------------ WebSocket

    static final class Listener implements WebSocket.Listener {
        final LinkedBlockingQueue<String> messages = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        private final StringBuilder part = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            part.append(data);
            if (last) {
                messages.add(part.toString());
                part.setLength(0);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            closed.complete(code);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            closed.complete(-1);
        }

        Map<String, Object> next() throws InterruptedException {
            String m = messages.poll(10, TimeUnit.SECONDS);
            assertNotNull(m, "no message");
            return Json.parseObject(m);
        }
    }

    WebSocket connect(String query, Listener l, String origin) {
        WebSocket.Builder b = client.newWebSocketBuilder();
        if (origin != null) b.header("Origin", origin);
        return b.buildAsync(URI.create("ws://127.0.0.1:" + PORT + "/ws/market?" + query), l).join();
    }

    @Test
    void webSocketSendsASnapshotThenContiguousDeltasThatRebuildTheBook() throws Exception {
        String runId = labRun("passive", 50);
        eventually(() -> store.outboxPending(runId) == 0, "relayed");
        Listener l = new Listener();
        WebSocket ws = connect("runId=" + runId + "&symbol=SIM-A", l, "http://127.0.0.1:8074");
        try {
            MarketDataClient c = new MarketDataClient();
            Map<String, Object> snap = l.next();
            assertEquals("snapshot", snap.get("type"));
            c.onSnapshot(snap);
            assertEquals("51", snap.get("seq"));
            http.post("/runs/" + runId + "/scenarios", ADMIN, null, "{\"profile\":\"crossing\",\"seed\":\"4\",\"commands\":\"80\"}");
            for (int i = 0; i < 80; i++) {
                Map<String, Object> d = l.next();
                assertEquals("delta", d.get("type"));
                assertEquals(MarketDataClient.Outcome.APPLIED, c.onDelta(d), "delta " + d.get("fromSeq"));
            }
            assertEquals(131, c.cursor());
            Res book = http.get("/runs/" + runId + "/book/SIM-A?levels=50", null);
            assertEquals(book.body().get("bids"), c.bids());
            assertEquals(book.body().get("asks"), c.asks());
            ws.sendText("resync", true).join();
            assertEquals("snapshot", l.next().get("type"));
        } finally {
            ws.abort();
        }
    }

    @Test
    void webSocketRefusesUnknownRunsAndForeignOrigins() throws Exception {
        Listener l = new Listener();
        WebSocket ws = connect("runId=no-such-run&symbol=SIM-A", l, null);
        assertEquals(4004, l.closed.get(10, TimeUnit.SECONDS));
        ws.abort();
        String[] r = demoRun();
        Listener l2 = new Listener();
        WebSocket ws2 = connect("runId=" + r[0] + "&symbol=NOPE", l2, null);
        assertEquals(4004, l2.closed.get(10, TimeUnit.SECONDS));
        ws2.abort();
        CompletableFuture<WebSocket> bad = client.newWebSocketBuilder().header("Origin", "https://evil.example")
                .buildAsync(URI.create("ws://127.0.0.1:" + PORT + "/ws/market?runId=" + r[0] + "&symbol=SIM-A"), new Listener());
        assertThrows(Exception.class, bad::join, "a foreign browser origin is refused at the handshake");
    }

    // ------------------------------------------------------------------ explain, journal, evidence

    @Test
    void explainShowsWhyTheTradePriceIsTheRestingPrice() {
        String[] r = demoRun();
        workedExample(r);
        String tradeId = (String) ((Map<?, ?>) ((List<?>) http.get("/runs/" + r[0] + "/trades", null).body().get("trades")).get(0)).get("tradeId");
        Res ex = http.get("/runs/" + r[0] + "/trades/" + tradeId + "/explain", null);
        assertEquals(200, ex.status(), ex.raw());
        assertEquals("100", ex.s("priceTicks"));
        assertEquals("5", ex.s("priceImprovementTicks"));
        assertEquals("20", ex.s("priceImprovementMinor"));
        assertTrue(ex.s("explanation").contains("resting order's price"));
        assertFalse(ex.raw().contains("\"accountId\""), "public view carries no account ids");
        assertEquals(404, http.get("/runs/" + r[0] + "/trades/nope/explain", null).status());
    }

    @Test
    void journalTimelineChainsHashesAndIsOperatorOnly() {
        String[] r = demoRun();
        workedExample(r);
        Res j = http.get("/runs/" + r[0] + "/journal?afterSeq=0&limit=10", ADMIN);
        List<?> batches = (List<?>) j.body().get("batches");
        assertEquals(3, batches.size());
        for (int i = 1; i < batches.size(); i++) {
            assertEquals(((Map<?, ?>) batches.get(i - 1)).get("hash"), ((Map<?, ?>) batches.get(i)).get("prevHash"));
        }
        assertEquals("3", j.s("nextAfterSeq"));
        assertEquals(403, http.get("/runs/" + r[0] + "/journal", r[1]).status());
        assertEquals("0", String.valueOf(((List<?>) http.get("/runs/" + r[0] + "/journal?afterSeq=3", ADMIN).body().get("batches")).size()));
    }

    @Test
    void evidenceBundleDownloadsAndVerifiesAndTamperingIsCaught() throws Exception {
        String[] r = demoRun();
        workedExample(r);
        HttpResponse<byte[]> z = raw("GET", "/api/v1/runs/" + r[0] + "/evidence", ADMIN, null, null);
        assertEquals(200, z.statusCode());
        assertTrue(z.headers().firstValue("Content-Disposition").orElse("").contains(r[0] + "-evidence.zip"));
        EvidenceBundle.Verification v = EvidenceBundle.verify(z.body());
        assertTrue(v.ok(), v.findings().toString());
        assertEquals("3", v.headSeq());
        HttpResponse<byte[]> check = raw("POST", "/api/v1/evidence/verify", ADMIN, "application/zip", z.body());
        assertTrue(new String(check.body()).contains("\"ok\":true"), new String(check.body()));
        byte[] broken = z.body().clone();
        broken[broken.length / 2] ^= 0x5a;
        HttpResponse<byte[]> bad = raw("POST", "/api/v1/evidence/verify", ADMIN, "application/zip", broken);
        assertTrue(new String(bad.body()).contains("\"ok\":false"), new String(bad.body()));
        assertEquals(403, raw("GET", "/api/v1/runs/" + r[0] + "/evidence", r[1], null, null).statusCode());
    }

    // ------------------------------------------------------------------ import

    static Journal offlineJournal(String runId, int commands) {
        Manifest m = Fixtures.lab(runId);
        Engine e = new Engine(m);
        List<Batch> bs = new ArrayList<>();
        for (Command c : ScenarioGenerator.generate(m, ScenarioGenerator.Profile.MIXED, 12, commands, true, 0).commands()) bs.add(e.apply(c));
        return new Journal(m, bs);
    }

    @Test
    @SuppressWarnings("unchecked")
    void anOfflineJournalImportsWithTheSameHashesAndFreshTokens() throws Exception {
        String runId = "imp-" + Long.toString(System.nanoTime(), 36);
        Journal j = offlineJournal(runId, 250);
        HttpResponse<byte[]> res = raw("POST", "/api/v1/runs/import", ADMIN, "application/x-ndjson", j.toJsonLines().getBytes());
        assertEquals(201, res.statusCode(), new String(res.body()));
        Map<String, Object> body = Json.parseObject(new String(res.body()));
        assertEquals("251", body.get("headSeq"));
        Res audit = http.get("/runs/" + runId + "/audit", ADMIN);
        assertEquals("true", audit.s("ok"));
        assertEquals(j.batches().get(j.batches().size() - 1).hash(), audit.s("lastHash"));
        String tokenP01 = (String) ((Map<String, Object>) body.get("participantTokens")).get("P01");
        Res order = http.post("/runs/" + runId + "/orders", tokenP01, "after-import",
                "{\"accountId\":\"P01\",\"symbol\":\"SIM-A\",\"side\":\"BUY\",\"limitTicks\":\"90\",\"lots\":\"1\",\"tif\":\"GTC\"}");
        assertEquals("252", order.s("seq"), order.raw());
        HttpResponse<byte[]> again = raw("POST", "/api/v1/runs/import", ADMIN, "application/x-ndjson", j.toJsonLines().getBytes());
        assertEquals(409, again.statusCode());
    }

    @Test
    void aTamperedJournalIsRefusedOnImport() throws Exception {
        String runId = "impbad-" + Long.toString(System.nanoTime(), 36);
        String text = offlineJournal(runId, 60).toJsonLines();
        String tampered = text.replaceFirst("\"lots\":\"(\\d+)\"", "\"lots\":\"999\"");
        assertNotEquals(text, tampered);
        HttpResponse<byte[]> res = raw("POST", "/api/v1/runs/import", ADMIN, "application/x-ndjson", tampered.getBytes());
        assertEquals(400, res.statusCode(), new String(res.body()));
        assertEquals(404, http.get("/runs/" + runId, null).status(), "nothing was written");
        assertEquals(400, raw("POST", "/api/v1/runs/import", ADMIN, "application/x-ndjson", "hello".getBytes()).statusCode());
        assertEquals(401, raw("POST", "/api/v1/runs/import", "not-a-real-token", "application/x-ndjson", text.getBytes()).statusCode());
    }

    // ------------------------------------------------------------------ tokens

    @Test
    void rotatingATokenRetiresTheOldOneAndRevokingStopsIt() {
        String[] r = demoRun();
        Res rot = http.post("/runs/" + r[0] + "/participants/A/rotate", ADMIN, null, null);
        assertEquals(200, rot.status(), rot.raw());
        String fresh = rot.s("token");
        assertNotEquals(r[1], fresh);
        assertEquals(401, http.get("/runs/" + r[0] + "/accounts/A/portfolio", r[1]).status(), "old token retired");
        assertEquals(200, http.get("/runs/" + r[0] + "/accounts/A/portfolio", fresh).status());
        assertEquals(200, http.post("/runs/" + r[0] + "/participants/B/revoke", ADMIN, null, null).status());
        assertEquals(401, http.get("/runs/" + r[0] + "/accounts/B/portfolio", r[2]).status());
        assertTrue(http.get("/runs/" + r[0] + "/participants", ADMIN).raw().contains("\"revoked\":true"));
        assertEquals(404, http.post("/runs/" + r[0] + "/participants/ZZ/rotate", ADMIN, null, null).status());
        assertEquals(403, http.post("/runs/" + r[0] + "/participants/B/rotate", fresh, null, null).status());
    }

    // ------------------------------------------------------------------ headers, metrics, ops

    @Test
    void securityHeadersAreOnEveryResponse() throws Exception {
        for (String path : List.of("/", "/api/v1/health", "/api/v1/runs/nope")) {
            HttpResponse<byte[]> r = raw("GET", path, null, null, null);
            assertTrue(r.headers().firstValue("Content-Security-Policy").orElse("").contains("frame-ancestors 'none'"), path);
            assertEquals("nosniff", r.headers().firstValue("X-Content-Type-Options").orElse(""), path);
            assertEquals("DENY", r.headers().firstValue("X-Frame-Options").orElse(""), path);
            assertEquals("no-referrer", r.headers().firstValue("Referrer-Policy").orElse(""), path);
        }
    }

    @Test
    void prometheusExposesTheEngineMetrics() throws Exception {
        String[] r = demoRun();
        workedExample(r);
        eventually(() -> store.outboxPending(r[0]) == 0, "relayed");
        String text = new String(raw("GET", "/actuator/prometheus", null, null, null).body());
        assertTrue(text.contains("tradeengine_commands_committed_total{"), "committed counter");
        assertTrue(text.contains("tradeengine_commit_seconds_bucket"), "commit histogram");
        assertTrue(text.contains("tradeengine_outbox_pending"), "outbox gauge");
        assertTrue(text.contains("tradeengine_outbox_relayed_total"), "relay counter");
        assertFalse(text.contains(r[0]), "no run ids in metric labels");
        assertEquals(200, raw("GET", "/actuator/health", null, null, null).statusCode());
    }

    @Test
    void opsOverviewIsOperatorOnlyAndListsRuns() {
        String[] r = demoRun();
        Res o = http.get("/ops/overview", ADMIN);
        assertEquals(200, o.status());
        assertTrue(o.raw().contains(r[0]));
        assertEquals("true", o.s("simulationOnly"));
        assertEquals(401, http.get("/ops/overview", r[1]).status(), "participant tokens are not operator tokens");
        assertEquals(401, http.get("/ops/overview", null).status());
    }

    @Test
    void scenarioProfilesIncludeTheNewOnes() {
        Res p = http.send("GET", "/scenario-profiles", null, null, null);
        for (String name : List.of("passive", "crossing", "cancel-heavy", "mixed", "burst", "hotspot")) {
            assertTrue(p.raw().contains("\"" + name + "\""), name);
        }
        String runId = labRun("burst", 200);
        assertEquals("true", http.get("/runs/" + runId + "/audit", ADMIN).s("ok"));
    }
}
