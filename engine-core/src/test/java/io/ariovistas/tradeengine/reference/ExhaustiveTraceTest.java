package io.ariovistas.tradeengine.reference;

import io.ariovistas.tradeengine.core.AccountSpec;
import io.ariovistas.tradeengine.core.Command;
import io.ariovistas.tradeengine.core.Instrument;
import io.ariovistas.tradeengine.core.Manifest;
import io.ariovistas.tradeengine.core.Side;
import io.ariovistas.tradeengine.core.Tif;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every possible short trace over a small alphabet of commands (plan H02 "exhaustive small
 * traces"). With 9 symbols and length 4 that is 6,561 traces, each compared event by event with
 * the BigInteger oracle and checked for invariants after every step.
 */
class ExhaustiveTraceTest {

    static Manifest tiny() {
        return new Manifest("tiny", 1, List.of(new Instrument("SIM-A", 1, 1, 10)), List.of(
                new AccountSpec("A", 300, new TreeMap<>(Map.of("SIM-A", 6L))),
                new AccountSpec("B", 300, new TreeMap<>(Map.of("SIM-A", 6L)))));
    }

    /** Alphabet; cancels and replaces target the order created at a fixed earlier sequence. */
    static List<Command> alphabet() {
        return List.of(
                new Command.NewOrder("A", "SIM-A", Side.BUY, 10, 3, Tif.GTC),
                new Command.NewOrder("A", "SIM-A", Side.BUY, 12, 2, Tif.IOC),
                new Command.NewOrder("B", "SIM-A", Side.SELL, 10, 2, Tif.GTC),
                new Command.NewOrder("B", "SIM-A", Side.SELL, 9, 4, Tif.GTC),
                new Command.NewOrder("A", "SIM-A", Side.SELL, 11, 3, Tif.GTC),
                new Command.NewOrder("B", "SIM-A", Side.BUY, 40, 10, Tif.GTC),
                new Command.Cancel("A", "tiny:2"),
                new Command.Cancel("B", "tiny:3"),
                new Command.Replace("A", "tiny:2", 11, 1, Tif.GTC));
    }

    @Test
    void allTracesOfLengthFourAgreeWithTheOracle() {
        List<Command> abc = alphabet();
        int n = abc.size();
        int checked = 0;
        long trades = 0;
        for (int a = 0; a < n; a++) for (int b = 0; b < n; b++) for (int c = 0; c < n; c++) for (int d = 0; d < n; d++) {
            List<Command> t = new ArrayList<>();
            t.add(new Command.Lifecycle(Command.Lifecycle.Action.ACTIVATE));
            t.add(abc.get(a));
            t.add(abc.get(b));
            t.add(abc.get(c));
            t.add(abc.get(d));
            Differential.Result r = Differential.run(tiny(), t, true);
            int[] idx = {a, b, c, d};
            assertTrue(r.agrees(), () -> "trace " + java.util.Arrays.toString(idx) + ": " + r.divergence());
            trades += r.trades();
            checked++;
        }
        assertEquals(n * n * n * n, checked);
        assertTrue(trades > 1000, "the alphabet produces plenty of trades: " + trades);
    }
}
