package io.ariovistas.tradeengine.cli;

import io.ariovistas.tradeengine.audit.Auditor;
import io.ariovistas.tradeengine.audit.Journal;
import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Command;
import io.ariovistas.tradeengine.core.Engine;
import io.ariovistas.tradeengine.core.Event;
import io.ariovistas.tradeengine.core.Fixtures;
import io.ariovistas.tradeengine.core.LedgerDelta;
import io.ariovistas.tradeengine.core.Manifest;
import io.ariovistas.tradeengine.core.Side;
import io.ariovistas.tradeengine.core.Tif;
import io.ariovistas.tradeengine.reference.Differential;
import io.ariovistas.tradeengine.scenario.ScenarioGenerator;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Command-line runner for the pure engine. No server, database or network needed. */
public final class Main {

    private static final String BANNER = "SIMULATION ONLY: synthetic instruments and accounts, no real money or market data.";

    public static void main(String[] args) throws IOException {
        String cmd = args.length == 0 ? "help" : args[0];
        Map<String, String> opt = options(args);
        int code = switch (cmd) {
            case "demo" -> demo(opt);
            case "scenario" -> scenario(opt);
            case "oracle" -> oracle(opt);
            case "audit" -> audit(args.length > 1 ? args[1] : null);
            case "snapshot" -> snapshot(opt);
            case "bundle" -> bundle(opt);
            case "verify-bundle" -> verifyBundle(args.length > 1 ? args[1] : null);
            case "market" -> market(opt);
            case "bench" -> bench(opt);
            default -> help();
        };
        System.exit(code);
    }

    private static int help() {
        System.out.println("""
                TradeEngine core CLI
                  demo      [--journal FILE]   the plan's worked example: sell 4 @100, buy 6 @105, cancel
                  scenario  [--profile mixed|passive|crossing|cancel-heavy|burst|hotspot] [--seed N] [--commands N]
                            [--fixture lab|demo] [--journal FILE]   seeded synthetic run + audit
                  oracle    [--seeds N] [--commands N]   compare the engine with the slow reference oracle
                  audit     FILE                         independently verify an exported journal
                  snapshot  [--commands N] [--every N] [--profile P] [--seed N]
                            take snapshots during a run, restore each one, replay the tail, compare digests
                  bundle    [--commands N] [--profile P] [--seed N] [--out FILE]   write an evidence bundle (zip)
                  verify-bundle FILE                     check every checksum in a bundle and re-audit its journal
                  market    [--commands N] [--profile P] [--seed N] [--symbol S] [--levels N]
                            rebuild public depth from committed batches only and compare with the engine
                  bench     [--commands N] [--profile P] [--seed N] [--rate N]
                            in-memory latency percentiles (open loop when --rate is set; not a durable benchmark)
                """);
        return 0;
    }

    // ------------------------------------------------------------------ demo

