package io.ariovistas.tradeengine.audit;

import io.ariovistas.tradeengine.core.AccountSpec;
import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Canon;
import io.ariovistas.tradeengine.core.Command;
import io.ariovistas.tradeengine.core.Engine;
import io.ariovistas.tradeengine.core.Event;
import io.ariovistas.tradeengine.core.Instrument;
import io.ariovistas.tradeengine.core.LedgerDelta;
import io.ariovistas.tradeengine.core.Manifest;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Independent audit of a committed journal. It does not trust the engine's own balances:
 * <ol>
 *   <li>verifies sequence numbers and the hash chain back to the manifest's genesis hash;</li>
 *   <li>rebuilds every balance from genesis using only the ledger deltas, in BigInteger, and checks
 *       nothing goes negative and total cash and shares never change;</li>
 *   <li>reconstructs open orders from the events and checks every reservation equals what those
 *       orders need;</li>
 *   <li>re-executes every command in a fresh engine and checks each batch hash matches.</li>
 * </ol>
 * Hashes catch accidental corruption. They are not proof against someone rewriting the whole chain.
 */
public final class Auditor {
    private Auditor() {}

    public record Report(boolean ok, String runId, long headSeq, String lastHash, long commands, long accepted,
                         long rejected, long trades, Map<String, String> totals, Map<String, String> genesisTotals,
                         String replayDigest, List<String> findings) {

        public Map<String, Object> toView() {
            return Canon.map("ok", ok, "runId", runId, "headSeq", Long.toString(headSeq), "lastHash", lastHash,
                    "commands", Long.toString(commands), "accepted", Long.toString(accepted),
                    "rejected", Long.toString(rejected), "trades", Long.toString(trades),
                    "totals", new LinkedHashMap<String, Object>(totals),
                    "genesisTotals", new LinkedHashMap<String, Object>(genesisTotals),
                    "replayDigest", replayDigest, "findings", new ArrayList<Object>(findings),
                    "checks", List.of("sequence and hash chain", "BigInteger conservation of cash and shares",
                            "no negative balance after any batch", "reservations equal open orders",
                            "deterministic re-execution of every command"));
        }
    }

    public static Report audit(Journal j) {
        return audit(j.manifest(), j.batches());
    }

