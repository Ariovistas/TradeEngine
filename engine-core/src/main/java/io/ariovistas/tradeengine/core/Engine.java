package io.ariovistas.tradeengine.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The matching kernel and settlement ledger for one run. Pure and deterministic: no clock, no
 * randomness, no I/O. The same manifest and the same commands always give the same batches,
 * hashes and final state.
 *
 * <p>Book: bids and asks are {@link TreeMap}s of price levels; each level is a FIFO queue in
 * acceptance order. Best price first, then earliest accepted; trades execute at the resting price.
 *
 * <p>Ledger: a buy reserves limit x units of cash; a sell reserves its shares. A fill moves cash
 * and shares between the two accounts and returns any price improvement to the buyer.
 */
public final class Engine {

    private final Manifest manifest;
    private final String runId;
    private final TreeMap<String, Instrument> instruments = new TreeMap<>();
    private final TreeMap<String, Account> accounts = new TreeMap<>();
    private final TreeMap<String, Book> books = new TreeMap<>();
    private final LinkedHashMap<String, Order> orders = new LinkedHashMap<>();
    private final List<Trade> trades = new ArrayList<>();
    private int openCount;
    private RunStatus status = RunStatus.DRAFT;
    private long seq;
    private String lastHash;

    public Engine(Manifest manifest) {
        this.manifest = manifest;
        this.runId = manifest.runId();
        for (Instrument i : manifest.instruments()) {
            instruments.put(i.symbol(), i);
            books.put(i.symbol(), new Book());
        }
        for (AccountSpec spec : manifest.accounts()) {
            Account a = new Account(spec.accountId());
            a.cashAvailable = spec.cash();
            for (String sym : instruments.keySet()) a.shares.put(sym, new long[] {spec.shares().getOrDefault(sym, 0L), 0});
            accounts.put(a.id, a);
        }
        this.lastHash = manifest.genesisHash();
    }

    /** Rebuilds a run by re-executing its commands from genesis. */
    public static Engine replay(Manifest manifest, List<Command> commands) {
        Engine e = new Engine(manifest);
        for (Command c : commands) e.apply(c);
        return e;
    }

    // ------------------------------------------------------------------ commands

    public Batch apply(Command cmd) {
        if (cmd == null) throw new IllegalArgumentException("command required");
        long next = Math.addExact(seq, 1);
        Ctx ctx = new Ctx(next);
        String outcome = Batch.ACCEPTED;
        try {
            switch (cmd) {
                case Command.NewOrder n -> doNew(ctx, n);
                case Command.Cancel c -> doCancel(ctx, c);
                case Command.Replace r -> doReplace(ctx, r);
                case Command.Lifecycle l -> doLifecycle(ctx, l);
            }
        } catch (Reject r) {
            if (!ctx.events.isEmpty() || !ctx.deltas.isEmpty()) {
                throw new IllegalStateException("engine bug: rejection after state change", r);
            }
            ctx.event(cmd instanceof Command.Lifecycle ? "CommandRejected" : "OrderRejected",
                    "command", cmd.type(), "reason", r.reason);
            outcome = Batch.REJECTED;
        }
        Batch b = Batch.seal(runId, next, lastHash, cmd.toCanon(), outcome, ctx.events, ctx.deltas);
        seq = next;
        lastHash = b.hash();
        return b;
    }

    private void doNew(Ctx ctx, Command.NewOrder n) {
        if (status != RunStatus.ACTIVE) throw new Reject("RUN_NOT_ACTIVE");
        Account a = accounts.get(n.accountId());
        if (a == null) throw new Reject("UNKNOWN_ACCOUNT");
        Instrument ins = instruments.get(n.symbol());
        if (ins == null) throw new Reject("UNKNOWN_INSTRUMENT");
        checkTerms(ins, n.limitTicks(), n.lots());
        if (openCount >= Limits.MAX_OPEN_ORDERS) throw new Reject("OPEN_ORDER_LIMIT");
        if (n.side() == Side.BUY) {
            if (a.cashAvailable < ins.notional(n.limitTicks(), n.lots())) throw new Reject("INSUFFICIENT_CASH");
        } else {
            if (a.sharesAvailable(ins.symbol()) < ins.units(n.lots())) throw new Reject("INSUFFICIENT_SHARES");
        }
        place(ctx, a, ins, n.side(), n.limitTicks(), n.lots(), n.tif(), null);
    }

