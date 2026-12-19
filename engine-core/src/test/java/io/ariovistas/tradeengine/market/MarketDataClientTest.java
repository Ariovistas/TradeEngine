package io.ariovistas.tradeengine.market;

import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Command;
import io.ariovistas.tradeengine.core.Engine;
import io.ariovistas.tradeengine.core.Fixtures;
import io.ariovistas.tradeengine.core.Manifest;
import io.ariovistas.tradeengine.scenario.ScenarioGenerator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.*;

class MarketDataClientTest {

    record Feed(Manifest m, Engine e, MarketView v, List<Map<String, Object>> deltas) {}

    static Feed feed(ScenarioGenerator.Profile p, int n, String symbol) {
        Manifest m = Fixtures.lab("feed");
        Engine e = new Engine(m);
        MarketView v = new MarketView(m, 1000);
        List<Map<String, Object>> deltas = new ArrayList<>();
        for (Command c : ScenarioGenerator.generate(m, p, 5, n, true, 0).commands()) {
            Batch b = e.apply(c);
            deltas.add(MarketView.deltaMessage(m.runId(), symbol, v.apply(b).delta()));
        }
        return new Feed(m, e, v, deltas);
    }

    @ParameterizedTest
    @EnumSource(ScenarioGenerator.Profile.class)
    void snapshotPlusEveryDeltaRebuildsTheBook(ScenarioGenerator.Profile p) {
        Manifest m = Fixtures.lab("feed");
        Engine e = new Engine(m);
        MarketView v = new MarketView(m, 1000);
        MarketDataClient c = new MarketDataClient();
        c.onSnapshot(v.snapshotMessage("SIM-B", 1000, 1000));
        for (Command cmd : ScenarioGenerator.generate(m, p, 5, 400, true, 0).commands()) {
            Batch b = e.apply(cmd);
            assertEquals(MarketDataClient.Outcome.APPLIED, c.onDelta(MarketView.deltaMessage(m.runId(), "SIM-B", v.apply(b).delta())));
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> d = e.depth("SIM-B", 1000);
        assertEquals(d.get("bids"), c.bids());
        assertEquals(d.get("asks"), c.asks());
        assertEquals(e.seq(), c.cursor());
        assertEquals(e.trades().stream().filter(t -> t.symbol().equals("SIM-B")).count(), c.trades().size());
    }

    @Test
    void lateJoinerUsesSnapshotThenOnlyNewerDeltas() {
        Feed f = feed(ScenarioGenerator.Profile.CROSSING, 300, "SIM-A");
        MarketView v2 = new MarketView(f.m(), 1000);
        Engine e = new Engine(f.m());
        List<Command> cmds = ScenarioGenerator.generate(f.m(), ScenarioGenerator.Profile.CROSSING, 5, 300, true, 0).commands();
        for (int i = 0; i < 150; i++) v2.apply(e.apply(cmds.get(i)));
        MarketDataClient c = new MarketDataClient();
        c.onSnapshot(v2.snapshotMessage("SIM-A", 1000, 1000));
        int dup = 0;
        for (Map<String, Object> d : f.deltas()) {
            if (c.onDelta(d) == MarketDataClient.Outcome.DUPLICATE) dup++;
        }
        assertEquals(150, dup, "everything up to the snapshot is a duplicate");
        assertEquals(f.e().depth("SIM-A", 1000).get("bids"), c.bids());
    }

    @Test
    void gapRequestsResyncAndKeepsCursor() {
        Feed f = feed(ScenarioGenerator.Profile.MIXED, 50, "SIM-A");
        MarketDataClient c = new MarketDataClient();
        c.onSnapshot(new MarketView(f.m(), 10).snapshotMessage("SIM-A", 10, 10));
        assertEquals(MarketDataClient.Outcome.APPLIED, c.onDelta(f.deltas().get(0)));
        assertEquals(MarketDataClient.Outcome.RESYNC_NEEDED, c.onDelta(f.deltas().get(5)));
        assertTrue(c.stale());
        assertEquals(1, c.resyncs());
        assertEquals(1, c.cursor());
        c.onSnapshot(f.v().snapshotMessage("SIM-A", 1000, 1000));
        assertFalse(c.stale());
        assertEquals(f.v().seq(), c.cursor());
    }

    @Test
    void deltaBeforeSnapshotIsIgnored() {
        Feed f = feed(ScenarioGenerator.Profile.MIXED, 10, "SIM-A");
        MarketDataClient c = new MarketDataClient();
        assertEquals(MarketDataClient.Outcome.IGNORED, c.onDelta(f.deltas().get(0)));
        assertTrue(c.stale());
    }

    @Test
    void disconnectMarksStale() {
        MarketDataClient c = new MarketDataClient();
        c.onSnapshot(new MarketView(Fixtures.demo("d"), 5).snapshotMessage("SIM-A", 5, 5));
        assertFalse(c.stale());
        c.disconnected();
        assertTrue(c.stale());
    }

    @Test
    void tradesAreDeduplicatedById() {
        Feed f = feed(ScenarioGenerator.Profile.CROSSING, 200, "SIM-A");
        MarketDataClient c = new MarketDataClient();
        c.onSnapshot(new MarketView(f.m(), 10).snapshotMessage("SIM-A", 10, 10));
        for (Map<String, Object> d : f.deltas()) c.onDelta(d);
        int n = c.trades().size();
        // replaying a snapshot that contains the same trades does not double count
        c.onSnapshot(f.v().snapshotMessage("SIM-A", 1000, 1000));
        assertEquals(Math.min(n, 1000), c.trades().size());
    }
}