    private static int demo(Map<String, String> opt) throws IOException {
        Manifest m = Fixtures.demo("demo-01");
        Engine e = new Engine(m);
        List<Batch> batches = new ArrayList<>();
        System.out.println("TradeEngine demo, run demo-01. " + BANNER);
        System.out.println("Fixture: A has 1000 cash, B has 10 SIM-A shares. One share per lot, one minor unit per tick.\n");

        Ledger ledger = new Ledger(e, m);
        System.out.printf("%-22s %14s %13s %12s %15s%n", "Step", "A available", "A reserved", "B cash", "B shares (A/R)");
        ledger.row("Genesis");

        batches.add(e.apply(new Command.Lifecycle(Command.Lifecycle.Action.ACTIVATE)));
        Batch sell = e.apply(new Command.NewOrder("B", "SIM-A", Side.SELL, 100, 4, Tif.GTC));
        batches.add(sell);
        ledger.apply(sell.deltas());
        ledger.row("B sells 4 @100");

        Batch buy = e.apply(new Command.NewOrder("A", "SIM-A", Side.BUY, 105, 6, Tif.GTC));
        batches.add(buy);
        ledger.apply(buy.deltas().subList(0, 2));                    // the reservation step
        ledger.row("A buys 6 @105");
        ledger.apply(buy.deltas().subList(2, buy.deltas().size())); // the fill
        ledger.row("Fill 4 @100");

        String buyId = buy.events().get(0).get("orderId");
        Batch cancel = e.apply(new Command.Cancel("A", buyId));
        batches.add(cancel);
        ledger.apply(cancel.deltas());
        ledger.row("A cancels remaining 2");

        System.out.println("\nEvents committed for A's buy (seq " + buy.seq() + "):");
        for (Event ev : buy.events()) System.out.println("  " + ev.index() + "  " + ev.line());
        System.out.println("\nWhy 390 and 210: A reserved 6 x 105 = 630. Four shares traded at the resting price 100,");
        System.out.println("so 4 x 105 = 420 left the reserve, 400 went to B and the 20 of price improvement came back.");

        Batch again = e.apply(new Command.Cancel("A", buyId));
        batches.add(again);
        System.out.println("\nCancel again with a new command: " + again.outcome() + " ("
                + again.events().get(0).get("reason") + "), nothing released twice.");

        Auditor.Report r = Auditor.audit(m, batches);
        System.out.println("\nAudit: " + (r.ok() ? "OK" : "FAILED " + r.findings()));
        System.out.println("  total cash " + r.totals().get("CASH") + " (genesis " + r.genesisTotals().get("CASH") + "), "
                + "total SIM-A " + r.totals().get("SIM-A") + " (genesis " + r.genesisTotals().get("SIM-A") + ")");
        System.out.println("  head seq " + r.headSeq() + ", last hash " + r.lastHash().substring(0, 16) + "...");
        System.out.println("  replay digest " + shortHash(r.replayDigest()) + " live digest "
                + shortHash(e.stateDigest()) + " " + (e.stateDigest().equals(r.replayDigest()) ? "(match)" : "(MISMATCH)"));
        writeJournal(opt, new Journal(m, batches));
        return r.ok() && e.stateDigest().equals(r.replayDigest()) ? 0 : 1;
    }

    /** Tiny long-based balance view for printing the walkthrough table from ledger deltas. */
    private static final class Ledger {
        final Map<String, Long> v = new HashMap<>();

        Ledger(Engine e, Manifest m) {
            m.accounts().forEach(a -> {
                v.put(a.accountId() + "|CASH|available", a.cash());
                a.shares().forEach((s, n) -> v.put(a.accountId() + "|" + s + "|available", n));
            });
        }

        void apply(List<LedgerDelta> deltas) {
            for (LedgerDelta d : deltas) v.merge(d.accountId() + "|" + d.asset() + "|" + d.bucket(), d.delta(), Long::sum);
        }

        long g(String k) {
            return v.getOrDefault(k, 0L);
        }

        void row(String step) {
            System.out.printf("%-22s %14d %13d %12d %15s%n", step, g("A|CASH|available"), g("A|CASH|reserved"),
                    g("B|CASH|available"), g("B|SIM-A|available") + " / " + g("B|SIM-A|reserved"));
        }
    }

    // ------------------------------------------------------------------ scenario

    private static int scenario(Map<String, String> opt) throws IOException {
        String fixture = opt.getOrDefault("fixture", "lab");
        Manifest m = Fixtures.byName(fixture, fixture + "-" + opt.getOrDefault("seed", "42"));
        ScenarioGenerator.Profile p = ScenarioGenerator.Profile.parse(opt.getOrDefault("profile", "mixed"));
        long seed = Long.parseLong(opt.getOrDefault("seed", "42"));
        int count = Integer.parseInt(opt.getOrDefault("commands", "10000"));
        ScenarioGenerator.Trace t = ScenarioGenerator.generate(m, p, seed, count, true, 0);
        System.out.println("TradeEngine scenario. " + BANNER);
        System.out.println("run " + m.runId() + ", profile " + p + ", seed " + seed + ", " + t.commands().size()
                + " commands, trace hash " + t.hash().substring(0, 16) + "...");

        Engine e = new Engine(m);
        List<Batch> batches = new ArrayList<>(t.commands().size());
        long start = System.nanoTime();
        for (Command c : t.commands()) batches.add(e.apply(c));
        long nanos = System.nanoTime() - start;

        Map<String, Integer> reasons = new LinkedHashMap<>();
        for (Batch b : batches) {
            for (Event ev : b.events()) {
                if (ev.type().endsWith("Rejected")) reasons.merge(ev.get("reason"), 1, Integer::sum);
            }
        }
        Auditor.Report r = Auditor.audit(m, batches);
        System.out.printf("accepted %d, rejected %d, trades %d, open orders at end %d%n", r.accepted(), r.rejected(),
                r.trades(), e.openOrderCount());
        if (!reasons.isEmpty()) System.out.println("rejections by reason: " + reasons);
        System.out.printf("engine-only time %.1f ms (%.0f commands/s on this machine, in memory, no durability;"
                + " not a benchmark)%n", nanos / 1e6, t.commands().size() / (nanos / 1e9));
        System.out.println("audit: " + (r.ok() ? "OK" : "FAILED " + r.findings()) + ", replay digest "
                + shortHash(r.replayDigest()));
        writeJournal(opt, new Journal(m, batches));
        return r.ok() ? 0 : 1;
    }

