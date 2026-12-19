package io.ariovistas.tradeengine.core;

import io.ariovistas.tradeengine.scenario.ScenarioGenerator;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotTest {

    record Run(Manifest m, List<Command> commands, List<Batch> batches, Engine live) {}

    static Run run(ScenarioGenerator.Profile p, long seed, int n) {
        Manifest m = Fixtures.lab(("snap-" + p + "-" + seed).toLowerCase().replace("_", "-"));
        List<Command> cmds = ScenarioGenerator.generate(m, p, seed, n, true, 0).commands();
        Engine e = new Engine(m);
        List<Batch> bs = new ArrayList<>();
        for (Command c : cmds) bs.add(e.apply(c));
        return new Run(m, cmds, bs, e);
    }

    static Stream<Arguments> profilesAndSeeds() {
        List<Arguments> out = new ArrayList<>();
        for (ScenarioGenerator.Profile p : ScenarioGenerator.Profile.values()) {
            for (long s = 1; s <= 3; s++) out.add(Arguments.of(p, s));
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0} seed {1}")
    @MethodSource("profilesAndSeeds")
    void snapshotAtEveryCheckpointRestoresTheSameState(ScenarioGenerator.Profile p, long seed) {
        Manifest m = Fixtures.lab(("snap-" + p + "-" + seed).toLowerCase().replace("_", "-"));
        List<Command> cmds = ScenarioGenerator.generate(m, p, seed, 600, true, 0).commands();
        Engine e = new Engine(m);
        for (int i = 0; i < cmds.size(); i++) {
            e.apply(cmds.get(i));
            if (i % 97 == 0) {
                Snapshot s = Snapshot.of(e);
                Engine r = s.restore(m);
                assertEquals(e.stateDigest(), r.stateDigest(), "digest at seq " + e.seq());
                assertEquals(e.canonicalState(), r.canonicalState());
                assertTrue(r.checkInvariants().isEmpty());
                // the restored engine must behave identically from here on
                Engine copy = s.restore(m);
                Engine fresh = Engine.replay(m, cmds.subList(0, i + 1));
                for (int j = i + 1; j < Math.min(cmds.size(), i + 40); j++) {
                    assertEquals(fresh.apply(cmds.get(j)).hash(), copy.apply(cmds.get(j)).hash());
                }
            }
        }
    }

    @Test
    void restoredEngineProducesIdenticalHashesForTheTail() {
        Run r = run(ScenarioGenerator.Profile.MIXED, 11, 2000);
        Engine e = new Engine(r.m());
        for (int i = 0; i < 1000; i++) e.apply(r.commands().get(i));
        Engine restored = Snapshot.of(e).restore(r.m());
        for (int i = 1000; i < r.commands().size(); i++) {
            assertEquals(r.batches().get(i).hash(), restored.apply(r.commands().get(i)).hash(), "seq " + (i + 1));
        }
        assertEquals(r.live().stateDigest(), restored.stateDigest());
    }

    @Test
    void snapshotBytesAreDeterministic() {
        Run a = run(ScenarioGenerator.Profile.CROSSING, 5, 800);
        Run b = run(ScenarioGenerator.Profile.CROSSING, 5, 800);
        assertEquals(Snapshot.of(a.live()).sha256(), Snapshot.of(b.live()).sha256());
    }

    @Test
    void recoveryUsesTheNewestValidSnapshot() {
        Run r = run(ScenarioGenerator.Profile.MIXED, 3, 1500);
        List<Snapshot> snaps = snapshotsAt(r, 300, 900, 1200);
        Snapshot.Recovery rec = Snapshot.recover(r.m(), snaps, r.batches());
        assertNull(rec.hold());
        assertEquals(1200, rec.fromSeq());
        assertEquals(r.batches().size() - 1200, rec.replayed());
        assertEquals(r.live().stateDigest(), rec.engine().stateDigest());
        assertTrue(rec.skipped().isEmpty());
    }

    @Test
    void corruptSnapshotIsSkippedAndAnOlderOneIsUsed() {
        Run r = run(ScenarioGenerator.Profile.MIXED, 4, 1500);
        List<Snapshot> snaps = snapshotsAt(r, 500, 1000);
        Snapshot newest = snaps.get(1);
        Snapshot broken = new Snapshot(newest.runId(), newest.seq(), newest.lastHash(), newest.stateDigest(),
                newest.body().replace("\"seq\"", "\"seQ\""), newest.sha256());
        Snapshot.Recovery rec = Snapshot.recover(r.m(), List.of(snaps.get(0), broken), r.batches());
        assertEquals(500, rec.fromSeq());
        assertEquals(1, rec.skipped().size());
        assertTrue(rec.skipped().get(0).contains("checksum"));
        assertEquals(r.live().stateDigest(), rec.engine().stateDigest());
    }

    @Test
    void snapshotWithRecomputedChecksumButWrongDigestIsRejected() {
        Run r = run(ScenarioGenerator.Profile.CROSSING, 2, 700);
        Snapshot s = snapshotsAt(r, 600).get(0);
        Snapshot forged = new Snapshot(s.runId(), s.seq(), s.lastHash(), "0".repeat(64), s.body(), s.sha256());
        assertThrows(IllegalArgumentException.class, () -> forged.restore(r.m()));
        Snapshot.Recovery rec = Snapshot.recover(r.m(), List.of(forged), r.batches());
        assertEquals(0, rec.fromSeq(), "falls back to genesis");
        assertEquals(r.live().stateDigest(), rec.engine().stateDigest());
    }

    @Test
    void snapshotThatDoesNotMatchTheJournalIsIgnored() {
        Run r = run(ScenarioGenerator.Profile.MIXED, 8, 600);
        Run other = run(ScenarioGenerator.Profile.MIXED, 9, 600);
        Snapshot foreign = snapshotsAt(other, 300).get(0);
        Snapshot.Recovery rec = Snapshot.recover(r.m(), List.of(foreign), r.batches());
        assertEquals(0, rec.fromSeq());
        assertFalse(rec.skipped().isEmpty());
        assertEquals(r.live().stateDigest(), rec.engine().stateDigest());
    }

    @Test
    void snapshotBeyondTheHeadIsIgnored() {
        Run r = run(ScenarioGenerator.Profile.PASSIVE, 1, 400);
        Snapshot s = snapshotsAt(r, 400).get(0);
        Snapshot.Recovery rec = Snapshot.recover(r.m(), List.of(s), r.batches().subList(0, 200));
        assertEquals(0, rec.fromSeq());
        assertTrue(rec.skipped().get(0).contains("beyond"));
    }

    @Test
    void tamperedJournalTailPutsTheRunOnHold() {
        Run r = run(ScenarioGenerator.Profile.CROSSING, 6, 500);
        List<Batch> bs = new ArrayList<>(r.batches());
        Batch b = bs.get(400);
        bs.set(400, new Batch(b.runId(), b.seq(), b.prevHash(), b.command(), b.outcome(), b.events(), b.deltas(), "f".repeat(64)));
        Snapshot.Recovery rec = Snapshot.recover(r.m(), snapshotsAt(r, 100), bs);
        assertNotNull(rec.hold());
        assertTrue(rec.hold().contains("seq " + b.seq()));
    }

    @Test
    void genesisSnapshotRoundTrips() {
        Manifest m = Fixtures.demo("demo-snap");
        Engine e = new Engine(m);
        Engine r = Snapshot.of(e).restore(m);
        assertEquals(e.stateDigest(), r.stateDigest());
        assertEquals(0, r.seq());
    }

    @Test
    void recoveryViewHasTheFields() {
        Run r = run(ScenarioGenerator.Profile.PASSIVE, 2, 300);
        var view = Snapshot.recover(r.m(), snapshotsAt(r, 200), r.batches()).toView();
        assertEquals("200", view.get("fromSeq"));
        assertEquals("200", view.get("snapshotSeq"));
        assertNull(view.get("hold"));
    }

    static List<Snapshot> snapshotsAt(Run r, long... seqs) {
        Engine e = new Engine(r.m());
        List<Snapshot> out = new ArrayList<>();
        int k = 0;
        for (Command c : r.commands()) {
            e.apply(c);
            if (k < seqs.length && e.seq() == seqs[k]) {
                out.add(Snapshot.of(e));
                k++;
            }
        }
        return out;
    }
}
