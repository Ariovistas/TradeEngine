package io.ariovistas.tradeengine.market;

import io.ariovistas.tradeengine.core.Limits;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The plan's client-side synchronization rule for one symbol, written once in Java (tests, load
 * driver) and once in TypeScript (browser terminal) with the same behaviour:
 * <pre>
 *   onSnapshot(S): replace book; cursor = S.seq
 *   onDelta(D):  D.toSeq <= cursor            -> ignore duplicate
 *                D.fromSeq != cursor + 1      -> request a fresh snapshot
 *                otherwise apply absolute level totals, append unseen trade ids, cursor = D.toSeq
 * </pre>
 */
public final class MarketDataClient {

    public enum Outcome { SNAPSHOT, APPLIED, DUPLICATE, RESYNC_NEEDED, IGNORED }

    private final TreeMap<Long, long[]> bids = new TreeMap<>();
    private final TreeMap<Long, long[]> asks = new TreeMap<>();
    private final List<Map<String, Object>> trades = new ArrayList<>();
    private final Set<String> tradeIds = new LinkedHashSet<>();
    private long cursor = -1;
    private boolean stale = true;
    private String status;
    private int resyncs;

    @SuppressWarnings("unchecked")
    public synchronized Outcome onSnapshot(Map<String, Object> s) {
        bids.clear();
        asks.clear();
        trades.clear();
        tradeIds.clear();
        load(bids, (List<Object>) s.get("bids"));
        load(asks, (List<Object>) s.get("asks"));
        List<Object> t = new ArrayList<>((List<Object>) s.get("trades"));
        java.util.Collections.reverse(t); // snapshot tape is newest first; keep ours oldest first
        for (Object o : t) addTrade((Map<String, Object>) o);
        cursor = Limits.parseDecimal(s.get("seq"), "seq");
        status = (String) s.get("status");
        stale = false;
        return Outcome.SNAPSHOT;
    }

    @SuppressWarnings("unchecked")
    public synchronized Outcome onDelta(Map<String, Object> d) {
        if (cursor < 0) return Outcome.IGNORED; // no snapshot yet: deltas are buffered by the server, not the client
        long from = Limits.parseDecimal(d.get("fromSeq"), "fromSeq");
        long to = Limits.parseDecimal(d.get("toSeq"), "toSeq");
        if (to <= cursor) return Outcome.DUPLICATE;
        if (from != cursor + 1) {
            stale = true;
            resyncs++;
            return Outcome.RESYNC_NEEDED;
        }
        apply(bids, (List<Object>) d.get("bids"));
        apply(asks, (List<Object>) d.get("asks"));
        for (Object o : (List<Object>) d.get("trades")) addTrade((Map<String, Object>) o);
        cursor = to;
        status = (String) d.get("status");
        return Outcome.APPLIED;
    }

    public synchronized void disconnected() {
        stale = true;
    }

    private void addTrade(Map<String, Object> t) {
        if (tradeIds.add((String) t.get("tradeId"))) trades.add(t);
    }

    @SuppressWarnings("unchecked")
    private static void load(TreeMap<Long, long[]> side, List<Object> levels) {
        for (Object o : levels) {
            Map<String, Object> l = (Map<String, Object>) o;
            side.put(Limits.parseDecimal(l.get("priceTicks"), "priceTicks"),
                    new long[] {Limits.parseDecimal(l.get("lots"), "lots"), Limits.parseDecimal(l.get("orders"), "orders")});
        }
    }

    @SuppressWarnings("unchecked")
    private static void apply(TreeMap<Long, long[]> side, List<Object> levels) {
        for (Object o : levels) {
            Map<String, Object> l = (Map<String, Object>) o;
            long price = Limits.parseDecimal(l.get("priceTicks"), "priceTicks");
            long lots = Limits.parseDecimal(l.get("lots"), "lots");
            long count = Limits.parseDecimal(l.get("orders"), "orders");
            if (count == 0) side.remove(price);
            else side.put(price, new long[] {lots, count});
        }
    }

    public synchronized long cursor() { return cursor; }
    public synchronized boolean stale() { return stale; }
    public synchronized String status() { return status; }
    public synchronized int resyncs() { return resyncs; }
    public synchronized List<Map<String, Object>> trades() { return List.copyOf(trades); }

    /** Best first, as level views comparable with {@code Engine.depth}. */
    public synchronized List<Object> bids() {
        List<Object> out = new ArrayList<>();
        bids.descendingMap().forEach((p, lv) -> out.add(MarketView.levelView(p, lv)));
        return out;
    }

    public synchronized List<Object> asks() {
        List<Object> out = new ArrayList<>();
        asks.forEach((p, lv) -> out.add(MarketView.levelView(p, lv)));
        return out;
    }
}
