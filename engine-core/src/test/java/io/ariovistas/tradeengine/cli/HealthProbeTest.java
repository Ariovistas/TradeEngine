package io.ariovistas.tradeengine.cli;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class HealthProbeTest {

    static HttpServer serve(int status, String body) throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/health", ex -> {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        s.start();
        return s;
    }

    @Test
    void upIsHealthy() throws Exception {
        HttpServer s = serve(200, "{\"status\":\"UP\"}");
        try {
            assertTrue(HealthProbe.check("http://127.0.0.1:" + s.getAddress().getPort() + "/health", Duration.ofSeconds(2)));
        } finally {
            s.stop(0);
        }
    }

    @Test
    void downOrErrorIsUnhealthy() throws Exception {
        HttpServer down = serve(503, "{\"status\":\"DOWN\"}");
        HttpServer other = serve(200, "{\"status\":\"OUT_OF_SERVICE\"}");
        try {
            assertFalse(HealthProbe.check("http://127.0.0.1:" + down.getAddress().getPort() + "/health", Duration.ofSeconds(2)));
            assertFalse(HealthProbe.check("http://127.0.0.1:" + other.getAddress().getPort() + "/health", Duration.ofSeconds(2)));
        } finally {
            down.stop(0);
            other.stop(0);
        }
        assertFalse(HealthProbe.check("http://127.0.0.1:1/health", Duration.ofMillis(500)), "nothing listening");
    }
}
