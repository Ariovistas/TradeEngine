package io.ariovistas.tradeengine.reference;

import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Command;
import io.ariovistas.tradeengine.core.Engine;
import io.ariovistas.tradeengine.core.Event;
import io.ariovistas.tradeengine.core.Instrument;
import io.ariovistas.tradeengine.core.Manifest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Runs the same commands through the engine and the oracle and reports the first divergence. */
public final class Differential {
    private Differential() {}

    public record Result(int commands, int trades, String divergence) {
        public boolean agrees() {
            return divergence == null;
        }
    }

    public static Result run(Manifest manifest, List<Command> commands, boolean checkInvariantsEveryStep) {
        Engine engine = new Engine(manifest);
        ReferenceMatcher oracle = new ReferenceMatcher(manifest);
        int trades = 0;
        for (int i = 0; i < commands.size(); i++) {
            Command c = commands.get(i);
            Batch b = engine.apply(c);
            List<String> mine = new ArrayList<>();
            for (Event e : b.events()) {
                mine.add(e.line());
                if (e.type().equals("TradeExecuted")) trades++;
            }
            List<String> theirs = oracle.apply(c);
            if (!mine.equals(theirs)) {
                return new Result(i + 1, trades, "seq " + b.seq() + " events differ\n  engine: " + mine + "\n  oracle: " + theirs);
            }
            if (checkInvariantsEveryStep) {
                List<String> bad = engine.checkInvariants();
                if (!bad.isEmpty()) return new Result(i + 1, trades, "seq " + b.seq() + " invariant: " + bad);
            }
        }
        Map<String, String> engineBalances = balances(engine, manifest);
        Map<String, String> oracleBalances = oracle.balances();
        if (!engineBalances.equals(oracleBalances)) {
            return new Result(commands.size(), trades, "final balances differ");
        }
        return new Result(commands.size(), trades, null);
    }

    public static Map<String, String> balances(Engine e, Manifest m) {
        Map<String, String> out = new TreeMap<>();
        m.accounts().forEach(a -> {
            String id = a.accountId();
            out.put(id + "|CASH|available", Long.toString(e.cashAvailable(id)));
            out.put(id + "|CASH|reserved", Long.toString(e.cashReserved(id)));
            for (Instrument i : m.instruments()) {
                out.put(id + "|" + i.symbol() + "|available", Long.toString(e.sharesAvailable(id, i.symbol())));
                out.put(id + "|" + i.symbol() + "|reserved", Long.toString(e.sharesReserved(id, i.symbol())));
            }
        });
        return out;
    }
}