    private void checkTerms(Instrument ins, long limitTicks, long lots) {
        if (lots < 1 || lots > ins.maxLots()) throw new Reject("LOTS_OUT_OF_RANGE");
        if (limitTicks < 1 || limitTicks > Limits.MAX_TICK_PRICE) throw new Reject("PRICE_OUT_OF_RANGE");
        if (ins.notional(limitTicks, lots) > Limits.MAX_NOTIONAL_MINOR) throw new Reject("NOTIONAL_LIMIT");
    }

    private void doCancel(Ctx ctx, Command.Cancel c) {
        Order o = ownedOpenOrder(c.orderId(), c.accountId());
        long lots = o.remainingLots;
        unlink(o);
        release(ctx, o);
        o.status = OrderStatus.CANCELED;
        o.reason = "REQUESTED";
        ctx.event("OrderCanceled", "orderId", o.id, "canceledLots", s(lots), "reason", "REQUESTED");
    }

    private void doReplace(Ctx ctx, Command.Replace r) {
        if (status != RunStatus.ACTIVE) throw new Reject("RUN_NOT_ACTIVE");
        Order o = ownedOpenOrder(r.orderId(), r.accountId());
        Instrument ins = instruments.get(o.symbol);
        checkTerms(ins, r.limitTicks(), r.lots());
        Account a = accounts.get(o.accountId);
        if (o.side == Side.BUY) {
            long freed = ins.notional(o.limitTicks, o.remainingLots);
            if (Math.addExact(a.cashAvailable, freed) < ins.notional(r.limitTicks(), r.lots())) {
                throw new Reject("INSUFFICIENT_CASH");
            }
        } else {
            long freed = ins.units(o.remainingLots);
            if (Math.addExact(a.sharesAvailable(o.symbol), freed) < ins.units(r.lots())) {
                throw new Reject("INSUFFICIENT_SHARES");
            }
        }
        long lots = o.remainingLots;
        unlink(o);
        release(ctx, o);
        o.status = OrderStatus.REPLACED;
        o.reason = "REPLACED";
        ctx.event("OrderCanceled", "orderId", o.id, "canceledLots", s(lots), "reason", "REPLACED");
        Order fresh = place(ctx, a, ins, o.side, r.limitTicks(), r.lots(), r.tif(), o.id);
        o.replacedBy = fresh.id;
    }

    private Order ownedOpenOrder(String orderId, String accountId) {
        Order o = orders.get(orderId);
        if (o == null) throw new Reject("UNKNOWN_ORDER");
        if (!o.accountId.equals(accountId)) throw new Reject("NOT_OWNER");
        if (o.status != OrderStatus.OPEN) throw new Reject("ORDER_NOT_OPEN");
        return o;
    }

    private void doLifecycle(Ctx ctx, Command.Lifecycle l) {
        switch (l.action()) {
            case ACTIVATE -> {
                if (status != RunStatus.DRAFT) throw new Reject("INVALID_TRANSITION");
                status = RunStatus.ACTIVE;
                ctx.event("RunActivated");
            }
            case PAUSE -> {
                if (status != RunStatus.ACTIVE) throw new Reject("INVALID_TRANSITION");
                status = RunStatus.PAUSED;
                ctx.event("RunPaused");
            }
            case RESUME -> {
                if (status != RunStatus.PAUSED) throw new Reject("INVALID_TRANSITION");
                status = RunStatus.ACTIVE;
                ctx.event("RunResumed");
            }
            case CLOSE -> {
                if (status != RunStatus.ACTIVE && status != RunStatus.PAUSED) throw new Reject("INVALID_TRANSITION");
                List<Order> open = new ArrayList<>();
                for (Order o : orders.values()) if (o.status == OrderStatus.OPEN) open.add(o);
                for (Order o : open) {
                    long lots = o.remainingLots;
                    unlink(o);
                    release(ctx, o);
                    o.status = OrderStatus.CANCELED;
                    o.reason = "RUN_CLOSED";
                    ctx.event("OrderCanceled", "orderId", o.id, "canceledLots", s(lots), "reason", "RUN_CLOSED");
                }
                status = RunStatus.CLOSED;
                ctx.event("RunClosed");
            }
        }
    }

