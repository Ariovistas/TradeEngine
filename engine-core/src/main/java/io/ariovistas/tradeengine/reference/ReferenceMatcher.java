package io.ariovistas.tradeengine.reference;

import io.ariovistas.tradeengine.core.AccountSpec;
import io.ariovistas.tradeengine.core.Command;
import io.ariovistas.tradeengine.core.Instrument;
import io.ariovistas.tradeengine.core.Limits;
import io.ariovistas.tradeengine.core.Manifest;
import io.ariovistas.tradeengine.core.Side;
import io.ariovistas.tradeengine.core.Tif;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Deliberately slow, independent oracle for the matching rules. It keeps every order in one list,
 * re-sorts the candidates for every fill and does all money and share arithmetic with BigInteger.
 * It shares no code with {@code Engine} except the manifest and command types, so agreement
 * between the two is real evidence that the fast engine implements the rules.
 */
public final class ReferenceMatcher {

    private final String runId;
    private final Map<String, Instrument> instruments = new TreeMap<>();
    private final Map<String, BigInteger[]> cash = new TreeMap<>();            // [available, reserved]
    private final Map<String, BigInteger[]> shares = new TreeMap<>();          // key account|symbol
    private final List<ROrder> orders = new ArrayList<>();
    private String status = "DRAFT";
    private long seq;

    public ReferenceMatcher(Manifest manifest) {
        this.runId = manifest.runId();
        for (Instrument i : manifest.instruments()) instruments.put(i.symbol(), i);
        for (AccountSpec a : manifest.accounts()) {
            cash.put(a.accountId(), new BigInteger[] {BigInteger.valueOf(a.cash()), BigInteger.ZERO});
            for (String sym : instruments.keySet()) {
                shares.put(a.accountId() + "|" + sym,
                        new BigInteger[] {BigInteger.valueOf(a.shares().getOrDefault(sym, 0L)), BigInteger.ZERO});
            }
        }
    }

    /** Applies one command and returns its events as one-line strings, in order. */
    public List<String> apply(Command cmd) {
        seq++;
        List<String> out = new ArrayList<>();
        String reject = switch (cmd) {
            case Command.NewOrder n -> newOrder(n, out);
            case Command.Cancel c -> cancel(c, out);
            case Command.Replace r -> replace(r, out);
            case Command.Lifecycle l -> lifecycle(l, out);
        };
        if (reject != null) {
            if (!out.isEmpty()) throw new IllegalStateException("oracle bug");
            String type = cmd instanceof Command.Lifecycle ? "CommandRejected" : "OrderRejected";
            out.add(type + " command=" + cmd.type() + " reason=" + reject);
        }
        return out;
    }

    private String newOrder(Command.NewOrder n, List<String> out) {
        if (!status.equals("ACTIVE")) return "RUN_NOT_ACTIVE";
        if (!cash.containsKey(n.accountId())) return "UNKNOWN_ACCOUNT";
        Instrument ins = instruments.get(n.symbol());
        if (ins == null) return "UNKNOWN_INSTRUMENT";
        String terms = terms(ins, n.limitTicks(), n.lots());
        if (terms != null) return terms;
        long open = orders.stream().filter(o -> o.open).count();
        if (open >= Limits.MAX_OPEN_ORDERS) return "OPEN_ORDER_LIMIT";
        if (n.side() == Side.BUY) {
            if (cash.get(n.accountId())[0].compareTo(notional(ins, n.limitTicks(), n.lots())) < 0) return "INSUFFICIENT_CASH";
        } else {
            if (shares.get(n.accountId() + "|" + n.symbol())[0].compareTo(units(ins, n.lots())) < 0) return "INSUFFICIENT_SHARES";
        }
        accept(n.accountId(), ins, n.side(), n.limitTicks(), n.lots(), n.tif(), null, out);
        return null;
    }

    private String terms(Instrument ins, long limit, long lots) {
        if (lots < 1 || lots > ins.maxLots()) return "LOTS_OUT_OF_RANGE";
        if (limit < 1 || limit > Limits.MAX_TICK_PRICE) return "PRICE_OUT_OF_RANGE";
        if (notional(ins, limit, lots).compareTo(BigInteger.valueOf(Limits.MAX_NOTIONAL_MINOR)) > 0) return "NOTIONAL_LIMIT";
        return null;
    }

