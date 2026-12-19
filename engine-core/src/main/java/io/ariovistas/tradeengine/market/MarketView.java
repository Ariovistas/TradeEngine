package io.ariovistas.tradeengine.market;

import io.ariovistas.tradeengine.core.AccountSpec;
import io.ariovistas.tradeengine.core.Batch;
import io.ariovistas.tradeengine.core.Canon;
import io.ariovistas.tradeengine.core.Event;
import io.ariovistas.tradeengine.core.Instrument;
import io.ariovistas.tradeengine.core.LedgerDelta;
import io.ariovistas.tradeengine.core.Manifest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * A derived, read-only view of a run built only from committed batches (capabilities C12 and C13).
 * It never sees the engine: depth comes from order events, balances from ledger deltas. That makes
 * it a second, independent reading of the journal, and it is what the outbox relay, the database
 * projection and the market-data stream are built on.
 *
 * <p>Sequence rules from the plan: a batch at {@code seq <= head} is a duplicate (ignored if its
 * hash matches what was applied, a conflict otherwise); a batch at {@code seq > head + 1} is a gap
 * (nothing applied, the caller catches up from the journal); a batch whose previous hash does not
 * match the head, or a conflicting duplicate, quarantines the view until it is rebuilt.
 */
public final class MarketView {

    public enum Status { APPLIED, DUPLICATE, GAP, CONFLICT, QUARANTINED }

    /** What one {@link #apply} did. {@code delta} is only set when status is APPLIED. */
    public record Result(Status status, String detail, Delta delta, Set<String> touchedOrders, Set<String> touchedBalances) {}

    /** Per-symbol absolute level totals that changed in a batch, plus its public trades. */
    public record SymbolChange(Map<Long, long[]> bids, Map<Long, long[]> asks, List<Map<String, Object>> trades) {
        boolean isEmpty() {
            return bids.isEmpty() && asks.isEmpty() && trades.isEmpty();
        }
    }

    public record Delta(long seq, String hash, String runStatus, Map<String, SymbolChange> symbols) {}

    /** One order as the projection sees it. */
    public static final class OrderView {
        public final String orderId;
        public final String accountId;
        public final String symbol;
        public final String side;
        public final long limitTicks;
        public final long originalLots;
        public final String tif;
        public final long acceptedSeq;
        public long remainingLots;
        public long filledLots;
        public String status = "OPEN";
        public String reason;
        public long updatedSeq;
        boolean resting;

        OrderView(Event e, long seq) {
            orderId = e.get("orderId");
            accountId = e.get("accountId");
            symbol = e.get("symbol");
            side = e.get("side");
            limitTicks = Long.parseLong(e.get("limitTicks"));
            originalLots = Long.parseLong(e.get("lots"));
            tif = e.get("tif");
            acceptedSeq = seq;
            remainingLots = originalLots;
            updatedSeq = seq;
        }

        public Map<String, Object> toView() {
            Map<String, Object> m = Canon.map("orderId", orderId, "accountId", accountId, "symbol", symbol, "side", side,
                    "limitTicks", Long.toString(limitTicks), "originalLots", Long.toString(originalLots),
                    "remainingLots", Long.toString(remainingLots), "filledLots", Long.toString(filledLots), "tif", tif,
                    "acceptanceSeq", Long.toString(acceptedSeq), "status", status, "updatedSeq", Long.toString(updatedSeq));
            if (reason != null) m.put("reason", reason);
            return m;
        }
    }