    // ------------------------------------------------------------------ oracle

    private static int oracle(Map<String, String> opt) {
        int seeds = Integer.parseInt(opt.getOrDefault("seeds", "20"));
        int commands = Integer.parseInt(opt.getOrDefault("commands", "2000"));
        System.out.println("Differential check: fast engine vs slow BigInteger reference oracle.");
        int failures = 0;
        long trades = 0;
        for (ScenarioGenerator.Profile p : ScenarioGenerator.Profile.values()) {
            for (int s = 1; s <= seeds; s++) {
                Manifest m = Fixtures.lab("oracle-" + s);
                ScenarioGenerator.Trace t = ScenarioGenerator.generate(m, p, s, commands, true, 0);
                Differential.Result r = Differential.run(m, t.commands(), false);
                trades += r.trades();
                if (!r.agrees()) {
                    failures++;
                    System.out.println("  DIVERGENCE profile " + p + " seed " + s + ": " + r.divergence());
                }
            }
            System.out.printf("  %-13s %d seeds x %d commands: %s%n", p, seeds, commands, failures == 0 ? "agree" : "see above");
        }
        System.out.println(failures == 0 ? "All traces agree (" + trades + " trades compared event by event)."
                : failures + " trace(s) diverged.");
        return failures == 0 ? 0 : 1;
    }

    // ------------------------------------------------------------------ audit

    private static int audit(String file) throws IOException {
        if (file == null) {
            System.err.println("usage: audit FILE");
            return 2;
        }
        Journal j = Journal.parse(Files.readString(Path.of(file), StandardCharsets.UTF_8));
        Auditor.Report r = Auditor.audit(j);
        System.out.println("run " + r.runId() + ": " + r.commands() + " batches, " + r.trades() + " trades");
        System.out.println("totals " + r.totals() + " (genesis " + r.genesisTotals() + ")");
        System.out.println("replay digest " + r.replayDigest());
        if (r.ok()) {
            System.out.println("AUDIT OK");
            return 0;
        }
        System.out.println("AUDIT FAILED");
        r.findings().forEach(f -> System.out.println("  - " + f));
        return 1;
    }

    // ------------------------------------------------------------------ snapshot

