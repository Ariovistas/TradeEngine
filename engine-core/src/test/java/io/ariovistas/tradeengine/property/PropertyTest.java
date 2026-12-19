package io.ariovistas.tradeengine.property;

import io.ariovistas.tradeengine.audit.Auditor;
import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Command;
import io.ariovistas.tradeengine.core.Engine;
import io.ariovistas.tradeengine.core.Fixtures;
import io.ariovistas.tradeengine.core.Manifest;
import io.ariovistas.tradeengine.core.Side;
import io.ariovistas.tradeengine.core.Tif;
import io.ariovistas.tradeengine.reference.Differential;
import io.ariovistas.tradeengine.scenario.ScenarioGenerator;
import io.ariovistas.tradeengine.scenario.SplitMix64;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Seeded property checks (plan H02): for many random traces, the engine agrees with the oracle,
 * conserves every asset, keeps invariants after every command and replays to the same digest.
 * Plain JUnit parameterised over seeds, so a failure names the seed that reproduces it.
 */
class PropertyTest {

    static LongStream seeds() {
        return LongStream.rangeClosed(1, 60);
    }

    /** Random commands that also include invalid ones (bad prices, foreign cancels, unknown symbols). */
    static List<Command> chaos(Manifest m, long seed, int n) {
        SplitMix64 r = new SplitMix64(seed * 7919);
        List<Command> out = new ArrayList<>();
        out.add(new Command.Lifecycle(Command.Lifecycle.Action.ACTIVATE));
        List<String[]> placed = new ArrayList<>();
        String[] syms = {"SIM-A", "SIM-B", "SIM-C", "SIM-X"};
        for (int i = 0; i < n; i++) {
            long seq = out.size() + 1;
            int k = r.nextInt(100);
            String acct = m.accounts().get(r.nextInt(m.accounts().size())).accountId();
            if (k < 60 || placed.isEmpty()) {
                String sym = syms[r.nextInt(k < 2 ? 4 : 3)];
                long price = 80 + r.nextInt(60) - (k == 3 ? 200 : 0);
                long lots = r.nextInt(25) + (k == 4 ? -30 : 1);
                out.add(new Command.NewOrder(acct, sym, r.nextInt(2) == 0 ? Side.BUY : Side.SELL, price, lots,
                        r.nextInt(5) == 0 ? Tif.IOC : Tif.GTC));
                placed.add(new String[] {m.runId() + ":" + seq, acct});
            } else if (k < 85) {
                String[] t = placed.get(r.nextInt(placed.size()));
                out.add(new Command.Cancel(r.nextInt(10) == 0 ? acct : t[1], t[0]));
            } else if (k < 98) {
                String[] t = placed.get(r.nextInt(placed.size()));
                out.add(new Command.Replace(t[1], t[0], 80 + r.nextInt(60), r.nextInt(20) + 1, Tif.GTC));
                placed.add(new String[] {m.runId() + ":" + seq, t[1]});
            } else {
                out.add(new Command.Lifecycle(k == 98 ? Command.Lifecycle.Action.PAUSE : Command.Lifecycle.Action.RESUME));
            }
        }
        return out;
    }

    @ParameterizedTest(name = "seed {0}")
    @MethodSource("seeds")
    void engineAgreesWithOracleOnChaoticTraces(long seed) {
        Manifest m = Fixtures.lab("prop-" + seed);
        Differential.Result r = Differential.run(m, chaos(m, seed, 400), true);
        assertTrue(r.agrees(), () -> "seed " + seed + ": " + r.divergence());
    }

    @ParameterizedTest(name = "seed {0}")
    @MethodSource("seeds")
    void auditAndReplayDigestMatchLiveState(long seed) {
        Manifest m = Fixtures.lab("prop-" + seed);
        ScenarioGenerator.Profile p = ScenarioGenerator.Profile.values()[(int) (seed % ScenarioGenerator.Profile.values().length)];
        Engine e = new Engine(m);
        List<Batch> bs = new ArrayList<>();
        for (Command c : ScenarioGenerator.generate(m, p, seed, 400, true, 0).commands()) bs.add(e.apply(c));
        Auditor.Report rep = Auditor.audit(m, bs);
        assertTrue(rep.ok(), () -> rep.findings().toString());
        assertEquals(e.stateDigest(), rep.replayDigest());
        assertEquals(rep.genesisTotals(), rep.totals(), "every asset conserved");
    }

    @Test
    void lifecycleCommandsWithoutActivationAreRejected() {
        Manifest m = Fixtures.lab("prop-x");
        Engine e = new Engine(m);
        Batch b = e.apply(new Command.NewOrder("P01", "SIM-A", Side.BUY, 100, 1, Tif.GTC));
        assertEquals(Batch.REJECTED, b.outcome());
    }
}
