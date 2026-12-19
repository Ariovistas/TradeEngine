package io.ariovistas.tradeengine.service;

import io.ariovistas.tradeengine.walkthrough.Walkthrough;
import io.ariovistas.tradeengine.walkthrough.Walkthrough.Res;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the real exchange service (in-memory database) on a free port and drives it over HTTP.
 * Synthetic accounts and instruments only.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
class ExchangeServiceTest {

    static final int PORT = freePort();
    static final String BASE = "http://127.0.0.1:" + PORT;
    static final String ADMIN = "test-operator-token-0123456789";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws IOException {
        r.add("server.port", () -> PORT);
        r.add("tradeengine.admin-token", () -> ADMIN);
        r.add("tradeengine.data-dir", () -> tempDir());
        r.add("spring.datasource.url", () -> "jdbc:h2:mem:tradeengine-it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;"
                + "DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
    }

    @Autowired Failpoints failpoints;
    @Autowired RunRegistry registry;
    @Autowired JdbcTemplate jdbc;

    final Walkthrough http = new Walkthrough(BASE, ADMIN);
    static int runs;

    @AfterEach
    void clearFailpoints() {
        failpoints.clear();
    }

    /** Creates and activates a fresh demo run; returns {runId, tokenA, tokenB}. */
    @SuppressWarnings("unchecked")
    String[] demoRun() {
        String runId = "t-" + (++runs) + "-" + Long.toString(System.nanoTime(), 36);
        Res c = http.post("/runs", ADMIN, null, "{\"fixture\":\"demo\",\"runId\":\"" + runId + "\"}");
        assertEquals(201, c.status(), c.raw());
        Map<String, Object> t = (Map<String, Object>) c.body().get("participantTokens");
        assertEquals("ACCEPTED", http.post("/runs/" + runId + "/lifecycle", ADMIN, "act", "{\"action\":\"ACTIVATE\"}").s("outcome"));
        return new String[] {runId, (String) t.get("A"), (String) t.get("B")};
    }

    Res portfolio(String runId, String account) {
        return http.get("/runs/" + runId + "/accounts/" + account + "/portfolio", ADMIN);
    }

    @Test
    void theWholeWalkthroughPassesEndToEnd() throws IOException {
        assertEquals(0, http.run("walk-" + Long.toString(System.nanoTime(), 36), null, 300), "walkthrough failures");
    }

    @Test
    void aCrashBeforeCommitLeavesNothingBehindAndTheRetryAppliesOnce() {
        String[] r = demoRun();
        failpoints.beforeCommit = () -> { throw new IllegalStateException("injected crash before commit"); };
        Res first = http.post("/runs/" + r[0] + "/orders", r[1], "k-buy", Walkthrough.order("A", "BUY", "100", "3", "GTC"));
        assertEquals(503, first.status());
        assertEquals("COMMIT_UNCONFIRMED", first.s("code"));
        assertNotNull(first.s("receiptLookup"));
        assertEquals(404, http.get("/runs/" + r[0] + "/receipts/k-buy", r[1]).status(), "nothing was committed");
        assertEquals("1000", portfolio(r[0], "A").s("cashAvailable"), "memory was rebuilt from the journal");

        failpoints.clear();
        Res retry = http.post("/runs/" + r[0] + "/orders", r[1], "k-buy", Walkthrough.order("A", "BUY", "100", "3", "GTC"));
        assertEquals(200, retry.status());
        assertEquals("ACCEPTED", retry.s("outcome"));
        assertEquals("2", retry.s("seq"));
        assertEquals("700", portfolio(r[0], "A").s("cashAvailable"));
        assertEquals("true", http.get("/runs/" + r[0] + "/audit", ADMIN).s("ok"));
    }

    @Test
    void aCrashAfterCommitIsAnsweredFromTheSavedReceipt() {
        String[] r = demoRun();
        failpoints.afterCommit = () -> { throw new IllegalStateException("injected crash after commit"); };
        Res first = http.post("/runs/" + r[0] + "/orders", r[2], "k-sell", Walkthrough.order("B", "SELL", "100", "4", "GTC"));
        assertEquals(200, first.status(), first.raw());
        assertEquals("true", first.s("recovered"));
        failpoints.clear();
        Res again = http.post("/runs/" + r[0] + "/orders", r[2], "k-sell", Walkthrough.order("B", "SELL", "100", "4", "GTC"));
        assertEquals(first.s("seq"), again.s("seq"));
        assertEquals("true", again.s("replayed"));
        assertEquals("6", ((Map<?, ?>) ((Map<?, ?>) portfolio(r[0], "B").body().get("shares")).get("SIM-A")).get("available"),
                "shares were reserved exactly once");
    }

    @Test
    void concurrentRetriesOfOneKeyPlaceOneOrder() throws Exception {
        String[] r = demoRun();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Res>> calls = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                calls.add(() -> http.post("/runs/" + r[0] + "/orders", r[1], "same-key", Walkthrough.order("A", "BUY", "10", "5", "GTC")));
            }
            Set<String> seqs = new HashSet<>();
            for (Future<Res> f : pool.invokeAll(calls)) seqs.add(f.get().s("seq"));
            assertEquals(Set.of("2"), seqs, "every retry got the same receipt");

            List<Callable<Res>> distinct = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                String key = "k-" + i;
                distinct.add(() -> http.post("/runs/" + r[0] + "/orders", r[1], key, Walkthrough.order("A", "BUY", "1", "1", "GTC")));
            }
            Set<String> seen = new HashSet<>();
            for (Future<Res> f : pool.invokeAll(distinct)) assertTrue(seen.add(f.get().s("seq")), "sequence numbers are unique");
        } finally {
            pool.shutdownNow();
        }
        assertEquals("42", http.get("/runs/" + r[0], null).s("headSeq"));
        assertEquals("910", portfolio(r[0], "A").s("cashAvailable"), "1000 - 50 - 40 x 1");
        Res audit = http.get("/runs/" + r[0] + "/audit", ADMIN);
        assertEquals("true", audit.s("ok"));
        assertEquals("true", audit.s("liveMatchesReplay"));
    }

    @Test
    void restartRebuildsEveryRunFromTheJournal() {
        String[] r = demoRun();
        http.post("/runs/" + r[0] + "/orders", r[2], "s1", Walkthrough.order("B", "SELL", "100", "4", "GTC"));
        http.post("/runs/" + r[0] + "/orders", r[1], "b1", Walkthrough.order("A", "BUY", "105", "6", "GTC"));
        String digest = http.get("/runs/" + r[0] + "/audit", ADMIN).s("liveDigest");

        registry.recoverAll();

        assertEquals("3", http.get("/runs/" + r[0], null).s("headSeq"));
        assertEquals("390", portfolio(r[0], "A").s("cashAvailable"));
        assertEquals(digest, http.get("/runs/" + r[0] + "/audit", ADMIN).s("liveDigest"));
        Res again = http.post("/runs/" + r[0] + "/orders", r[1], "b1", Walkthrough.order("A", "BUY", "105", "6", "GTC"));
        assertEquals("true", again.s("replayed"), "idempotency survives a restart");
    }

    @Test
    void aTamperedJournalHoldsTheRunInsteadOfTrading() {
        String[] r = demoRun();
        http.post("/runs/" + r[0] + "/orders", r[2], "s1", Walkthrough.order("B", "SELL", "100", "4", "GTC"));
        int changed = jdbc.update("UPDATE event_batches SET body = REPLACE(body, '\"lots\":\"4\"', '\"lots\":\"9\"') "
                + "WHERE run_id = ? AND seq = 2", r[0]);
        assertEquals(1, changed);
        registry.recoverAll();
        assertNotNull(http.get("/runs/" + r[0], null).s("hold"));
        Res blocked = http.post("/runs/" + r[0] + "/orders", r[1], "b1", Walkthrough.order("A", "BUY", "100", "1", "GTC"));
        assertEquals(503, blocked.status());
        assertEquals("RUN_HELD", blocked.s("code"));
        assertEquals("false", http.get("/runs/" + r[0] + "/audit", ADMIN).s("ok"));
        assertTrue(http.get("/health", null).raw().contains(r[0]));
    }

    @Test
    void tokensAreScopedAndNeverStoredInTheClear() {
        String[] r = demoRun();
        String order = Walkthrough.order("A", "BUY", "10", "1", "GTC");
        assertEquals(401, http.post("/runs/" + r[0] + "/orders", null, "x1", order).status());
        assertEquals(401, http.post("/runs/" + r[0] + "/orders", "te_not-a-real-token", "x2", order).status());
        assertEquals(403, http.post("/runs/" + r[0] + "/orders", ADMIN, "x3", order).status(), "the operator does not trade");
        assertEquals(403, http.post("/runs/" + r[0] + "/orders", r[2], "x4", order).status(), "B cannot order for A");
        assertEquals(403, http.post("/runs/" + r[0] + "/lifecycle", r[1], "x5", "{\"action\":\"PAUSE\"}").status());
        String other = demoRun()[0];
        assertEquals(401, http.get("/runs/" + other + "/accounts/A/portfolio", r[1]).status(), "tokens belong to one run");
        assertEquals(404, http.get("/runs/no-such-run", null).status());
        List<String> digests = jdbc.queryForList("SELECT token_digest FROM participants WHERE run_id = ?", String.class, r[0]);
        assertEquals(2, digests.size());
        assertFalse(digests.contains(r[1]));
        assertFalse(jdbc.queryForList("SELECT body FROM commands WHERE run_id = ?", String.class, r[0])
                .stream().anyMatch(b -> b.contains(r[1])));
    }

    @Test
    void malformedRequestsAreRefusedBeforeTheEngine() {
        String[] r = demoRun();
        String path = "/runs/" + r[0] + "/orders";
        assertEquals(400, http.post(path, r[1], "m1", "{\"accountId\":\"A\",\"symbol\":\"SIM-A\",\"side\":\"BUY\","
                + "\"limitTicks\":\"1.5\",\"lots\":\"1\",\"tif\":\"GTC\"}").status());
        assertEquals(400, http.post(path, r[1], "m2", "{\"accountId\":\"A\",\"symbol\":\"SIM-A\",\"side\":\"HOLD\","
                + "\"limitTicks\":\"1\",\"lots\":\"1\",\"tif\":\"GTC\"}").status());
        assertEquals(400, http.post(path, r[1], "bad key!", Walkthrough.order("A", "BUY", "1", "1", "GTC")).status());
        assertEquals(400, http.post(path, r[1], "m3", "{not json").status());
        assertEquals("1", http.get("/runs/" + r[0], null).s("headSeq"), "nothing reached the journal");
    }

    @Test
    void scenarioRunsAreSeededAndAudited() {
        String runId = "lab-t-" + Long.toString(System.nanoTime(), 36);
        assertEquals(201, http.post("/runs", ADMIN, null, "{\"fixture\":\"lab\",\"runId\":\"" + runId + "\"}").status());
        assertEquals(409, http.post("/runs/" + runId + "/scenarios", ADMIN, null, "{\"commands\":\"10\"}").status(),
                "the run must be active first");
        http.post("/runs/" + runId + "/lifecycle", ADMIN, "act", "{\"action\":\"ACTIVATE\"}");
        Res sc = http.post("/runs/" + runId + "/scenarios", ADMIN, null, "{\"profile\":\"crossing\",\"seed\":\"5\",\"commands\":\"400\"}");
        assertEquals(200, sc.status(), sc.raw());
        assertEquals("401", sc.s("headSeq"));
        assertEquals(400, http.post("/runs/" + runId + "/scenarios", ADMIN, null, "{\"commands\":\"999999\"}").status());
        Res audit = http.get("/runs/" + runId + "/audit", ADMIN);
        assertEquals("true", audit.s("ok"));
        assertTrue(Long.parseLong(audit.s("trades")) > 0);
    }

    static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static String tempDir() {
        try {
            return Files.createTempDirectory("tradeengine-test").toString();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