    private final Manifest manifest;
    private final int tapeLimit;
    private final Map<String, TreeMap<Long, long[]>> bids = new TreeMap<>();
    private final Map<String, TreeMap<Long, long[]>> asks = new TreeMap<>();
    private final Map<String, OrderView> orders = new LinkedHashMap<>();
    private final Map<String, long[]> balances = new TreeMap<>();
    private final Deque<Map<String, Object>> tape = new ArrayDeque<>();
    private final LinkedHashMap<Long, String> recentHashes = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, String> eldest) {
            return size() > 4096;
        }
    };
    private long seq;
    private String lastHash;
    private String runStatus = "DRAFT";
    private long tradeCount;
    private String quarantine;

    public MarketView(Manifest manifest, int tapeLimit) {
        this.manifest = manifest;
        this.tapeLimit = Math.max(1, tapeLimit);
        for (Instrument i : manifest.instruments()) {
            bids.put(i.symbol(), new TreeMap<>());
            asks.put(i.symbol(), new TreeMap<>());
        }
        for (AccountSpec a : manifest.accounts()) {
            balances.put(a.accountId() + "|" + LedgerDelta.CASH, new long[] {a.cash(), 0});
            for (Instrument i : manifest.instruments()) {
                balances.put(a.accountId() + "|" + i.symbol(), new long[] {a.shares().getOrDefault(i.symbol(), 0L), 0});
            }
        }
        this.lastHash = manifest.genesisHash();
    }

    public static MarketView of(Manifest m, List<Batch> batches) {
        MarketView v = new MarketView(m, 200);
        for (Batch b : batches) {
            Result r = v.apply(b);
            if (r.status() != Status.APPLIED) throw new IllegalStateException("journal does not apply: " + r.detail());
        }
        return v;
    }

    public synchronized Result apply(Batch b) {
        if (quarantine != null) return new Result(Status.QUARANTINED, quarantine, null, Set.of(), Set.of());
        if (!manifest.runId().equals(b.runId())) return quarantine("batch from another run " + b.runId());
        if (b.seq() <= seq) {
            String known = b.seq() == seq ? lastHash : recentHashes.get(b.seq());
            if (known == null || known.equals(b.hash())) {
                return new Result(Status.DUPLICATE, "seq " + b.seq() + " already applied", null, Set.of(), Set.of());
            }
            return quarantine("conflicting hash for already applied seq " + b.seq());
        }
        if (b.seq() > seq + 1) {
            return new Result(Status.GAP, "expected seq " + (seq + 1) + " but got " + b.seq(), null, Set.of(), Set.of());
        }
        if (!lastHash.equals(b.prevHash())) return quarantine("seq " + b.seq() + " does not chain to the applied head");
        if (!b.computeHash().equals(b.hash())) return quarantine("seq " + b.seq() + " hash does not match its contents");

        Map<String, SymbolChange> changes = new TreeMap<>();
        Set<String> touchedOrders = new LinkedHashSet<>();
        Set<String> touchedBalances = new LinkedHashSet<>();
        for (Event e : b.events()) {
            switch (e.type()) {
                case "OrderAccepted" -> {
                    OrderView o = new OrderView(e, b.seq());
                    orders.put(o.orderId, o);
                    touchedOrders.add(o.orderId);
                }
                case "TradeExecuted" -> {
                    long lots = Long.parseLong(e.get("lots"));
                    long price = Long.parseLong(e.get("priceTicks"));
                    OrderView maker = orders.get(e.get("makerOrderId"));
                    OrderView taker = orders.get(e.get("takerOrderId"));
                    if (maker == null || taker == null || !maker.resting) {
                        return quarantine("seq " + b.seq() + ": trade on an order the view does not hold");
                    }
                    level(maker, changes, -lots, 0);
                    for (OrderView o : List.of(maker, taker)) {
                        o.remainingLots -= lots;
                        o.filledLots += lots;
                        o.updatedSeq = b.seq();
                        touchedOrders.add(o.orderId);
                    }
                    Map<String, Object> t = Canon.map("tradeId", e.get("tradeId"), "seq", Long.toString(b.seq()),
                            "symbol", e.get("symbol"), "lots", e.get("lots"), "priceTicks", Long.toString(price),
                            "aggressorSide", e.get("aggressorSide"));
                    change(changes, e.get("symbol")).trades().add(t);
                    tape.addFirst(t);
                    while (tape.size() > tapeLimit) tape.removeLast();
                    tradeCount++;
                }
                case "OrderRested" -> {
                    OrderView o = orders.get(e.get("orderId"));
                    if (o == null) return quarantine("seq " + b.seq() + ": rest of unknown order");
                    o.resting = true;
                    level(o, changes, o.remainingLots, 1);
                }
                case "OrderFilled", "OrderCanceled", "OrderExpired" -> {
                    OrderView o = orders.get(e.get("orderId"));
                    if (o == null) return quarantine("seq " + b.seq() + ": " + e.type() + " for unknown order");
                    if (o.resting) {
                        level(o, changes, -o.remainingLots, -1);
                        o.resting = false;
                    }
                    switch (e.type()) {
                        case "OrderFilled" -> o.status = "FILLED";
                        case "OrderExpired" -> {
                            o.status = "EXPIRED";
                            o.reason = "IOC_REMAINDER";
                            o.remainingLots = 0;
                        }
                        default -> {
                            o.status = "REPLACED".equals(e.get("reason")) ? "REPLACED" : "CANCELED";
                            o.reason = e.get("reason");
                            o.remainingLots = 0;
                        }
                    }
                    o.updatedSeq = b.seq();
                    touchedOrders.add(o.orderId);
                }
                case "RunActivated", "RunResumed" -> runStatus = "ACTIVE";
                case "RunPaused" -> runStatus = "PAUSED";
                case "RunClosed" -> runStatus = "CLOSED";
                default -> { }
            }
        }
        for (LedgerDelta d : b.deltas()) {
            String k = d.accountId() + "|" + d.asset();
            long[] bal = balances.get(k);
            if (bal == null) return quarantine("seq " + b.seq() + ": delta for unknown balance " + k);
            int idx = LedgerDelta.AVAILABLE.equals(d.bucket()) ? 0 : 1;
            bal[idx] = Math.addExact(bal[idx], d.delta());
            if (bal[idx] < 0) return quarantine("seq " + b.seq() + ": negative projected balance " + k);
            touchedBalances.add(k);
        }
        seq = b.seq();
        lastHash = b.hash();
        recentHashes.put(seq, lastHash);
        changes.values().removeIf(SymbolChange::isEmpty);
        return new Result(Status.APPLIED, null, new Delta(seq, lastHash, runStatus, changes), touchedOrders, touchedBalances);
    }

    private Result quarantine(String why) {
        quarantine = why;
        return new Result(Status.CONFLICT, why, null, Set.of(), Set.of());
    }

    private SymbolChange change(Map<String, SymbolChange> changes, String symbol) {
        return changes.computeIfAbsent(symbol, k -> new SymbolChange(new TreeMap<>(), new TreeMap<>(), new ArrayList<>()));
    }

    private void level(OrderView o, Map<String, SymbolChange> changes, long lotsDelta, int countDelta) {
        TreeMap<Long, long[]> side = ("BUY".equals(o.side) ? bids : asks).get(o.symbol);
        long[] lv = side.computeIfAbsent(o.limitTicks, k -> new long[2]);
        lv[0] += lotsDelta;
        lv[1] += countDelta;
        if (lv[0] < 0 || lv[1] < 0) throw new IllegalStateException("projected level went negative");
        if (lv[1] == 0) side.remove(o.limitTicks);
        SymbolChange c = change(changes, o.symbol);
        ("BUY".equals(o.side) ? c.bids() : c.asks()).put(o.limitTicks, new long[] {lv[1] == 0 ? 0 : lv[0], lv[1]});
    }

    // ------------------------------------------------------------------ queries

    public synchronized long seq() { return seq; }
    public synchronized String lastHash() { return lastHash; }
    public synchronized String quarantine() { return quarantine; }
    public synchronized String runStatus() { return runStatus; }
    public synchronized long tradeCount() { return tradeCount; }
    public String runId() { return manifest.runId(); }
    public Manifest manifest() { return manifest; }

    /** Same shape as {@code Engine.depth}, so tests can compare the two directly. */
    public synchronized Map<String, Object> depth(String symbol, int maxLevels) {
        if (!bids.containsKey(symbol)) return null;
        return Canon.map("symbol", symbol, "asOfSeq", Long.toString(seq), "status", runStatus,
                "bids", levels(bids.get(symbol).descendingMap(), maxLevels), "asks", levels(asks.get(symbol), maxLevels));
    }

    private static List<Object> levels(Map<Long, long[]> side, int max) {
        List<Object> out = new ArrayList<>();
        for (Map.Entry<Long, long[]> e : side.entrySet()) {
            if (out.size() >= max) break;
            out.add(levelView(e.getKey(), e.getValue()));
        }
        return out;
    }

    static Map<String, Object> levelView(long price, long[] lv) {
        return Canon.map("priceTicks", Long.toString(price), "lots", Long.toString(lv[0]), "orders", Long.toString(lv[1]));
    }

    /** Newest first, at most {@code limit}, optionally one symbol. */
    public synchronized List<Object> tape(String symbol, int limit) {
        List<Object> out = new ArrayList<>();
        for (Map<String, Object> t : tape) {
            if (out.size() >= limit) break;
            if (symbol == null || symbol.equals(t.get("symbol"))) out.add(t);
        }
        return out;
    }

    public synchronized OrderView order(String id) {
        return orders.get(id);
    }

    public synchronized List<OrderView> ordersOf(String accountId) {
        List<OrderView> out = new ArrayList<>();
        for (OrderView o : orders.values()) if (o.accountId.equals(accountId)) out.add(o);
        return out;
    }

    /** {available, reserved} for "account|CASH" or "account|SYMBOL". */
    public synchronized long[] balance(String key) {
        long[] b = balances.get(key);
        return b == null ? null : b.clone();
    }

    public synchronized Map<String, long[]> balances() {
        Map<String, long[]> out = new TreeMap<>();
        balances.forEach((k, v) -> out.put(k, v.clone()));
        return Collections.unmodifiableMap(out);
    }

    /** Wire form of a full snapshot for one symbol (used by the market-data stream). */
    public synchronized Map<String, Object> snapshotMessage(String symbol, int levels, int trades) {
        Map<String, Object> d = depth(symbol, levels);
        if (d == null) return null;
        return Canon.map("type", "snapshot", "runId", manifest.runId(), "symbol", symbol, "seq", Long.toString(seq),
                "status", runStatus, "bids", d.get("bids"), "asks", d.get("asks"), "trades", tape(symbol, trades));
    }

    /** Wire form of one batch's change for one symbol; a no-op range if the batch did not touch it. */
    public static Map<String, Object> deltaMessage(String runId, String symbol, Delta d) {
        SymbolChange c = d.symbols().get(symbol);
        List<Object> b = new ArrayList<>();
        List<Object> a = new ArrayList<>();
        List<Object> t = new ArrayList<>();
        if (c != null) {
            c.bids().forEach((p, lv) -> b.add(levelView(p, lv)));
            c.asks().forEach((p, lv) -> a.add(levelView(p, lv)));
            t.addAll(c.trades());
        }
        return Canon.map("type", "delta", "runId", runId, "symbol", symbol, "fromSeq", Long.toString(d.seq()),
                "toSeq", Long.toString(d.seq()), "status", d.runStatus(), "bids", b, "asks", a, "trades", t);
    }
}
