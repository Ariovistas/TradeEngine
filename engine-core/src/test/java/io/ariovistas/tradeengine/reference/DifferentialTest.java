package io.ariovistas.tradeengine.reference;

import io.ariovistas.tradeengine.core.Fixtures;
import io.ariovistas.tradeengine.core.Manifest;
import io.ariovistas.tradeengine.scenario.ScenarioGenerator;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.*;

/** H01 from the plan: the fast book and a slow list-based oracle must emit identical events and balances. */
class DifferentialTest {

    @ParameterizedTest
    @EnumSource(ScenarioGenerator.Profile.class)
    void fastEngineAgreesWithTheSlowOracle(ScenarioGenerator.Profile profile) {
        Manifest m = Fixtures.lab("lab-01");
        int trades = 0;
        for (long seed = 1; seed <= 3; seed++) {
            ScenarioGenerator.Trace t = ScenarioGenerator.generate(m, profile, seed, 600, true, 0);
            Differential.Result r = Differential.run(m, t.commands(), true);
            assertTrue(r.agrees(), () -> profile + " seed diverged: " + r.divergence());
            trades += r.trades();
        }
        if (profile != ScenarioGenerator.Profile.PASSIVE) assertTrue(trades > 0, "profile produced trades");
    }

    @ParameterizedTest
    @EnumSource(ScenarioGenerator.Profile.class)
    void smallDemoBookAgreesToo(ScenarioGenerator.Profile profile) {
        Manifest m = Fixtures.demo("demo-01");
        ScenarioGenerator.Trace t = ScenarioGenerator.generate(m, profile, 99, 400, true, 0);
        Differential.Result r = Differential.run(m, t.commands(), true);
        assertTrue(r.agrees(), r::divergence);
    }
}