    // ------------------------------------------------------------------ matching

    private Order place(Ctx ctx, Account a, Instrument ins, Side side, long limitTicks, long lots, Tif tif,
                        String replaces) {
        String id = runId + ":" + ctx.seq;
        Order o = new Order(id, a.id, ins.symbol(), side, limitTicks, lots, tif, ctx.seq);
        orders.put(id, o);
        if (side == Side.BUY) {
            long reserve = ins.notional(limitTicks, lots);
            moveCash(ctx, a, -reserve, reserve);
        } else {
            long units = ins.units(lots);
            moveShares(ctx, a, ins.symbol(), -units, units);
        }
        ctx.event("OrderAccepted", "orderId", id, "accountId", a.id, "symbol", ins.symbol(), "side", side.name(),
                "limitTicks", s(limitTicks), "lots", s(lots), "tif", tif.name());
        if (replaces != null) ctx.event("ReplaceLinked", "oldOrderId", replaces, "newOrderId", id);
        match(ctx, o, ins);
        return o;
    }

    private void match(Ctx ctx, Order in, Instrument ins) {
        Book book = books.get(ins.symbol());
        TreeMap<Long, Level> opposite = book.side(in.side.opposite());
        boolean selfTrade = false;
        while (in.remainingLots > 0) {
            Map.Entry<Long, Level> best = in.side == Side.BUY ? opposite.firstEntry() : opposite.lastEntry();
            if (best == null) break;
            long price = best.getKey();
            boolean crosses = in.side == Side.BUY ? price <= in.limitTicks : price >= in.limitTicks;
            if (!crosses) break;
            Level level = best.getValue();
            Order resting = level.queue.values().iterator().next();
            if (resting.accountId.equals(in.accountId)) {
                selfTrade = true;
                break;
            }
            long fill = Math.min(in.remainingLots, resting.remainingLots);
            settle(ctx, ins, in.side == Side.BUY ? in : resting, in.side == Side.BUY ? resting : in, fill, price);
            resting.remainingLots -= fill;
            resting.filledLots += fill;
            level.totalLots -= fill;
            in.remainingLots -= fill;
            in.filledLots += fill;
            ctx.tradeNo++;
            String tradeId = "T" + ctx.seq + "." + ctx.tradeNo;
            trades.add(new Trade(tradeId, ctx.seq, ins.symbol(), fill, price, in.side, resting.id, in.id));
            ctx.event("TradeExecuted", "tradeId", tradeId, "symbol", ins.symbol(), "lots", s(fill),
                    "priceTicks", s(price), "makerOrderId", resting.id, "takerOrderId", in.id,
                    "aggressorSide", in.side.name());
            if (resting.remainingLots == 0) {
                level.queue.remove(resting.id);
                if (level.queue.isEmpty()) opposite.remove(price);
                openCount--;
                resting.status = OrderStatus.FILLED;
                ctx.event("OrderFilled", "orderId", resting.id);
            }
        }
        if (in.remainingLots == 0) {
            in.status = OrderStatus.FILLED;
            ctx.event("OrderFilled", "orderId", in.id);
        } else if (selfTrade) {
            long lots = in.remainingLots;
            release(ctx, in);
            in.status = OrderStatus.CANCELED;
            in.reason = "SELF_TRADE_PREVENTED";
            ctx.event("OrderCanceled", "orderId", in.id, "canceledLots", s(lots), "reason", "SELF_TRADE_PREVENTED");
        } else if (in.tif == Tif.GTC) {
            Level level = book.side(in.side).computeIfAbsent(in.limitTicks, Level::new);
            level.queue.put(in.id, in);
            level.totalLots += in.remainingLots;
            openCount++;
            ctx.event("OrderRested", "orderId", in.id, "remainingLots", s(in.remainingLots),
                    "priceTicks", s(in.limitTicks));
        } else {
            long lots = in.remainingLots;
            release(ctx, in);
            in.status = OrderStatus.EXPIRED;
            in.reason = "IOC_REMAINDER";
            ctx.event("OrderExpired", "orderId", in.id, "expiredLots", s(lots));
        }
    }

