package io.ariovistas.tradeengine.market;

import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Command;
import io.ariovistas.tradeengine.core.Engine;
import io.ariovistas.tradeengine.core.Fixtures;
import io.ariovistas.tradeengine.core.Instrument;
import io.ariovistas.tradeengine.core.Manifest;
import io.ariovistas.tradeengine.core.Order;
import io.ariovistas.tradeengine.core.Side;
import io.ariovistas.tradeengine.core.Tif;
import io.ariovistas.tradeengine.scenario.ScenarioGenerator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.*;

class MarketViewTest {

    static Stream<Arguments> profilesAndSeeds() {
        List<Arguments> out = new ArrayList<>();
        for (ScenarioGenerator.Profile p : ScenarioGenerator.Profile.values()) {
            for (long s = 1; s <= 4; s++) out.add(Arguments.of(p, s));
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0} seed {1}")
    @MethodSource("profilesAndSeeds")
    void projectionMatchesEngineAfterEveryBatch(ScenarioGenerator.Profile p, long seed) {
        Manifest m = Fixtures.lab("mv-" + seed);
        Engine e = new Engine(m);
        MarketView v = new MarketView(m, 50);
        for (Command c : ScenarioGenerator.generate(m, p, seed, 500, true, 0).commands()) {
            Batch b = e.apply(c);
            assertEquals(MarketView.Status.APPLIED, v.apply(b).status());
            for (Instrument i : m.instruments()) assertEquals(e.depth(i.symbol(), 100), v.depth(i.symbol(), 100));
        }
        assertEquals(e.trades().size(), v.tradeCount());
        for (var a : m.accounts()) {
            assertArrayEquals(new long[] {e.cashAvailable(a.accountId()), e.cashReserved(a.accountId())},
                    v.balance(a.accountId() + "|CASH"));
            for (Instrument i : m.instruments()) {
                assertArrayEquals(new long[] {e.sharesAvailable(a.accountId(), i.symbol()), e.sharesReserved(a.accountId(), i.symbol())},
                        v.balance(a.accountId() + "|" + i.symbol()));
            }
        }
        for (Order o : e.allOrders()) {
            MarketView.OrderView ov = v.order(o.id());
            assertNotNull(ov, o.id());
            assertEquals(o.remainingLots(), ov.remainingLots, o.id());
        }
    }

    static List<Batch> demoBatches() {
        Manifest m = Fixtures.demo("demo-mv");
        Engine e = new Engine(m);
        List<Batch> out = new ArrayList<>();
        out.add(e.apply(new Command.Lifecycle(Command.Lifecycle.Action.ACTIVATE)));
        out.add(e.apply(new Command.NewOrder("B", "SIM-A", Side.SELL, 100, 4, Tif.GTC)));
        out.add(e.apply(new Command.NewOrder("A", "SIM-A", Side.BUY, 105, 6, Tif.GTC)));
        return out;
    }

    @Test
    void duplicateBatchIsIgnored() {
        List<Batch> bs = demoBatches();
        MarketView v = MarketView.of(Fixtures.demo("demo-mv"), bs);
        assertEquals(MarketView.Status.DUPLICATE, v.apply(bs.get(2)).status());
        assertEquals(MarketView.Status.DUPLICATE, v.apply(bs.get(0)).status());
        assertEquals(3, v.seq());
    }

    @Test
    void gapIsReportedWithoutChangingState() {
        List<Batch> bs = demoBatches();
        MarketView v = new MarketView(Fixtures.demo("demo-mv"), 10);
        v.apply(bs.get(0));
        MarketView.Result r = v.apply(bs.get(2));
        assertEquals(MarketView.Status.GAP, r.status());
        assertEquals(1, v.seq());
        assertEquals(MarketView.Status.APPLIED, v.apply(bs.get(1)).status());
        assertEquals(MarketView.Status.APPLIED, v.apply(bs.get(2)).status());
    }

    @Test
    void conflictingHashQuarantinesTheView() {
        List<Batch> bs = demoBatches();
        MarketView v = MarketView.of(Fixtures.demo("demo-mv"), bs);
        Batch b = bs.get(2);
        Batch forged = new Batch(b.runId(), b.seq(), b.prevHash(), b.command(), b.outcome(), b.events(), b.deltas(), "a".repeat(64));
        assertEquals(MarketView.Status.CONFLICT, v.apply(forged).status(), "first detection reports the conflict");
        assertNotNull(v.quarantine());
        assertEquals(MarketView.Status.QUARANTINED, v.apply(bs.get(2)).status(), "stays quarantined until rebuilt");
    }

    @Test
    void batchWithBadHashIsQuarantined() {
        List<Batch> bs = demoBatches();
        MarketView v = new MarketView(Fixtures.demo("demo-mv"), 10);
        v.apply(bs.get(0));
        Batch b = bs.get(1);
        Batch forged = new Batch(b.runId(), b.seq(), b.prevHash(), b.command(), b.outcome(), b.events(), b.deltas(), "b".repeat(64));
        assertEquals(MarketView.Status.CONFLICT, v.apply(forged).status());
        assertEquals(MarketView.Status.QUARANTINED, v.apply(b).status());
    }

    @Test
    void batchFromAnotherRunIsQuarantined() {
        Manifest other = Fixtures.demo("other-run");
        Engine e = new Engine(other);
        Batch b = e.apply(new Command.Lifecycle(Command.Lifecycle.Action.ACTIVATE));
        MarketView v = new MarketView(Fixtures.demo("demo-mv"), 10);
        assertEquals(MarketView.Status.CONFLICT, v.apply(b).status());
        assertNotNull(v.quarantine());
    }

    @Test
    void deltaCarriesAbsoluteLevelTotalsAndTrades() {
        List<Batch> bs = demoBatches();
        MarketView v = new MarketView(Fixtures.demo("demo-mv"), 10);
        v.apply(bs.get(0));
        v.apply(bs.get(1));
        MarketView.Result r = v.apply(bs.get(2));
        Map<String, Object> msg = MarketView.deltaMessage("demo-mv", "SIM-A", r.delta());
        assertEquals("3", msg.get("fromSeq"));
        assertEquals("3", msg.get("toSeq"));
        assertEquals(1, ((List<?>) msg.get("trades")).size());
        // the ask level at 100 was emptied, the bid at 105 now rests with 2 lots
        assertTrue(msg.get("asks").toString().contains("100"));
        assertTrue(msg.get("bids").toString().contains("105"));
    }

    @Test
    void tapeIsBoundedAndNewestFirst() {
        Manifest m = Fixtures.lab("tape");
        Engine e = new Engine(m);
        MarketView v = new MarketView(m, 5);
        for (Command c : ScenarioGenerator.generate(m, ScenarioGenerator.Profile.CROSSING, 1, 400, true, 0).commands()) v.apply(e.apply(c));
        List<Object> tape = v.tape("SIM-A", 100);
        assertTrue(tape.size() <= 5);
        @SuppressWarnings("unchecked")
        long first = Long.parseLong((String) ((Map<String, Object>) tape.get(0)).get("seq"));
        @SuppressWarnings("unchecked")
        long last = Long.parseLong((String) ((Map<String, Object>) tape.get(tape.size() - 1)).get("seq"));
        assertTrue(first >= last);
    }

    @Test
    void unknownSymbolHasNoDepth() {
        MarketView v = new MarketView(Fixtures.demo("x"), 5);
        assertNull(v.depth("NOPE", 5));
        assertNull(v.snapshotMessage("NOPE", 5, 5));
    }

    @Test
    void ordersOfAnAccountAreTracked() {
        MarketView v = MarketView.of(Fixtures.demo("demo-mv"), demoBatches());
        assertEquals(1, v.ordersOf("A").size());
        assertEquals(1, v.ordersOf("B").size());
        assertEquals("FILLED", v.ordersOf("B").get(0).status);
        assertEquals(2, v.ordersOf("A").get(0).remainingLots);
    }
}
