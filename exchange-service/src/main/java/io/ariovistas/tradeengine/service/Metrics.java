package io.ariovistas.tradeengine.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Service metrics (plan C17), exported at /actuator/prometheus. Labels are bounded: outcome and
 * consumer names only, never run ids, account ids or order ids.
 */
@Component
class Metrics {
    private final MeterRegistry registry;
    private final Counter accepted;
    private final Counter rejected;
    private final Counter replayedKeys;
    private final Counter invariantFailures;
    private final Counter rateLimited;
    private final Counter relayed;
    private final Counter relayFailures;
    private final Counter wsDropped;
    private final Timer commit;
    private final Timer recovery;
    private final Timer snapshot;

    Metrics(MeterRegistry registry) {
        this.registry = registry;
        accepted = Counter.builder("tradeengine.commands.committed").tag("outcome", "accepted")
                .description("Commands committed to the journal").register(registry);
        rejected = Counter.builder("tradeengine.commands.committed").tag("outcome", "rejected")
                .description("Commands committed to the journal").register(registry);
        replayedKeys = Counter.builder("tradeengine.commands.idempotent.replays")
                .description("Requests answered from a saved receipt").register(registry);
        invariantFailures = Counter.builder("tradeengine.invariant.failures")
                .description("Recoveries or audits that found a journal or state mismatch").register(registry);
        rateLimited = Counter.builder("tradeengine.http.rate.limited").description("Requests refused with 429").register(registry);
        relayed = Counter.builder("tradeengine.outbox.relayed").description("Outbox rows delivered to consumers").register(registry);
        relayFailures = Counter.builder("tradeengine.outbox.failures").description("Outbox deliveries that failed").register(registry);
        wsDropped = Counter.builder("tradeengine.ws.dropped").description("Market-data sessions closed because they fell behind")
                .register(registry);
        commit = Timer.builder("tradeengine.commit").description("Lock, apply, write and commit one command")
                .publishPercentileHistogram().minimumExpectedValue(Duration.ofMillis(1)).maximumExpectedValue(Duration.ofSeconds(2))
                .register(registry);
        recovery = Timer.builder("tradeengine.recovery").description("Rebuild one run from snapshot plus journal tail")
                .register(registry);
        snapshot = Timer.builder("tradeengine.snapshot").description("Take and store one verified snapshot").register(registry);
    }

    void committed(boolean ok, long nanos) {
        (ok ? accepted : rejected).increment();
        commit.record(nanos, TimeUnit.NANOSECONDS);
    }

    void replayedKey() { replayedKeys.increment(); }
    void invariantFailure() { invariantFailures.increment(); }
    void rateLimited() { rateLimited.increment(); }
    void relayed() { relayed.increment(); }
    void relayFailure() { relayFailures.increment(); }
    void wsDropped() { wsDropped.increment(); }
    void recovery(long nanos) { recovery.record(nanos, TimeUnit.NANOSECONDS); }
    void snapshot(long nanos) { snapshot.record(nanos, TimeUnit.NANOSECONDS); }

    void gauge(String name, String description, Supplier<Number> value) {
        Gauge.builder(name, value).description(description).register(registry);
    }
}