    /** Settlement algebra from the plan: buyer reserve shrinks at its limit, improvement returns to available. */
    private void settle(Ctx ctx, Instrument ins, Order buy, Order sell, long lots, long priceTicks) {
        Account buyer = accounts.get(buy.accountId);
        Account seller = accounts.get(sell.accountId);
        long units = ins.units(lots);
        long reserved = ins.notional(buy.limitTicks, lots);
        long paid = ins.notional(priceTicks, lots);
        moveCash(ctx, buyer, Math.subtractExact(reserved, paid), -reserved);
        moveShares(ctx, seller, ins.symbol(), 0, -units);
        moveCash(ctx, seller, paid, 0);
        moveShares(ctx, buyer, ins.symbol(), units, 0);
    }

    private void unlink(Order o) {
        TreeMap<Long, Level> side = books.get(o.symbol).side(o.side);
        Level level = side.get(o.limitTicks);
        if (level == null || level.queue.remove(o.id) == null) {
            throw new IllegalStateException("engine bug: open order " + o.id + " not on the book");
        }
        level.totalLots -= o.remainingLots;
        if (level.queue.isEmpty()) side.remove(o.limitTicks);
        openCount--;
    }

    /** Returns the reservation for an order's remaining quantity and marks it terminated. */
    private void release(Ctx ctx, Order o) {
        long lots = o.remainingLots;
        if (lots == 0) return;
        Instrument ins = instruments.get(o.symbol);
        Account a = accounts.get(o.accountId);
        if (o.side == Side.BUY) {
            long amount = ins.notional(o.limitTicks, lots);
            moveCash(ctx, a, amount, -amount);
        } else {
            long units = ins.units(lots);
            moveShares(ctx, a, o.symbol, units, -units);
        }
        o.terminatedLots += lots;
        o.remainingLots = 0;
    }

    private void moveCash(Ctx ctx, Account a, long available, long reserved) {
        a.cashAvailable = Math.addExact(a.cashAvailable, available);
        a.cashReserved = Math.addExact(a.cashReserved, reserved);
        if (a.cashAvailable < 0 || a.cashReserved < 0) throw new IllegalStateException("engine bug: negative cash");
        ctx.delta(a.id, LedgerDelta.CASH, LedgerDelta.AVAILABLE, available);
        ctx.delta(a.id, LedgerDelta.CASH, LedgerDelta.RESERVED, reserved);
    }

    private void moveShares(Ctx ctx, Account a, String symbol, long available, long reserved) {
        long[] h = a.shares.get(symbol);
        h[0] = Math.addExact(h[0], available);
        h[1] = Math.addExact(h[1], reserved);
        if (h[0] < 0 || h[1] < 0) throw new IllegalStateException("engine bug: negative shares");
        ctx.delta(a.id, symbol, LedgerDelta.AVAILABLE, available);
        ctx.delta(a.id, symbol, LedgerDelta.RESERVED, reserved);
    }

    private static String s(long v) {
        return Long.toString(v);
    }

    // ------------------------------------------------------------------ queries

    public Manifest manifest() { return manifest; }
    public String runId() { return runId; }
    public long seq() { return seq; }
    public String lastHash() { return lastHash; }
    public RunStatus status() { return status; }
    public int openOrderCount() { return openCount; }
    public List<Trade> trades() { return Collections.unmodifiableList(trades); }
    public Order order(String id) { return orders.get(id); }

    public List<Order> ordersOf(String accountId) {
        List<Order> out = new ArrayList<>();
        for (Order o : orders.values()) if (o.accountId.equals(accountId)) out.add(o);
        return out;
    }

