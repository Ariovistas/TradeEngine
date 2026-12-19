package io.ariovistas.tradeengine.service;

import io.ariovistas.tradeengine.core.Canon;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.filter.OncePerRequestFilter;

/** Security headers on every response, and a per-caller rate limit on command endpoints (C17). */
@Configuration
class WebFilters {

    static final String CSP = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; "
            + "connect-src 'self' ws: wss:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'";

    @Bean
    FilterRegistrationBean<OncePerRequestFilter> securityHeaders() {
        OncePerRequestFilter f = new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                    throws ServletException, IOException {
                res.setHeader("Content-Security-Policy", CSP);
                res.setHeader("X-Content-Type-Options", "nosniff");
                res.setHeader("X-Frame-Options", "DENY");
                res.setHeader("Referrer-Policy", "no-referrer");
                res.setHeader("Permissions-Policy", "camera=(), microphone=(), geolocation=()");
                res.setHeader("Cross-Origin-Opener-Policy", "same-origin");
                if (req.getRequestURI().startsWith("/api/")) res.setHeader("Cache-Control", "no-store");
                chain.doFilter(req, res);
            }
        };
        FilterRegistrationBean<OncePerRequestFilter> b = new FilterRegistrationBean<>(f);
        b.setOrder(Ordered.HIGHEST_PRECEDENCE);
        b.addUrlPatterns("/*");
        return b;
    }

    @Bean
    FilterRegistrationBean<OncePerRequestFilter> rateLimit(Metrics metrics,
                                                           @Value("${tradeengine.rate-limit.per-second:300}") double perSecond,
                                                           @Value("${tradeengine.rate-limit.burst:600}") double burst) {
        Map<String, double[]> buckets = new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, double[]> e) {
                return size() > 10_000;
            }
        };
        OncePerRequestFilter f = new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                    throws ServletException, IOException {
                if (!"POST".equals(req.getMethod()) || perSecond <= 0) {
                    chain.doFilter(req, res);
                    return;
                }
                String auth = req.getHeader("Authorization");
                String caller = auth == null ? "anon:" + req.getRemoteAddr() : Canon.sha256(auth);
                boolean allowed;
                long now = System.nanoTime();
                synchronized (buckets) {
                    double[] b = buckets.computeIfAbsent(caller, k -> new double[] {burst, now});
                    b[0] = Math.min(burst, b[0] + (now - (long) b[1]) / 1e9 * perSecond);
                    b[1] = now;
                    allowed = b[0] >= 1;
                    if (allowed) b[0] -= 1;
                }
                if (allowed) {
                    chain.doFilter(req, res);
                    return;
                }
                metrics.rateLimited();
                res.setStatus(429);
                res.setHeader("Retry-After", "1");
                res.setContentType("application/json");
                res.getOutputStream().write(("{\"code\":\"RATE_LIMITED\",\"message\":\"too many requests for this token; "
                        + "retry with the same Idempotency-Key\",\"retryable\":true}").getBytes(StandardCharsets.UTF_8));
            }
        };
        FilterRegistrationBean<OncePerRequestFilter> b = new FilterRegistrationBean<>(f);
        b.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
        b.addUrlPatterns("/api/v1/*");
        return b;
    }
}