    private String cancel(Command.Cancel c, List<String> out) {
        ROrder o = find(c.orderId());
        if (o == null) return "UNKNOWN_ORDER";
        if (!o.account.equals(c.accountId())) return "NOT_OWNER";
        if (!o.open) return "ORDER_NOT_OPEN";
        out.add("OrderCanceled canceledLots=" + o.remaining + " orderId=" + o.id + " reason=REQUESTED");
        terminate(o);
        return null;
    }

    private String replace(Command.Replace r, List<String> out) {
        if (!status.equals("ACTIVE")) return "RUN_NOT_ACTIVE";
        ROrder o = find(r.orderId());
        if (o == null) return "UNKNOWN_ORDER";
        if (!o.account.equals(r.accountId())) return "NOT_OWNER";
        if (!o.open) return "ORDER_NOT_OPEN";
        Instrument ins = instruments.get(o.symbol);
        String terms = terms(ins, r.limitTicks(), r.lots());
        if (terms != null) return terms;
        if (o.side == Side.BUY) {
            BigInteger have = cash.get(o.account)[0].add(notional(ins, o.limit, o.remaining));
            if (have.compareTo(notional(ins, r.limitTicks(), r.lots())) < 0) return "INSUFFICIENT_CASH";
        } else {
            BigInteger have = shares.get(o.account + "|" + o.symbol)[0].add(units(ins, o.remaining));
            if (have.compareTo(units(ins, r.lots())) < 0) return "INSUFFICIENT_SHARES";
        }
        out.add("OrderCanceled canceledLots=" + o.remaining + " orderId=" + o.id + " reason=REPLACED");
        terminate(o);
        accept(o.account, ins, o.side, r.limitTicks(), r.lots(), r.tif(), o.id, out);
        return null;
    }

    private String lifecycle(Command.Lifecycle l, List<String> out) {
        switch (l.action()) {
            case ACTIVATE -> {
                if (!status.equals("DRAFT")) return "INVALID_TRANSITION";
                status = "ACTIVE";
                out.add("RunActivated");
            }
            case PAUSE -> {
                if (!status.equals("ACTIVE")) return "INVALID_TRANSITION";
                status = "PAUSED";
                out.add("RunPaused");
            }
            case RESUME -> {
                if (!status.equals("PAUSED")) return "INVALID_TRANSITION";
                status = "ACTIVE";
                out.add("RunResumed");
            }
            case CLOSE -> {
                if (!status.equals("ACTIVE") && !status.equals("PAUSED")) return "INVALID_TRANSITION";
                for (ROrder o : List.copyOf(orders)) {
                    if (!o.open) continue;
                    out.add("OrderCanceled canceledLots=" + o.remaining + " orderId=" + o.id + " reason=RUN_CLOSED");
                    terminate(o);
                }
                status = "CLOSED";
                out.add("RunClosed");
            }
        }
        return null;
    }

