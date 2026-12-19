package io.ariovistas.tradeengine.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Synthetic fixtures. No real symbols, accounts or market data. */
public final class Fixtures {
    private Fixtures() {}

    /** The plan's walkthrough: A has 1000 cash, B has 10 shares of SIM-A; one share per lot, one unit per tick. */
    public static Manifest demo(String runId) {
        return new Manifest(runId, 1, List.of(new Instrument("SIM-A", 1, 1, 1000)), List.of(
                new AccountSpec("A", 1000, new TreeMap<>()),
                new AccountSpec("B", 0, new TreeMap<>(Map.of("SIM-A", 10L)))));
    }

    /** A bigger laboratory: three instruments with different tick values and lot sizes, eight accounts. */
    public static Manifest lab(String runId) {
        List<Instrument> ins = List.of(
                new Instrument("SIM-A", 1, 1, 1000),
                new Instrument("SIM-B", 5, 10, 500),
                new Instrument("SIM-C", 2, 100, 200));
        List<AccountSpec> accounts = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            accounts.add(new AccountSpec(String.format("P%02d", i), 50_000_000L,
                    new TreeMap<>(Map.of("SIM-A", 20_000L, "SIM-B", 50_000L, "SIM-C", 200_000L))));
        }
        return new Manifest(runId, 42, ins, accounts);
    }

    public static Manifest byName(String fixture, String runId) {
        return switch (fixture) {
            case "demo" -> demo(runId);
            case "lab" -> lab(runId);
            default -> throw new ManifestException("unknown fixture '" + fixture + "' (use demo or lab)");
        };
    }
}