    /** Every order in creation order (open and finished). */
    public List<Order> allOrders() {
        return List.copyOf(orders.values());
    }

    public List<Order> openOrders() {
        List<Order> out = new ArrayList<>();
        for (Order o : orders.values()) if (o.status == OrderStatus.OPEN) out.add(o);
        return out;
    }

    public boolean hasAccount(String accountId) {
        return accounts.containsKey(accountId);
    }

    public long cashAvailable(String accountId) { return accounts.get(accountId).cashAvailable; }
    public long cashReserved(String accountId) { return accounts.get(accountId).cashReserved; }
    public long sharesAvailable(String accountId, String symbol) { return accounts.get(accountId).shares.get(symbol)[0]; }
    public long sharesReserved(String accountId, String symbol) { return accounts.get(accountId).shares.get(symbol)[1]; }

    public Map<String, Object> portfolio(String accountId) {
        Account a = accounts.get(accountId);
        if (a == null) return null;
        Map<String, Object> holdings = new LinkedHashMap<>();
        a.shares.forEach((sym, h) -> holdings.put(sym, Canon.map("available", s(h[0]), "reserved", s(h[1]))));
        return Canon.map("accountId", a.id, "asOfSeq", s(seq), "cashAvailable", s(a.cashAvailable),
                "cashReserved", s(a.cashReserved), "shares", holdings);
    }

    /** Aggregated depth: price levels with total lots and order count, best first. */
    public Map<String, Object> depth(String symbol, int maxLevels) {
        Book book = books.get(symbol);
        if (book == null) return null;
        return Canon.map("symbol", symbol, "asOfSeq", s(seq), "status", status.name(),
                "bids", levels(book.bids.descendingMap(), maxLevels), "asks", levels(book.asks, maxLevels));
    }

    private static List<Object> levels(Map<Long, Level> side, int max) {
        List<Object> out = new ArrayList<>();
        for (Level l : side.values()) {
            if (out.size() >= max) break;
            out.add(Canon.map("priceTicks", s(l.price), "lots", s(l.totalLots), "orders", s(l.queue.size())));
        }
        return out;
    }

    /** Canonical state for digests: run status, balances, open orders in queue order. */
    public Map<String, Object> canonicalState() {
        Map<String, Object> acc = new LinkedHashMap<>();
        accounts.forEach((id, a) -> {
            Map<String, Object> sh = new LinkedHashMap<>();
            a.shares.forEach((sym, h) -> sh.put(sym, List.of(s(h[0]), s(h[1]))));
            acc.put(id, Canon.map("cash", List.of(s(a.cashAvailable), s(a.cashReserved)), "shares", sh));
        });
        Map<String, Object> bk = new LinkedHashMap<>();
        books.forEach((sym, b) -> bk.put(sym, Canon.map("bids", queue(b.bids.descendingMap()), "asks", queue(b.asks))));
        return Canon.map("runId", runId, "seq", seq, "status", status.name(), "lastHash", lastHash,
                "accounts", acc, "books", bk, "trades", (long) trades.size());
    }

    private static List<Object> queue(Map<Long, Level> side) {
        List<Object> out = new ArrayList<>();
        for (Level l : side.values()) {
            for (Order o : l.queue.values()) out.add(List.of(o.id, o.accountId, s(o.limitTicks), s(o.remainingLots)));
        }
        return out;
    }

    public String stateDigest() {
        return Canon.hash(canonicalState());
    }