    private static int snapshot(Map<String, String> opt) {
        Manifest m = Fixtures.lab("snap-" + opt.getOrDefault("seed", "7"));
        Run run = run(m, opt, "mixed", "20000");
        int every = Integer.parseInt(opt.getOrDefault("every", "2500"));
        System.out.println("Snapshot and recovery check. " + BANNER);
        Engine live = new Engine(m);
        List<io.ariovistas.tradeengine.core.Snapshot> snaps = new ArrayList<>();
        for (int i = 0; i < run.batches.size(); i++) {
            live.apply(run.commands.get(i));
            if ((i + 1) % every == 0) snaps.add(io.ariovistas.tradeengine.core.Snapshot.of(live));
        }
        int bad = 0;
        for (io.ariovistas.tradeengine.core.Snapshot s : snaps) {
            long t0 = System.nanoTime();
            var rec = io.ariovistas.tradeengine.core.Snapshot.recover(m, List.of(s), run.batches);
            double ms = (System.nanoTime() - t0) / 1e6;
            boolean same = rec.engine() != null && rec.engine().stateDigest().equals(live.stateDigest());
            if (!same) bad++;
            System.out.printf("  snapshot @%-6d %7d bytes  replayed %6d batches  %6.1f ms  %s%n", s.seq(), s.body().length(),
                    rec.replayed(), ms, same ? "digest match" : "MISMATCH " + rec.hold());
        }
        long t0 = System.nanoTime();
        var genesis = io.ariovistas.tradeengine.core.Snapshot.recover(m, List.of(), run.batches);
        System.out.printf("  genesis replay        replayed %6d batches  %6.1f ms  %s%n", genesis.replayed(),
                (System.nanoTime() - t0) / 1e6, genesis.engine().stateDigest().equals(live.stateDigest()) ? "digest match" : "MISMATCH");
        System.out.println(bad == 0 ? "All snapshots restore to the live state." : bad + " snapshot(s) did not match.");
        return bad == 0 ? 0 : 1;
    }

    // ------------------------------------------------------------------ evidence bundle

    private static int bundle(Map<String, String> opt) throws IOException {
        Manifest m = Fixtures.lab("bundle-" + opt.getOrDefault("seed", "42"));
        Run run = run(m, opt, "mixed", "5000");
        byte[] zip = io.ariovistas.tradeengine.audit.EvidenceBundle.build(new Journal(m, run.batches),
                List.of(new io.ariovistas.tradeengine.audit.EvidenceBundle.Action("cli", "cli", "bundle", "generated")));
        String out = opt.getOrDefault("out", m.runId() + "-evidence.zip");
        Files.write(Path.of(out), zip);
        var v = io.ariovistas.tradeengine.audit.EvidenceBundle.verify(zip);
        System.out.println("Evidence bundle for run " + m.runId() + " written to " + out + " (" + zip.length + " bytes). " + BANNER);
        System.out.println("self-check: " + (v.ok() ? "OK" : "FAILED " + v.findings()) + ", " + v.files() + " files, head seq "
                + v.headSeq());
        return v.ok() ? 0 : 1;
    }

    private static int verifyBundle(String file) throws IOException {
        if (file == null) {
            System.err.println("usage: verify-bundle FILE");
            return 2;
        }
        var v = io.ariovistas.tradeengine.audit.EvidenceBundle.verify(Files.readAllBytes(Path.of(file)));
        System.out.println("run " + v.runId() + ", head seq " + v.headSeq() + ", " + v.files() + " files checked");
        System.out.println("replay digest " + v.replayDigest());
        if (v.ok()) {
            System.out.println("BUNDLE OK");
            return 0;
        }
        System.out.println("BUNDLE FAILED");
        v.findings().forEach(f -> System.out.println("  - " + f));
        return 1;
    }

    // ------------------------------------------------------------------ market data

