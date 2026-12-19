package io.ariovistas.tradeengine.cli;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * A container health check that needs nothing but the JRE: exits 0 when the URL answers 200 with
 * "UP" in the body, 1 otherwise. Used by the Dockerfile so the runtime image needs no curl.
 */
public final class HealthProbe {
    private HealthProbe() {}

    public static void main(String[] args) {
        System.exit(check(args.length > 0 ? args[0] : "http://127.0.0.1:8074/actuator/health", Duration.ofSeconds(3)) ? 0 : 1);
    }

    static boolean check(String url, Duration timeout) {
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(timeout).proxy(HttpClient.Builder.NO_PROXY).build();
            HttpResponse<String> r = client.send(HttpRequest.newBuilder(URI.create(url)).timeout(timeout).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            return r.statusCode() == 200 && r.body().contains("\"UP\"");
        } catch (Exception e) {
            return false;
        }
    }
}
