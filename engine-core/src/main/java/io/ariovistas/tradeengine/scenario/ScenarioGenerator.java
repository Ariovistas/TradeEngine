package io.ariovistas.tradeengine.scenario;

import io.ariovistas.tradeengine.core.Canon;
import io.ariovistas.tradeengine.core.Command;
import io.ariovistas.tradeengine.core.Instrument;
import io.ariovistas.tradeengine.core.Manifest;
import io.ariovistas.tradeengine.core.Side;
import io.ariovistas.tradeengine.core.Tif;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Builds a reproducible synthetic command trace from a manifest, a profile and a seed. The whole
 * trace is generated (and hashed) before it runs, so the same inputs always give the same commands.
 */
public final class ScenarioGenerator {
    private ScenarioGenerator() {}

    public static final int MAX_COMMANDS = 1_000_000;

    public enum Profile {
        /** Mostly non-crossing quotes that build depth; some cancels. */
        PASSIVE(85, 15, 0, -10, -1, 1, 10),
        /** Overlapping buy and sell prices, so most orders trade. */
        CROSSING(90, 5, 5, -5, 5, -5, 5),
        /** Many cancels and replaces against a shallow book. */
        CANCEL_HEAVY(50, 40, 10, -6, 3, -3, 6),
        /** A blend of the others. */
        MIXED(75, 15, 10, -6, 4, -4, 6),
        /** Bursts of large, aggressive orders that sweep several levels at once. */
        BURST(92, 4, 4, -4, 8, -8, 4, 60, 0),
        /** Four in five orders land on the first instrument, so one book runs hot. */
        HOTSPOT(75, 15, 10, -6, 4, -4, 6, 20, 80);

        final int newWeight;
        final int cancelWeight;
        final int replaceWeight;
        final int buyLo;
        final int buyHi;
        final int sellLo;
        final int sellHi;
        /** Largest lots per order before the instrument cap. */
        final int lotCap;
        /** Percent of new orders forced onto the first instrument (0 = uniform, and no extra draw). */
        final int hotspotPct;

        Profile(int n, int c, int r, int buyLo, int buyHi, int sellLo, int sellHi) {
            this(n, c, r, buyLo, buyHi, sellLo, sellHi, 20, 0);
        }

        Profile(int n, int c, int r, int buyLo, int buyHi, int sellLo, int sellHi, int lotCap, int hotspotPct) {
            this.lotCap = lotCap;
            this.hotspotPct = hotspotPct;
            this.newWeight = n;
            this.cancelWeight = c;
            this.replaceWeight = r;
            this.buyLo = buyLo;
            this.buyHi = buyHi;
            this.sellLo = sellLo;
            this.sellHi = sellHi;
        }

        public static Profile parse(String s) {
            return valueOf(s.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        }
    }

    public record Trace(Profile profile, long seed, long startSeq, List<Command> commands, String hash) {}

    private record Placed(String orderId, String accountId, Side side, Instrument instrument) {}

    /**
     * @param startSeq the run's head sequence before the first generated command, so generated
     *                 cancels can name order ids that will exist
     */
    public static Trace generate(Manifest m, Profile p, long seed, int count, boolean activateFirst, long startSeq) {
        if (count < 1 || count > MAX_COMMANDS) throw new IllegalArgumentException("commands must be 1.." + MAX_COMMANDS);
        SplitMix64 rng = new SplitMix64(seed);
        List<Command> out = new ArrayList<>(count + 1);
        List<Placed> placed = new ArrayList<>();
        if (activateFirst) out.add(new Command.Lifecycle(Command.Lifecycle.Action.ACTIVATE));
        List<Instrument> instruments = m.instruments();
        int total = p.newWeight + p.cancelWeight + p.replaceWeight;
        while (out.size() < count + (activateFirst ? 1 : 0)) {
            long seq = startSeq + out.size() + 1;
            int roll = rng.nextInt(total);
            if (roll >= p.newWeight && !placed.isEmpty()) {
                Placed target = placed.get(rng.nextInt(placed.size()));
                if (roll < p.newWeight + p.cancelWeight) {
                    out.add(new Command.Cancel(target.accountId, target.orderId));
                } else {
                    Instrument ins = target.instrument;
                    long price = price(rng, p, ins, target.side, instruments.indexOf(ins));
                    out.add(new Command.Replace(target.accountId, target.orderId, price, lots(rng, p, ins), tif(rng)));
                    placed.add(new Placed(m.runId() + ":" + seq, target.accountId, target.side, ins));
                }
                continue;
            }
            String account = m.accounts().get(rng.nextInt(m.accounts().size())).accountId();
            int idx = rng.nextInt(instruments.size());
            if (p.hotspotPct > 0 && rng.nextInt(100) < p.hotspotPct) idx = 0;
            Instrument ins = instruments.get(idx);
            Side side = rng.nextInt(2) == 0 ? Side.BUY : Side.SELL;
            out.add(new Command.NewOrder(account, ins.symbol(), side, price(rng, p, ins, side, idx), lots(rng, p, ins), tif(rng)));
            placed.add(new Placed(m.runId() + ":" + seq, account, side, ins));
        }
        List<Object> canon = new ArrayList<>();
        out.forEach(c -> canon.add(c.toCanon()));
        String hash = Canon.hash(Canon.map("generator", "tradeengine-scenario", "prngVersion", (long) SplitMix64.VERSION,
                "profile", p.name(), "seed", seed, "startSeq", startSeq, "manifestHash", m.hash(), "commands", canon));
        return new Trace(p, seed, startSeq, List.copyOf(out), hash);
    }

    private static long price(SplitMix64 rng, Profile p, Instrument ins, Side side, int index) {
        long mid = 100 + 50L * index;
        return side == Side.BUY ? mid + rng.between(p.buyLo, p.buyHi) : mid + rng.between(p.sellLo, p.sellHi);
    }

    private static long lots(SplitMix64 rng, Profile p, Instrument ins) {
        return rng.between(1, Math.min(p.lotCap, ins.maxLots()));
    }

    private static Tif tif(SplitMix64 rng) {
        return rng.nextInt(100) < 15 ? Tif.IOC : Tif.GTC;
    }
}