    /**
     * Fast invariant check with long arithmetic (the independent BigInteger audit lives in
     * {@code audit.Auditor}). Returns an empty list when everything holds.
     */
    public List<String> checkInvariants() {
        List<String> bad = new ArrayList<>();
        long cash = 0;
        Map<String, Long> genesisShares = new TreeMap<>();
        long genesisCash = 0;
        for (AccountSpec spec : manifest.accounts()) {
            genesisCash += spec.cash();
            spec.shares().forEach((k, v) -> genesisShares.merge(k, v, Long::sum));
        }
        Map<String, Long> shares = new TreeMap<>();
        Map<String, long[]> expectedReserve = new TreeMap<>();
        for (Order o : orders.values()) {
            if (o.remainingLots + o.filledLots + o.terminatedLots != o.originalLots) bad.add(o.id + ": lots do not add up");
            if (o.status == OrderStatus.OPEN) {
                Instrument ins = instruments.get(o.symbol);
                long[] r = expectedReserve.computeIfAbsent(o.accountId + "|" + o.symbol, k -> new long[2]);
                if (o.side == Side.BUY) r[0] += ins.notional(o.limitTicks, o.remainingLots);
                else r[1] += ins.units(o.remainingLots);
            }
        }
        for (Account a : accounts.values()) {
            if (a.cashAvailable < 0 || a.cashReserved < 0) bad.add(a.id + ": negative cash");
            cash += a.cashAvailable + a.cashReserved;
            long buyReserve = 0;
            for (Map.Entry<String, long[]> e : a.shares.entrySet()) {
                long[] h = e.getValue();
                if (h[0] < 0 || h[1] < 0) bad.add(a.id + ": negative shares " + e.getKey());
                shares.merge(e.getKey(), h[0] + h[1], Long::sum);
                long[] r = expectedReserve.getOrDefault(a.id + "|" + e.getKey(), new long[2]);
                buyReserve += r[0];
                if (h[1] != r[1]) bad.add(a.id + ": reserved " + e.getKey() + " " + h[1] + " != open sells " + r[1]);
            }
            if (a.cashReserved != buyReserve) bad.add(a.id + ": reserved cash " + a.cashReserved + " != open buys " + buyReserve);
        }
        if (cash != genesisCash) bad.add("total cash " + cash + " != genesis " + genesisCash);
        for (String sym : instruments.keySet()) {
            long now = shares.getOrDefault(sym, 0L);
            long then = genesisShares.getOrDefault(sym, 0L);
            if (now != then) bad.add("total " + sym + " shares " + now + " != genesis " + then);
        }
        int open = 0;
        for (Book b : books.values()) {
            for (TreeMap<Long, Level> side : List.of(b.bids, b.asks)) {
                for (Level l : side.values()) {
                    long sum = 0;
                    for (Order o : l.queue.values()) {
                        sum += o.remainingLots;
                        open++;
                    }
                    if (sum != l.totalLots) bad.add("level " + l.price + " total mismatch");
                }
            }
            Map.Entry<Long, Level> bb = b.bids.lastEntry();
            Map.Entry<Long, Level> ba = b.asks.firstEntry();
            if (bb != null && ba != null && bb.getKey() >= ba.getKey()) bad.add("crossed book: bid " + bb.getKey()
                    + " >= ask " + ba.getKey());
        }
        if (open != openCount) bad.add("open order count " + openCount + " != book " + open);
        return bad;
    }

    // ------------------------------------------------------------------ snapshots (C10)

    /**
     * Full canonical engine state at the current sequence: every order (open or finished, in
     * creation order), every book queue in FIFO order and every trade. Wall-clock time and random
     * runtime identifiers are never part of it, so two engines with the same history give the same
     * bytes. {@link #restore} rebuilds an engine that continues exactly where this one stopped.
     */
    public Map<String, Object> snapshotState() {
        List<Object> ord = new ArrayList<>(orders.size());
        for (Order o : orders.values()) {
            ord.add(java.util.Arrays.asList(o.id, o.accountId, o.symbol, o.side.name(), s(o.limitTicks), s(o.originalLots),
                    o.tif.name(), s(o.acceptanceSeq), s(o.remainingLots), s(o.filledLots), s(o.terminatedLots),
                    o.status.name(), o.reason, o.replacedBy));
        }
        Map<String, Object> bk = new LinkedHashMap<>();
        books.forEach((sym, b) -> bk.put(sym, Canon.map("bids", levelIds(b.bids), "asks", levelIds(b.asks))));
        Map<String, Object> acc = new LinkedHashMap<>();
        accounts.forEach((id, a) -> {
            Map<String, Object> sh = new LinkedHashMap<>();
            a.shares.forEach((sym, h) -> sh.put(sym, List.of(s(h[0]), s(h[1]))));
            acc.put(id, Canon.map("cash", List.of(s(a.cashAvailable), s(a.cashReserved)), "shares", sh));
        });
        List<Object> tr = new ArrayList<>(trades.size());
        for (Trade t : trades) {
            tr.add(List.of(t.tradeId(), s(t.seq()), t.symbol(), s(t.lots()), s(t.priceTicks()), t.aggressorSide().name(),
                    t.makerOrderId(), t.takerOrderId()));
        }
        return Canon.map("schemaVersion", 1L, "ruleVersion", (long) Manifest.RULE_VERSION, "runId", runId,
                "manifestHash", manifest.hash(), "seq", seq, "lastHash", lastHash, "status", status.name(),
                "openCount", (long) openCount, "accounts", acc, "orders", ord, "books", bk, "trades", tr);
    }