    private static int market(Map<String, String> opt) {
        Manifest m = Fixtures.lab("market-" + opt.getOrDefault("seed", "3"));
        Run run = run(m, opt, "passive", "3000");
        Engine e = new Engine(m);
        io.ariovistas.tradeengine.market.MarketView view = new io.ariovistas.tradeengine.market.MarketView(m, 200);
        String symbol = opt.getOrDefault("symbol", m.instruments().get(0).symbol());
        int levels = Integer.parseInt(opt.getOrDefault("levels", "5"));
        int mismatches = 0;
        for (Command c : run.commands) {
            Batch b = e.apply(c);
            view.apply(b);
            for (var ins : m.instruments()) {
                if (!view.depth(ins.symbol(), 50).equals(e.depth(ins.symbol(), 50))) mismatches++;
            }
        }
        System.out.println("Public depth rebuilt from " + run.commands.size() + " committed batches. " + BANNER);
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) view.depth(symbol, levels);
        System.out.println(symbol + " top " + levels + " levels (price ticks, lots, orders):");
        printLevels("  asks", d.get("asks"), true);
        printLevels("  bids", d.get("bids"), false);
        System.out.println("trades on tape: " + view.tradeCount() + ", projection seq " + view.seq());
        System.out.println(mismatches == 0 ? "Projection equals engine depth after every batch."
                : mismatches + " depth mismatch(es) between projection and engine.");
        return mismatches == 0 ? 0 : 1;
    }

    @SuppressWarnings("unchecked")
    private static void printLevels(String label, Object levels, boolean reverse) {
        List<Object> ls = new ArrayList<>((List<Object>) levels);
        if (reverse) java.util.Collections.reverse(ls);
        for (Object o : ls) System.out.println(label + "  " + o);
    }

    // ------------------------------------------------------------------ bench

    private static int bench(Map<String, String> opt) {
        Manifest m = Fixtures.lab("bench-" + opt.getOrDefault("seed", "1"));
        Run run = run(m, opt, "mixed", "200000");
        long rate = Long.parseLong(opt.getOrDefault("rate", "0"));
        // warm up on a throwaway engine so the JIT has compiled the hot paths
        Engine warm = new Engine(Fixtures.lab("warm"));
        for (Command c : ScenarioGenerator.generate(Fixtures.lab("warm"), ScenarioGenerator.Profile.MIXED, 9, 50_000, true, 0).commands()) {
            warm.apply(c);
        }
        Engine e = new Engine(m);
        long[] lat = new long[run.commands.size()];
        long start = System.nanoTime();
        for (int i = 0; i < run.commands.size(); i++) {
            long intended = rate > 0 ? start + (long) (i * (1e9 / rate)) : System.nanoTime();
            if (rate > 0) while (System.nanoTime() < intended) Thread.onSpinWait();
            e.apply(run.commands.get(i));
            lat[i] = System.nanoTime() - intended; // open loop: measured from the intended send time
        }
        double secs = (System.nanoTime() - start) / 1e9;
        java.util.Arrays.sort(lat);
        System.out.println("In-memory engine latency. " + BANNER);
        System.out.printf("commands %d, %s, %.0f commands/s%n", lat.length, rate > 0 ? "open loop at " + rate + "/s" : "closed loop",
                lat.length / secs);
        System.out.printf("p50 %s  p95 %s  p99 %s  p99.9 %s  max %s%n", us(lat, 0.50), us(lat, 0.95), us(lat, 0.99), us(lat, 0.999),
                us(lat, 1.0));
        System.out.println("Durable throughput is lower: the service commits every batch to the journal (see docs/benchmarks.md).");
        return 0;
    }

    private static String us(long[] sorted, double q) {
        int i = (int) Math.min(sorted.length - 1, Math.max(0, Math.ceil(q * sorted.length) - 1));
        return String.format(java.util.Locale.ROOT, "%.1fus", sorted[i] / 1e3);
    }

    private record Run(List<Command> commands, List<Batch> batches) {}

    private static Run run(Manifest m, Map<String, String> opt, String defProfile, String defCommands) {
        ScenarioGenerator.Profile p = ScenarioGenerator.Profile.parse(opt.getOrDefault("profile", defProfile));
        long seed = Long.parseLong(opt.getOrDefault("seed", "42"));
        int count = Integer.parseInt(opt.getOrDefault("commands", defCommands));
        List<Command> cmds = ScenarioGenerator.generate(m, p, seed, count, true, 0).commands();
        Engine e = new Engine(m);
        List<Batch> batches = new ArrayList<>(cmds.size());
        for (Command c : cmds) batches.add(e.apply(c));
        return new Run(cmds, batches);
    }

    private static String shortHash(String h) {
        return h == null ? "(none)" : h.substring(0, 16) + "...";
    }

    private static void writeJournal(Map<String, String> opt, Journal j) throws IOException {
        String file = opt.get("journal");
        if (file == null) return;
        Files.writeString(Path.of(file), j.toJsonLines(), StandardCharsets.UTF_8);
        System.out.println("journal written to " + file);
    }

    private static Map<String, String> options(String[] args) {
        Map<String, String> m = new HashMap<>();
        for (int i = 1; i < args.length; i++) {
            if (args[i].startsWith("--") && i + 1 < args.length) {
                m.put(args[i].substring(2), args[i + 1]);
                i++;
            }
        }
        return m;
    }
}
