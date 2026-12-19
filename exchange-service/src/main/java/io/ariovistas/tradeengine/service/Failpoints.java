package io.ariovistas.tradeengine.service;

import org.springframework.stereotype.Component;

/**
 * Crash-injection hooks for tests. They are plain fields with no HTTP or config surface, so only
 * test code running in the same JVM can set them.
 */
@Component
public class Failpoints {
    /** Runs inside the transaction after all rows are written, before commit. */
    public volatile Runnable beforeCommit;
    /** Runs after the transaction committed, before the receipt is returned. */
    public volatile Runnable afterCommit;

    void beforeCommit() {
        Runnable r = beforeCommit;
        if (r != null) r.run();
    }

    void afterCommit() {
        Runnable r = afterCommit;
        if (r != null) r.run();
    }

    public void clear() {
        beforeCommit = null;
        afterCommit = null;
    }
}