    private void accept(String account, Instrument ins, Side side, long limit, long lots, Tif tif, String replaces,
                        List<String> out) {
        ROrder in = new ROrder(runId + ":" + seq, account, ins.symbol(), side, limit, lots, tif, seq);
        orders.add(in);
        if (side == Side.BUY) move(cash.get(account), notional(ins, limit, lots));
        else move(shares.get(account + "|" + ins.symbol()), units(ins, lots));
        out.add("OrderAccepted accountId=" + account + " limitTicks=" + limit + " lots=" + lots + " orderId=" + in.id
                + " side=" + side + " symbol=" + ins.symbol() + " tif=" + tif);
        if (replaces != null) out.add("ReplaceLinked newOrderId=" + in.id + " oldOrderId=" + replaces);

        int tradeNo = 0;
        boolean selfTrade = false;
        while (in.remaining > 0) {
            List<ROrder> book = new ArrayList<>();
            for (ROrder o : orders) if (o.open && o.onBook && o.symbol.equals(in.symbol) && o.side != side) book.add(o);
            if (book.isEmpty()) break;
            Comparator<ROrder> byPrice = Comparator.comparingLong(o -> o.limit);
            if (side == Side.SELL) byPrice = byPrice.reversed();
            book.sort(byPrice.thenComparingLong(o -> o.seq));
            ROrder best = book.get(0);
            boolean crosses = side == Side.BUY ? best.limit <= limit : best.limit >= limit;
            if (!crosses) break;
            if (best.account.equals(account)) {
                selfTrade = true;
                break;
            }
            long fill = Math.min(in.remaining, best.remaining);
            ROrder buy = side == Side.BUY ? in : best;
            ROrder sell = side == Side.BUY ? best : in;
            BigInteger u = units(ins, fill);
            BigInteger reserved = notional(ins, buy.limit, fill);
            BigInteger paid = notional(ins, best.limit, fill);
            BigInteger[] bc = cash.get(buy.account);
            bc[1] = bc[1].subtract(reserved);
            bc[0] = bc[0].add(reserved.subtract(paid));
            BigInteger[] sc = cash.get(sell.account);
            sc[0] = sc[0].add(paid);
            BigInteger[] ss = shares.get(sell.account + "|" + ins.symbol());
            ss[1] = ss[1].subtract(u);
            BigInteger[] bs = shares.get(buy.account + "|" + ins.symbol());
            bs[0] = bs[0].add(u);
            in.remaining -= fill;
            best.remaining -= fill;
            tradeNo++;
            out.add("TradeExecuted aggressorSide=" + side + " lots=" + fill + " makerOrderId=" + best.id
                    + " priceTicks=" + best.limit + " symbol=" + ins.symbol() + " takerOrderId=" + in.id
                    + " tradeId=T" + seq + "." + tradeNo);
            if (best.remaining == 0) {
                best.open = false;
                out.add("OrderFilled orderId=" + best.id);
            }
        }
        if (in.remaining == 0) {
            in.open = false;
            out.add("OrderFilled orderId=" + in.id);
        } else if (selfTrade) {
            out.add("OrderCanceled canceledLots=" + in.remaining + " orderId=" + in.id + " reason=SELF_TRADE_PREVENTED");
            terminate(in);
        } else if (tif == Tif.GTC) {
            in.onBook = true;
            out.add("OrderRested orderId=" + in.id + " priceTicks=" + limit + " remainingLots=" + in.remaining);
        } else {
            out.add("OrderExpired expiredLots=" + in.remaining + " orderId=" + in.id);
            terminate(in);
        }
    }

    private void terminate(ROrder o) {
        Instrument ins = instruments.get(o.symbol);
        if (o.side == Side.BUY) unmove(cash.get(o.account), notional(ins, o.limit, o.remaining));
        else unmove(shares.get(o.account + "|" + o.symbol), units(ins, o.remaining));
        o.remaining = 0;
        o.open = false;
        o.onBook = false;
    }

    private static void move(BigInteger[] bucket, BigInteger amount) {
        bucket[0] = bucket[0].subtract(amount);
        bucket[1] = bucket[1].add(amount);
    }

    private static void unmove(BigInteger[] bucket, BigInteger amount) {
        bucket[0] = bucket[0].add(amount);
        bucket[1] = bucket[1].subtract(amount);
    }

    private static BigInteger units(Instrument ins, long lots) {
        return BigInteger.valueOf(lots).multiply(BigInteger.valueOf(ins.lotSize()));
    }

    private static BigInteger notional(Instrument ins, long ticks, long lots) {
        return BigInteger.valueOf(ticks).multiply(BigInteger.valueOf(ins.tickValueMinor())).multiply(units(ins, lots));
    }

    private ROrder find(String id) {
        for (ROrder o : orders) if (o.id.equals(id)) return o;
        return null;
    }

    /** Balances as "account|asset|bucket" -> value, for comparison with the engine. */
    public Map<String, String> balances() {
        Map<String, String> m = new TreeMap<>();
        cash.forEach((a, c) -> {
            m.put(a + "|CASH|available", c[0].toString());
            m.put(a + "|CASH|reserved", c[1].toString());
        });
        shares.forEach((k, s) -> {
            m.put(k + "|available", s[0].toString());
            m.put(k + "|reserved", s[1].toString());
        });
        return m;
    }

    private static final class ROrder {
        final String id;
        final String account;
        final String symbol;
        final Side side;
        final long limit;
        final Tif tif;
        final long seq;
        long remaining;
        boolean open = true;
        boolean onBook;

        ROrder(String id, String account, String symbol, Side side, long limit, long lots, Tif tif, long seq) {
            this.id = id;
            this.account = account;
            this.symbol = symbol;
            this.side = side;
            this.limit = limit;
            this.remaining = lots;
            this.tif = tif;
            this.seq = seq;
        }
    }
}
