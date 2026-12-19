package io.ariovistas.tradeengine.service;

import io.ariovistas.tradeengine.walkthrough.Walkthrough;
import io.ariovistas.tradeengine.walkthrough.Walkthrough.Res;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.junit.jupiter.api.Assertions.*;

/** A tiny token bucket so the 429 path can be seen; GETs are never limited. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
class RateLimitTest {
    static final int PORT = ExchangeServiceTest.freePort();
    static final String ADMIN = "test-operator-token-rl-0123456789";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("server.port", () -> PORT);
        r.add("tradeengine.admin-token", () -> ADMIN);
        r.add("tradeengine.data-dir", ExchangeServiceTest::tempDir);
        r.add("tradeengine.rate-limit.per-second", () -> "0.5");
        r.add("tradeengine.rate-limit.burst", () -> "5");
        r.add("spring.datasource.url", () -> "jdbc:h2:mem:tradeengine-rl;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    }

    final Walkthrough http = new Walkthrough("http://127.0.0.1:" + PORT, ADMIN);

    @Test
    @SuppressWarnings("unchecked")
    void burstIsAllowedThenRequestsGet429PerToken() {
        Res c = http.post("/runs", ADMIN, null, "{\"fixture\":\"demo\",\"runId\":\"rl-1\"}");
        Map<String, Object> t = (Map<String, Object>) c.body().get("participantTokens");
        http.post("/runs/rl-1/lifecycle", ADMIN, "act", "{\"action\":\"ACTIVATE\"}");
        String a = (String) t.get("A");
        int ok = 0;
        int limited = 0;
        for (int i = 0; i < 12; i++) {
            Res r = http.post("/runs/rl-1/orders", a, "k" + i, Walkthrough.order("A", "BUY", "1", "1", "GTC"));
            if (r.status() == 200) ok++;
            if (r.status() == 429) {
                limited++;
                assertEquals("RATE_LIMITED", r.s("code"));
                assertEquals("true", r.s("retryable"));
            }
        }
        assertEquals(5, ok);
        assertEquals(7, limited);
        String b = (String) t.get("B");
        assertEquals(200, http.post("/runs/rl-1/orders", b, "kb", Walkthrough.order("B", "SELL", "50", "1", "GTC")).status(),
                "each token has its own bucket");
        for (int i = 0; i < 20; i++) assertEquals(200, http.get("/runs/rl-1/book/SIM-A", null).status(), "reads are not limited");
    }
}