    private static List<Object> levelIds(TreeMap<Long, Level> side) {
        List<Object> out = new ArrayList<>();
        for (Level l : side.values()) {
            List<Object> ids = new ArrayList<>(l.queue.keySet());
            out.add(List.of(s(l.price), ids));
        }
        return out;
    }

    /** Rebuilds an engine from {@link #snapshotState()} output. Throws if anything does not fit together. */
    @SuppressWarnings("unchecked")
    public static Engine restore(Manifest manifest, Map<String, Object> st) {
        if (Limits.parseDecimal(st.get("schemaVersion"), "schemaVersion") != 1) throw new IllegalArgumentException("snapshot schema");
        if (Limits.parseDecimal(st.get("ruleVersion"), "ruleVersion") != Manifest.RULE_VERSION) {
            throw new IllegalArgumentException("snapshot rule version differs from this engine");
        }
        if (!manifest.runId().equals(st.get("runId")) || !manifest.hash().equals(st.get("manifestHash"))) {
            throw new IllegalArgumentException("snapshot belongs to another run or manifest");
        }
        Engine e = new Engine(manifest);
        e.seq = Limits.parseDecimal(st.get("seq"), "seq");
        e.lastHash = (String) st.get("lastHash");
        e.status = RunStatus.valueOf((String) st.get("status"));
        Map<String, Object> acc = (Map<String, Object>) st.get("accounts");
        if (acc.size() != e.accounts.size()) throw new IllegalArgumentException("snapshot account set differs");
        acc.forEach((id, raw) -> {
            Account a = e.accounts.get(id);
            if (a == null) throw new IllegalArgumentException("snapshot has unknown account " + id);
            Map<String, Object> m = (Map<String, Object>) raw;
            List<Object> cash = (List<Object>) m.get("cash");
            a.cashAvailable = Limits.parseDecimal(cash.get(0), "cash");
            a.cashReserved = Limits.parseDecimal(cash.get(1), "cash");
            ((Map<String, Object>) m.get("shares")).forEach((sym, hv) -> {
                long[] h = a.shares.get(sym);
                if (h == null) throw new IllegalArgumentException("snapshot has unknown symbol " + sym);
                List<Object> l = (List<Object>) hv;
                h[0] = Limits.parseDecimal(l.get(0), "shares");
                h[1] = Limits.parseDecimal(l.get(1), "shares");
            });
        });
        for (Object raw : (List<Object>) st.get("orders")) {
            List<Object> f = (List<Object>) raw;
            Order o = new Order((String) f.get(0), (String) f.get(1), (String) f.get(2), Side.valueOf((String) f.get(3)),
                    Limits.parseDecimal(f.get(4), "limit"), Limits.parseDecimal(f.get(5), "lots"), Tif.valueOf((String) f.get(6)),
                    Limits.parseDecimal(f.get(7), "seq"));
            if (!e.instruments.containsKey(o.symbol) || !e.accounts.containsKey(o.accountId)) {
                throw new IllegalArgumentException("snapshot order " + o.id + " refers to unknown account or symbol");
            }
            o.remainingLots = Limits.parseDecimal(f.get(8), "remaining");
            o.filledLots = Limits.parseDecimal(f.get(9), "filled");
            o.terminatedLots = Limits.parseDecimal(f.get(10), "terminated");
            o.status = OrderStatus.valueOf((String) f.get(11));
            o.reason = (String) f.get(12);
            o.replacedBy = (String) f.get(13);
            e.orders.put(o.id, o);
        }
        Map<String, Object> bk = (Map<String, Object>) st.get("books");
        bk.forEach((sym, raw) -> {
            Book b = e.books.get(sym);
            if (b == null) throw new IllegalArgumentException("snapshot has unknown book " + sym);
            Map<String, Object> sides = (Map<String, Object>) raw;
            for (Side side : Side.values()) {
                for (Object lv : (List<Object>) sides.get(side == Side.BUY ? "bids" : "asks")) {
                    List<Object> l = (List<Object>) lv;
                    long price = Limits.parseDecimal(l.get(0), "price");
                    Level level = new Level(price);
                    for (Object idRaw : (List<Object>) l.get(1)) {
                        Order o = e.orders.get((String) idRaw);
                        if (o == null || o.status != OrderStatus.OPEN || o.side != side || o.limitTicks != price
                                || !o.symbol.equals(sym)) {
                            throw new IllegalArgumentException("snapshot book entry " + idRaw + " does not match its order");
                        }
                        level.queue.put(o.id, o);
                        level.totalLots = Math.addExact(level.totalLots, o.remainingLots);
                        e.openCount++;
                    }
                    if (level.queue.isEmpty()) throw new IllegalArgumentException("snapshot has an empty price level");
                    b.side(side).put(price, level);
                }
            }
        });
        for (Object raw : (List<Object>) st.get("trades")) {
            List<Object> f = (List<Object>) raw;
            e.trades.add(new Trade((String) f.get(0), Limits.parseDecimal(f.get(1), "seq"), (String) f.get(2),
                    Limits.parseDecimal(f.get(3), "lots"), Limits.parseDecimal(f.get(4), "price"), Side.valueOf((String) f.get(5)),
                    (String) f.get(6), (String) f.get(7)));
        }
        if (e.openCount != Limits.parseDecimal(st.get("openCount"), "openCount")) {
            throw new IllegalArgumentException("snapshot open order count does not match its books");
        }
        List<String> bad = e.checkInvariants();
        if (!bad.isEmpty()) throw new IllegalArgumentException("restored state breaks invariants: " + bad);
        return e;
    }

