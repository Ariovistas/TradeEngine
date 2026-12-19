package io.ariovistas.tradeengine.service;

import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Canon;
import io.ariovistas.tradeengine.market.MarketView;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/**
 * Read model and market-data fan-out (C12, C13). Each run has a {@link MarketView} that is built
 * only from committed batches delivered by the outbox relay, never from the writer's memory. When
 * a batch applies, every subscriber of that run gets one delta per batch (a no-op range for other
 * symbols), so a client's sequence stays contiguous and any gap means "fetch a new snapshot".
 *
 * <p>Snapshot-then-subscribe and publish share one lock, so no delta can slip between a client's
 * snapshot and its first delta.
 */
@Component
class MarketHub {
    private static final Logger log = LoggerFactory.getLogger(MarketHub.class);
    static final String CONSUMER = "market-view";

    record Sub(WebSocketSession session, String runId, String symbol) {}

    private final Store store;
    private final Metrics metrics;
    private final int tapeLimit;
    private final Map<String, MarketView> views = new ConcurrentHashMap<>();
    private final List<Sub> subs = new CopyOnWriteArrayList<>();

    MarketHub(Store store, Metrics metrics, @Value("${tradeengine.market.tape-limit:500}") int tapeLimit) {
        this.store = store;
        this.metrics = metrics;
        this.tapeLimit = tapeLimit;
        metrics.gauge("tradeengine.ws.sessions", "Open market-data WebSocket sessions", subs::size);
    }

    /** The run's projection, built from the committed journal the first time it is asked for. */
    synchronized MarketView view(String runId) {
        MarketView v = views.get(runId);
        if (v == null) {
            v = new MarketView(store.manifest(runId), tapeLimit);
            for (Batch b : store.batches(runId)) {
                MarketView.Result r = v.apply(b);
                if (r.status() != MarketView.Status.APPLIED) {
                    log.error("run {}: projection could not apply seq {}: {}", runId, b.seq(), r.detail());
                    break;
                }
            }
            views.put(runId, v);
            store.projectionHead(runId, CONSUMER, v.seq(), v.lastHash(), v.quarantine() == null ? "OK" : "QUARANTINED",
                    v.quarantine());
        }
        return v;
    }

    /** Called by the relay for each committed batch, in sequence order. */
    synchronized MarketView.Result publish(Batch b) {
        MarketView v = view(b.runId());
        MarketView.Result r = v.apply(b);
        switch (r.status()) {
            case APPLIED -> {
                store.projectionHead(b.runId(), CONSUMER, v.seq(), v.lastHash(), "OK", null);
                for (Sub s : subs) {
                    if (s.runId().equals(b.runId())) send(s, MarketView.deltaMessage(b.runId(), s.symbol(), r.delta()));
                }
            }
            case CONFLICT, QUARANTINED -> {
                metrics.invariantFailure();
                store.projectionHead(b.runId(), CONSUMER, v.seq(), v.lastHash(), "QUARANTINED", r.detail());
                log.error("run {}: market view quarantined: {}", b.runId(), r.detail());
            }
            default -> { }
        }
        return r;
    }

    /** Sends the snapshot and registers the session atomically with respect to {@link #publish}. */
    synchronized boolean subscribe(WebSocketSession session, String runId, String symbol) {
        MarketView v = view(runId);
        Map<String, Object> snap = v.snapshotMessage(symbol, 50, 100);
        if (snap == null) return false;
        Sub s = new Sub(session, runId, symbol);
        subs.removeIf(x -> x.session().getId().equals(session.getId()));
        if (send(s, snap)) subs.add(s);
        return true;
    }

    synchronized void resend(WebSocketSession session) {
        for (Sub s : subs) {
            if (s.session().getId().equals(session.getId())) send(s, view(s.runId()).snapshotMessage(s.symbol(), 50, 100));
        }
    }

    void unsubscribe(WebSocketSession session) {
        subs.removeIf(s -> s.session().getId().equals(session.getId()));
    }

    int sessions() {
        return subs.size();
    }

    /** Throws the projection away and rebuilds it from the journal (operator action after a quarantine). */
    synchronized Map<String, Object> rebuild(String runId) {
        views.remove(runId);
        MarketView v = view(runId);
        for (Sub s : subs) {
            if (s.runId().equals(runId)) send(s, v.snapshotMessage(s.symbol(), 50, 100));
        }
        return Canon.map("runId", runId, "seq", Long.toString(v.seq()), "quarantine", v.quarantine());
    }

    /** Runs that already have a projection in memory (others are built on first use). */
    List<String> loaded() {
        return new ArrayList<>(views.keySet());
    }

    MarketView loadedView(String runId) {
        return views.get(runId);
    }

    private boolean send(Sub s, Map<String, Object> msg) {
        try {
            if (!s.session().isOpen()) {
                subs.remove(s);
                return false;
            }
            s.session().sendMessage(new TextMessage(Canon.json(msg)));
            return true;
        } catch (IOException | RuntimeException e) {
            // A slow or broken client: drop it. It reconnects and starts again from a snapshot.
            metrics.wsDropped();
            subs.remove(s);
            try {
                s.session().close(new CloseStatus(4008, "RESYNC: client fell behind"));
            } catch (IOException | RuntimeException ignored) {
                // already closed
            }
            return false;
        }
    }
}