    public static Report audit(Manifest manifest, List<Batch> batches) {
        List<String> findings = new ArrayList<>();
        Map<String, Instrument> instruments = new TreeMap<>();
        manifest.instruments().forEach(i -> instruments.put(i.symbol(), i));

        // 1. chain
        String prev = manifest.genesisHash();
        long expected = 1;
        for (Batch b : batches) {
            if (!manifest.runId().equals(b.runId())) findings.add("seq " + b.seq() + ": wrong runId");
            if (b.seq() != expected) findings.add("seq " + b.seq() + ": expected seq " + expected);
            if (!prev.equals(b.prevHash())) findings.add("seq " + b.seq() + ": previous-hash link broken");
            if (!b.computeHash().equals(b.hash())) findings.add("seq " + b.seq() + ": batch hash does not match its contents");
            prev = b.hash();
            expected = b.seq() + 1;
        }

        // 2. BigInteger ledger rebuilt from deltas only
        Map<String, BigInteger> ledger = new TreeMap<>();
        Map<String, BigInteger> genesis = new TreeMap<>();
        for (AccountSpec a : manifest.accounts()) {
            ledger.put(key(a.accountId(), LedgerDelta.CASH, LedgerDelta.AVAILABLE), BigInteger.valueOf(a.cash()));
            ledger.put(key(a.accountId(), LedgerDelta.CASH, LedgerDelta.RESERVED), BigInteger.ZERO);
            genesis.merge(LedgerDelta.CASH, BigInteger.valueOf(a.cash()), BigInteger::add);
            for (String sym : instruments.keySet()) {
                long held = a.shares().getOrDefault(sym, 0L);
                ledger.put(key(a.accountId(), sym, LedgerDelta.AVAILABLE), BigInteger.valueOf(held));
                ledger.put(key(a.accountId(), sym, LedgerDelta.RESERVED), BigInteger.ZERO);
                genesis.merge(sym, BigInteger.valueOf(held), BigInteger::add);
            }
        }
        long accepted = 0;
        long rejected = 0;
        long trades = 0;
        Map<String, OpenOrder> open = new LinkedHashMap<>();
        for (Batch b : batches) {
            if (Batch.ACCEPTED.equals(b.outcome())) accepted++;
            else rejected++;
            for (LedgerDelta d : b.deltas()) {
                String k = key(d.accountId(), d.asset(), d.bucket());
                BigInteger cur = ledger.get(k);
                if (cur == null) {
                    findings.add("seq " + b.seq() + ": delta for unknown balance " + k);
                    continue;
                }
                ledger.put(k, cur.add(BigInteger.valueOf(d.delta())));
            }
            for (Map.Entry<String, BigInteger> e : ledger.entrySet()) {
                if (e.getValue().signum() < 0) findings.add("seq " + b.seq() + ": negative balance " + e.getKey());
            }
            for (Event e : b.events()) {
                switch (e.type()) {
                    case "OrderAccepted" -> open.put(e.get("orderId"), new OpenOrder(e.get("accountId"),
                            e.get("symbol"), e.get("side"), Long.parseLong(e.get("limitTicks")), Long.parseLong(e.get("lots"))));
                    case "TradeExecuted" -> {
                        trades++;
                        long lots = Long.parseLong(e.get("lots"));
                        for (String id : List.of(e.get("makerOrderId"), e.get("takerOrderId"))) {
                            OpenOrder o = open.get(id);
                            if (o == null) findings.add("seq " + b.seq() + ": trade on unknown order " + id);
                            else o.remaining -= lots;
                        }
                    }
                    case "OrderFilled", "OrderCanceled", "OrderExpired" -> {
                        OpenOrder o = open.remove(e.get("orderId"));
                        if (o == null) findings.add("seq " + b.seq() + ": " + e.type() + " for unknown order");
                        else if (e.type().equals("OrderFilled") && o.remaining != 0) {
                            findings.add("seq " + b.seq() + ": order filled with lots remaining");
                        }
                    }
                    default -> { }
                }
            }
        }
        Map<String, BigInteger> totals = new TreeMap<>();
        ledger.forEach((k, v) -> totals.merge(k.split("\\|")[1], v, BigInteger::add));
        for (Map.Entry<String, BigInteger> e : genesis.entrySet()) {
            BigInteger now = totals.getOrDefault(e.getKey(), BigInteger.ZERO);
            if (!now.equals(e.getValue())) {
                findings.add("total " + e.getKey() + " is " + now + " but genesis was " + e.getValue());
            }
        }

        // 3. reservations must equal what the open orders need
        Map<String, BigInteger> needed = new TreeMap<>();
        for (OpenOrder o : open.values()) {
            Instrument ins = instruments.get(o.symbol);
            BigInteger units = BigInteger.valueOf(o.remaining).multiply(BigInteger.valueOf(ins.lotSize()));
            if ("BUY".equals(o.side)) {
                needed.merge(key(o.account, LedgerDelta.CASH, LedgerDelta.RESERVED),
                        units.multiply(BigInteger.valueOf(o.limit)).multiply(BigInteger.valueOf(ins.tickValueMinor())),
                        BigInteger::add);
            } else {
                needed.merge(key(o.account, o.symbol, LedgerDelta.RESERVED), units, BigInteger::add);
            }
        }
        for (Map.Entry<String, BigInteger> e : ledger.entrySet()) {
            if (!e.getKey().endsWith("|" + LedgerDelta.RESERVED)) continue;
            BigInteger need = needed.getOrDefault(e.getKey(), BigInteger.ZERO);
            if (!need.equals(e.getValue())) {
                findings.add("reservation " + e.getKey() + " is " + e.getValue() + " but open orders need " + need);
            }
        }

        // 4. deterministic re-execution
        String digest = null;
        try {
            Engine engine = new Engine(manifest);
            for (Batch b : batches) {
                Command c = b.parsedCommand();
                Batch again = engine.apply(c);
                if (!again.hash().equals(b.hash())) {
                    findings.add("seq " + b.seq() + ": re-execution produced a different batch");
                    break;
                }
            }
            engine.checkInvariants().forEach(s -> findings.add("engine invariant: " + s));
            digest = engine.stateDigest();
        } catch (RuntimeException e) {
            findings.add("re-execution failed: " + e.getMessage());
        }

        Map<String, String> totalsOut = new LinkedHashMap<>();
        totals.forEach((k, v) -> totalsOut.put(k, v.toString()));
        Map<String, String> genesisOut = new LinkedHashMap<>();
        genesis.forEach((k, v) -> genesisOut.put(k, v.toString()));
        long head = batches.isEmpty() ? 0 : batches.get(batches.size() - 1).seq();
        String last = batches.isEmpty() ? manifest.genesisHash() : batches.get(batches.size() - 1).hash();
        return new Report(findings.isEmpty(), manifest.runId(), head, last, batches.size(), accepted, rejected,
                trades, totalsOut, genesisOut, digest, findings);
    }

    private static String key(String account, String asset, String bucket) {
        return account + "|" + asset + "|" + bucket;
    }

    private static final class OpenOrder {
        final String account;
        final String symbol;
        final String side;
        final long limit;
        long remaining;

        OpenOrder(String account, String symbol, String side, long limit, long lots) {
            this.account = account;
            this.symbol = symbol;
            this.side = side;
            this.limit = limit;
            this.remaining = lots;
        }
    }
}