    // ------------------------------------------------------------------ internals

    private static final class Account {
        final String id;
        long cashAvailable;
        long cashReserved;
        final TreeMap<String, long[]> shares = new TreeMap<>();

        Account(String id) {
            this.id = id;
        }

        long sharesAvailable(String symbol) {
            return shares.get(symbol)[0];
        }
    }

    private static final class Book {
        final TreeMap<Long, Level> bids = new TreeMap<>();
        final TreeMap<Long, Level> asks = new TreeMap<>();

        TreeMap<Long, Level> side(Side side) {
            return side == Side.BUY ? bids : asks;
        }
    }

    private static final class Level {
        final long price;
        final LinkedHashMap<String, Order> queue = new LinkedHashMap<>();
        long totalLots;

        Level(long price) {
            this.price = price;
        }
    }

    private final class Ctx {
        final long seq;
        final List<Event> events = new ArrayList<>();
        final List<LedgerDelta> deltas = new ArrayList<>();
        int tradeNo;

        Ctx(long seq) {
            this.seq = seq;
        }

        void event(String type, String... kv) {
            events.add(Event.of(events.size(), type, kv));
        }

        void delta(String account, String asset, String bucket, long d) {
            if (d != 0) deltas.add(new LedgerDelta(account, asset, bucket, d));
        }
    }

    private static final class Reject extends RuntimeException {
        final String reason;

        Reject(String reason) {
            super(reason, null, false, false);
            this.reason = reason;
        }
    }
}
