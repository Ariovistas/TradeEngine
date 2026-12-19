package io.ariovistas.tradeengine.scenario;

import io.ariovistas.tradeengine.core.Fixtures;
import io.ariovistas.tradeengine.core.Manifest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ScenarioGeneratorTest {

    @Test
    void sameSeedSameTraceDifferentSeedDifferentTrace() {
        Manifest m = Fixtures.lab("lab-01");
        var a = ScenarioGenerator.generate(m, ScenarioGenerator.Profile.MIXED, 7, 500, true, 0);
        var b = ScenarioGenerator.generate(m, ScenarioGenerator.Profile.MIXED, 7, 500, true, 0);
        var c = ScenarioGenerator.generate(m, ScenarioGenerator.Profile.MIXED, 8, 500, true, 0);
        assertEquals(a.hash(), b.hash());
        assertEquals(a.commands(), b.commands());
        assertNotEquals(a.hash(), c.hash());
        assertEquals(501, a.commands().size(), "activate plus 500 generated commands");
    }

    @Test
    void splitMixIsStable() {
        SplitMix64 r = new SplitMix64(1);
        long first = r.nextLong();
        assertEquals(first, new SplitMix64(1).nextLong());
        assertNotEquals(first, new SplitMix64(2).nextLong());
    }

    @Test
    void profileNamesParse() {
        assertEquals(ScenarioGenerator.Profile.CANCEL_HEAVY, ScenarioGenerator.Profile.parse("cancel-heavy"));
        assertThrows(IllegalArgumentException.class, () -> ScenarioGenerator.Profile.parse("chaos"));
    }

    /** Pinned so new profiles never change the traces of the profiles that shipped in the beta. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "PASSIVE, 37ecad0c75f6cf49dfb475fdc674ab71c85b2a19cbe7574a6b310e9acbb0d957",
            "CROSSING, 368bb38e210b016662ba53bbef30ce8b0a6b9fb9344722d174074123e699e2ad",
            "CANCEL_HEAVY, e46adcdb5e7bc3659b570ccc8ec0619fa8ddd30f986f2c5de0de5b341dc1f818",
            "MIXED, 57e623cf551663a1afaafb400b906751f1576c0e32f3c598c5a1d71a42c0357c",
            "BURST, ff514ba5a010564bba189b11ab18100c72ae2021a6b07e4f728f5fe55377acb5",
            "HOTSPOT, 4cc2c9f41ceff5c87dbed2214979d1e8733edd924c50df2da305a47e881c9c9a"})
    void traceHashesArePinned(ScenarioGenerator.Profile p, String hash) {
        assertEquals(hash, ScenarioGenerator.generate(Fixtures.lab("lab-01"), p, 42, 1000, true, 0).hash());
    }

    @Test
    void hotspotConcentratesOnTheFirstInstrument() {
        var t = ScenarioGenerator.generate(Fixtures.lab("lab-01"), ScenarioGenerator.Profile.HOTSPOT, 3, 5000, false, 0);
        long first = t.commands().stream().filter(c -> c instanceof io.ariovistas.tradeengine.core.Command.NewOrder n
                && n.symbol().equals("SIM-A")).count();
        long all = t.commands().stream().filter(c -> c instanceof io.ariovistas.tradeengine.core.Command.NewOrder).count();
        assertTrue(first > all * 0.8, first + " of " + all);
    }

    @Test
    void burstUsesLargerOrders() {
        var burst = ScenarioGenerator.generate(Fixtures.lab("lab-01"), ScenarioGenerator.Profile.BURST, 3, 3000, false, 0);
        var mixed = ScenarioGenerator.generate(Fixtures.lab("lab-01"), ScenarioGenerator.Profile.MIXED, 3, 3000, false, 0);
        assertTrue(maxLots(burst) > 20);
        assertTrue(maxLots(mixed) <= 20);
    }

    private static long maxLots(ScenarioGenerator.Trace t) {
        return t.commands().stream().filter(c -> c instanceof io.ariovistas.tradeengine.core.Command.NewOrder)
                .mapToLong(c -> ((io.ariovistas.tradeengine.core.Command.NewOrder) c).lots()).max().orElse(0);
    }

    @Test
    void commandCountIsBounded() {
        Manifest m = Fixtures.lab("lab-01");
        assertThrows(IllegalArgumentException.class, () -> ScenarioGenerator.generate(m, ScenarioGenerator.Profile.MIXED, 1, 0, true, 0));
        assertThrows(IllegalArgumentException.class,
                () -> ScenarioGenerator.generate(m, ScenarioGenerator.Profile.MIXED, 1, ScenarioGenerator.MAX_COMMANDS + 1, true, 0));
    }

    @Test
    void startSeqShiftsGeneratedOrderIds() {
        Manifest m = Fixtures.lab("lab-01");
        var a = ScenarioGenerator.generate(m, ScenarioGenerator.Profile.CANCEL_HEAVY, 4, 200, false, 0);
        var b = ScenarioGenerator.generate(m, ScenarioGenerator.Profile.CANCEL_HEAVY, 4, 200, false, 100);
        assertNotEquals(a.hash(), b.hash());
    }
}
