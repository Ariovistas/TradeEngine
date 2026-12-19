package io.ariovistas.tradeengine.audit;

import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Command;
import io.ariovistas.tradeengine.core.Engine;
import io.ariovistas.tradeengine.core.Fixtures;
import io.ariovistas.tradeengine.core.Manifest;
import io.ariovistas.tradeengine.core.Side;
import io.ariovistas.tradeengine.core.Tif;
import io.ariovistas.tradeengine.scenario.ScenarioGenerator;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AuditorTest {

    static Journal demoJournal() {
        Manifest m = Fixtures.demo("demo-01");
        Engine e = new Engine(m);
        List<Batch> batches = new ArrayList<>();
        batches.add(e.apply(new Command.Lifecycle(Command.Lifecycle.Action.ACTIVATE)));
        batches.add(e.apply(new Command.NewOrder("B", "SIM-A", Side.SELL, 100, 4, Tif.GTC)));
        batches.add(e.apply(new Command.NewOrder("A", "SIM-A", Side.BUY, 105, 6, Tif.GTC)));
        batches.add(e.apply(new Command.Cancel("A", "demo-01:3")));
        batches.add(e.apply(new Command.Cancel("A", "demo-01:3")));
        return new Journal(m, batches);
    }

    @Test
    void cleanJournalPassesAndMatchesTheLiveDigest() {
        Journal j = demoJournal();
        Auditor.Report r = Auditor.audit(j);
        assertTrue(r.ok(), () -> r.findings().toString());
        assertEquals("1000", r.totals().get("CASH"));
        assertEquals("10", r.totals().get("SIM-A"));
        assertEquals(r.genesisTotals(), r.totals());
        assertEquals(5, r.commands());
        assertEquals(1, r.rejected());
        assertEquals(1, r.trades());
        Engine live = Engine.replay(j.manifest(), j.batches().stream().map(Batch::parsedCommand).toList());
        assertEquals(live.stateDigest(), r.replayDigest());
    }

    @Test
    void exportRoundTripsThroughJsonLines() {
        Journal j = demoJournal();
        Journal back = Journal.parse(j.toJsonLines());
        assertEquals(j.toJsonLines(), back.toJsonLines());
        assertTrue(Auditor.audit(back).ok());
    }

    @Test
    void editedEventIsDetected() {
        String text = demoJournal().toJsonLines().replace("\"priceTicks\":\"100\"", "\"priceTicks\":\"90\"");
        Auditor.Report r = Auditor.audit(Journal.parse(text));
        assertFalse(r.ok());
        assertFalse(r.findings().isEmpty());
    }

    @Test
    void droppedBatchIsDetected() {
        List<String> lines = new ArrayList<>(Arrays.asList(demoJournal().toJsonLines().split("\n")));
        lines.remove(3);
        Auditor.Report r = Auditor.audit(Journal.parse(String.join("\n", lines) + "\n"));
        assertFalse(r.ok());
    }

    @Test
    void consistentlyRehashedForgeryIsStillCaughtByReExecution() {
        // Rewrite a ledger delta and re-seal every hash, as an attacker with write access could.
        Journal j = demoJournal();
        List<Batch> forged = new ArrayList<>();
        String prev = j.manifest().genesisHash();
        for (Batch b : j.batches()) {
            var deltas = b.deltas();
            if (b.seq() == 3) {
                deltas = new ArrayList<>(deltas);
                var d = deltas.get(0);
                deltas.set(0, new io.ariovistas.tradeengine.core.LedgerDelta(d.accountId(), d.asset(), d.bucket(),
                        d.delta() + 1));
            }
            Batch s = Batch.seal(b.runId(), b.seq(), prev, b.command(), b.outcome(), b.events(), deltas);
            forged.add(s);
            prev = s.hash();
        }
        Auditor.Report r = Auditor.audit(new Journal(j.manifest(), forged));
        assertFalse(r.ok(), "conservation and re-execution both fail");
    }

    @Test
    void largeGeneratedJournalPasses() {
        Manifest m = Fixtures.lab("lab-01");
        var t = ScenarioGenerator.generate(m, ScenarioGenerator.Profile.MIXED, 3, 3000, true, 0);
        Engine e = new Engine(m);
        List<Batch> batches = new ArrayList<>();
        for (Command c : t.commands()) batches.add(e.apply(c));
        Auditor.Report r = Auditor.audit(Journal.parse(new Journal(m, batches).toJsonLines()));
        assertTrue(r.ok(), () -> r.findings().toString());
        assertEquals(e.stateDigest(), r.replayDigest());
        assertTrue(r.trades() > 100);
    }
}
