package io.ariovistas.tradeengine.service;

import io.ariovistas.tradeengine.core.Canon;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Bearer-token access. One admin token for the operator, and one token per simulated participant
 * account, issued when a run is created. Participant tokens are stored only as SHA-256 digests.
 */
@Component
class Auth {
    private static final Logger log = LoggerFactory.getLogger(Auth.class);

    record Caller(String actor, boolean admin, String accountId) {}

    private final byte[] adminToken;
    private final Store store;

    Auth(Store store, @Value("${tradeengine.admin-token:}") String configured,
         @Value("${tradeengine.data-dir}") String dataDir) throws IOException {
        this.store = store;
        String token = configured == null ? "" : configured.strip();
        if (token.isEmpty()) {
            Path file = Path.of(dataDir, "admin.token");
            if (Files.exists(file)) {
                token = Files.readString(file, StandardCharsets.UTF_8).strip();
            } else {
                byte[] raw = new byte[32];
                new SecureRandom().nextBytes(raw);
                token = "adm_" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
                Files.createDirectories(file.getParent());
                Files.writeString(file, token + "\n", StandardCharsets.UTF_8);
                try {
                    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
                } catch (UnsupportedOperationException ignored) {
                    // not a POSIX file system (Windows)
                }
            }
            log.info("admin token is in {}", file.toAbsolutePath());
        }
        if (token.length() < 16) throw new IllegalStateException("admin token must be at least 16 characters");
        this.adminToken = token.getBytes(StandardCharsets.UTF_8);
    }

    /** Returns the caller for a run, or throws 401. */
    Caller require(HttpServletRequest req, String runId) {
        Caller c = optional(req, runId);
        if (c == null) throw ApiException.unauthorized();
        return c;
    }

    Caller optional(HttpServletRequest req, String runId) {
        String h = req.getHeader("Authorization");
        if (h == null || !h.startsWith("Bearer ")) return null;
        String token = h.substring(7).strip();
        if (token.isEmpty() || token.length() > 200) throw ApiException.unauthorized();
        if (MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), adminToken)) return new Caller("admin", true, null);
        if (runId != null) {
            String account = store.participant(runId, Canon.sha256(token));
            if (account != null) return new Caller("acct:" + account, false, account);
        }
        throw ApiException.unauthorized();
    }

    Caller admin(HttpServletRequest req, String runId) {
        Caller c = require(req, runId);
        if (!c.admin()) throw ApiException.forbidden("operator (admin) token required");
        return c;
    }
}
