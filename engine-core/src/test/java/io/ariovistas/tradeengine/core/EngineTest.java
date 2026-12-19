package io.ariovistas.tradeengine.core;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

class EngineTest {

    static Command.NewOrder order(String acct, String sym, Side side, long limit, long lots, Tif tif) {
        return new Command.NewOrder(acct, sym, side, limit, lots, tif);
    }

    static Engine active(Manifest m) {
        Engine e = new Engine(m);
        assertEquals(Batch.ACCEPTED, e.apply(new Command.Lifecycle(Command.Lifecycle.Action.ACTIVATE)).outcome());
        return e;
    }

    static Batch ok(Engine e, Command c) {
        Batch b = e.apply(c);
        assertEquals(Batch.ACCEPTED, b.outcome(), () -> "expected accepted: " + b.events());
        assertTrue(e.checkInvariants().isEmpty(), () -> "invariants: " + e.checkInvariants());
        return b;
    }

    static String reason(Batch b) {
        assertEquals(Batch.REJECTED, b.outcome());
        return b.events().get(0).get("reason");
    }

    static long count(Batch b, String type) {
        return b.events().stream().filter(ev -> ev.type().equals(type)).count();
    }

    @Test
    void workedExampleFromThePlan() {
        Engine e = active(Fixtures.demo("demo-01"));
        assertEquals(1000, e.cashAvailable("A"));
        assertEquals(10, e.sharesAvailable("B", "SIM-A"));

        ok(e, order("B", "SIM-A", Side.SELL, 100, 4, Tif.GTC));
        assertEquals(6, e.sharesAvailable("B", "SIM-A"));
        assertEquals(4, e.sharesReserved("B", "SIM-A"));

        Batch buy = ok(e, order("A", "SIM-A", Side.BUY, 105, 6, Tif.GTC));
        Map<String, Object> r = Receipts.of(buy);
        assertEquals("4", r.get("filledLots"));
        assertEquals(1, e.trades().size());
        assertEquals(100, e.trades().get(0).priceTicks(), "trade executes at the resting price");
        assertEquals(390, e.cashAvailable("A"));
        assertEquals(210, e.cashReserved("A"));
        assertEquals(4, e.sharesAvailable("A", "SIM-A"));
        assertEquals(400, e.cashAvailable("B"));
        assertEquals(0, e.sharesReserved("B", "SIM-A"));

        String id = (String) r.get("orderId");
        Batch cancel = ok(e, new Command.Cancel("A", id));
        assertEquals("2", Receipts.of(cancel).get("canceledLots"));
        assertEquals(600, e.cashAvailable("A"));
        assertEquals(0, e.cashReserved("A"));

        assertEquals("ORDER_NOT_OPEN", reason(e.apply(new Command.Cancel("A", id))));
        assertEquals(600, e.cashAvailable("A"), "a second cancel releases nothing");
    }

    @Test
    void pricePriorityThenTimePriority() {
        Engine e = active(Fixtures.lab("lab-01"));
        String first = (String) Receipts.of(ok(e, order("P01", "SIM-A", Side.SELL, 100, 5, Tif.GTC))).get("orderId");
        String second = (String) Receipts.of(ok(e, order("P02", "SIM-A", Side.SELL, 100, 5, Tif.GTC))).get("orderId");
        String better = (String) Receipts.of(ok(e, order("P03", "SIM-A", Side.SELL, 99, 5, Tif.GTC))).get("orderId");

        Batch buy = ok(e, order("P04", "SIM-A", Side.BUY, 100, 8, Tif.GTC));
        List<Event> trades = buy.events().stream().filter(ev -> ev.type().equals("TradeExecuted")).toList();
        assertEquals(2, trades.size());
        assertEquals(better, trades.get(0).get("makerOrderId"), "better price fills first");
        assertEquals("99", trades.get(0).get("priceTicks"));
        assertEquals(first, trades.get(1).get("makerOrderId"), "earlier order at the same price fills next");
        assertEquals("3", trades.get(1).get("lots"));
        assertEquals(2, e.order(first).remainingLots());
        assertEquals(5, e.order(second).remainingLots());
        assertEquals(OrderStatus.FILLED, e.order((String) Receipts.of(buy).get("orderId")).status());
    }

    @Test
    void iocRemainderExpiresAndReleasesItsReservation() {
        Engine e = active(Fixtures.lab("lab-01"));
        ok(e, order("P01", "SIM-A", Side.SELL, 100, 3, Tif.GTC));
        long before = e.cashAvailable("P02");
        Batch b = ok(e, order("P02", "SIM-A", Side.BUY, 101, 10, Tif.IOC));
        assertEquals("EXPIRED", Receipts.of(b).get("status"));
        assertEquals(1, count(b, "OrderExpired"));
        assertEquals(before - 300, e.cashAvailable("P02"), "paid 3 x 100, nothing left reserved");
        assertEquals(0, e.cashReserved("P02"));
        assertEquals(0, e.openOrderCount());
    }

    @Test
    void selfTradePreventionCancelsTheIncomingRemainder() {
        Engine e = active(Fixtures.lab("lab-01"));
        String resting = (String) Receipts.of(ok(e, order("P01", "SIM-A", Side.SELL, 100, 5, Tif.GTC))).get("orderId");
        Batch b = ok(e, order("P01", "SIM-A", Side.BUY, 101, 5, Tif.GTC));
        assertEquals(0, count(b, "TradeExecuted"));
        assertEquals("SELF_TRADE_PREVENTED", Receipts.of(b).get("reason"));
        assertEquals(OrderStatus.OPEN, e.order(resting).status());
        assertEquals(0, e.cashReserved("P01"));
    }

    @Test
    void replaceIsAtomicAndLosesTimePriority() {
        Engine e = active(Fixtures.lab("lab-01"));
        String a = (String) Receipts.of(ok(e, order("P01", "SIM-A", Side.SELL, 100, 5, Tif.GTC))).get("orderId");
        String b = (String) Receipts.of(ok(e, order("P02", "SIM-A", Side.SELL, 100, 5, Tif.GTC))).get("orderId");
        Batch rep = ok(e, new Command.Replace("P01", a, 100, 5, Tif.GTC));
        assertEquals(1, count(rep, "ReplaceLinked"));
        assertEquals(OrderStatus.REPLACED, e.order(a).status());
        Batch buy = ok(e, order("P03", "SIM-A", Side.BUY, 100, 5, Tif.GTC));
        Event t = buy.events().stream().filter(ev -> ev.type().equals("TradeExecuted")).findFirst().orElseThrow();
        assertEquals(b, t.get("makerOrderId"), "the replaced order went to the back of the queue");

        long cash = e.cashAvailable("P04");
        String bid = (String) Receipts.of(ok(e, order("P04", "SIM-A", Side.BUY, 50, 10, Tif.GTC))).get("orderId");
        Batch tooBig = e.apply(new Command.Replace("P04", bid, 100_000, 1000, Tif.GTC));
        assertEquals("INSUFFICIENT_CASH", reason(tooBig));
        assertEquals(OrderStatus.OPEN, e.order(bid).status(), "a rejected replace leaves the old order untouched");
        assertEquals(cash - 500, e.cashAvailable("P04"));
    }

    @Test
    void lifecycleGatesCommands() {
        Engine e = new Engine(Fixtures.demo("demo-01"));
        assertEquals("RUN_NOT_ACTIVE", reason(e.apply(order("A", "SIM-A", Side.BUY, 10, 1, Tif.GTC))));
        ok(e, new Command.Lifecycle(Command.Lifecycle.Action.ACTIVATE));
        assertEquals("INVALID_TRANSITION", reason(e.apply(new Command.Lifecycle(Command.Lifecycle.Action.ACTIVATE))));
        String id = (String) Receipts.of(ok(e, order("A", "SIM-A", Side.BUY, 10, 5, Tif.GTC))).get("orderId");
        ok(e, new Command.Lifecycle(Command.Lifecycle.Action.PAUSE));
        assertEquals("RUN_NOT_ACTIVE", reason(e.apply(order("A", "SIM-A", Side.BUY, 10, 1, Tif.GTC))));
        ok(e, new Command.Lifecycle(Command.Lifecycle.Action.RESUME));
        ok(e, new Command.Lifecycle(Command.Lifecycle.Action.CLOSE));
        assertEquals(OrderStatus.CANCELED, e.order(id).status());
        assertEquals(1000, e.cashAvailable("A"), "closing releases every reservation");
        assertEquals(0, e.openOrderCount());
        assertEquals("INVALID_TRANSITION", reason(e.apply(new Command.Lifecycle(Command.Lifecycle.Action.RESUME))));
    }

    @Test
    void cancelIsAllowedWhilePaused() {
        Engine e = active(Fixtures.demo("demo-01"));
        String id = (String) Receipts.of(ok(e, order("A", "SIM-A", Side.BUY, 10, 5, Tif.GTC))).get("orderId");
        ok(e, new Command.Lifecycle(Command.Lifecycle.Action.PAUSE));
        ok(e, new Command.Cancel("A", id));
        assertEquals(1000, e.cashAvailable("A"));
    }

    @Test
    void rejectionsChangeNoBalanceButAreStillJournaled() {
        Engine e = active(Fixtures.demo("demo-01"));
        String digest = e.stateDigest();
        long seq = e.seq();
        assertEquals("UNKNOWN_ACCOUNT", reason(e.apply(order("Z", "SIM-A", Side.BUY, 10, 1, Tif.GTC))));
        assertEquals("UNKNOWN_INSTRUMENT", reason(e.apply(order("A", "NOPE", Side.BUY, 10, 1, Tif.GTC))));
        assertEquals("LOTS_OUT_OF_RANGE", reason(e.apply(order("A", "SIM-A", Side.BUY, 10, 0, Tif.GTC))));
        assertEquals("LOTS_OUT_OF_RANGE", reason(e.apply(order("A", "SIM-A", Side.BUY, 10, 1001, Tif.GTC))));
        assertEquals("PRICE_OUT_OF_RANGE", reason(e.apply(order("A", "SIM-A", Side.BUY, 0, 1, Tif.GTC))));
        assertEquals("INSUFFICIENT_CASH", reason(e.apply(order("A", "SIM-A", Side.BUY, 1001, 1, Tif.GTC))));
        assertEquals("INSUFFICIENT_SHARES", reason(e.apply(order("B", "SIM-A", Side.SELL, 1, 11, Tif.GTC))));
        assertEquals("UNKNOWN_ORDER", reason(e.apply(new Command.Cancel("A", "demo-01:999"))));
        assertEquals(seq + 8, e.seq(), "every rejection still takes a sequence number");
        assertNotEquals(digest, null);
        assertEquals(1000, e.cashAvailable("A"));
        assertEquals(10, e.sharesAvailable("B", "SIM-A"));
    }

    @Test
    void onlyTheOwnerCanCancel() {
        Engine e = active(Fixtures.demo("demo-01"));
        String id = (String) Receipts.of(ok(e, order("A", "SIM-A", Side.BUY, 10, 5, Tif.GTC))).get("orderId");
        assertEquals("NOT_OWNER", reason(e.apply(new Command.Cancel("B", id))));
        assertEquals(OrderStatus.OPEN, e.order(id).status());
    }

    @Test
    void lotSizeAndTickValueScaleReservations() {
        Engine e = active(Fixtures.lab("lab-01"));
        long cash = e.cashAvailable("P01");
        ok(e, order("P02", "SIM-B", Side.SELL, 18, 2, Tif.GTC));
        Batch buy = ok(e, order("P01", "SIM-B", Side.BUY, 20, 3, Tif.GTC));
        assertEquals("2", Receipts.of(buy).get("filledLots"));
        // reserved 3 x 10 x 20 x 5 = 3000, paid 2 x 10 x 18 x 5 = 1800, still reserved 1 x 10 x 20 x 5 = 1000
        assertEquals(1000, e.cashReserved("P01"), "lots x lot size x ticks x tick value");
        assertEquals(cash - 1800 - 1000, e.cashAvailable("P01"), "price improvement is refunded at once");
        assertEquals(50_000 + 20, e.sharesAvailable("P01", "SIM-B"));
        assertEquals(cash + 1800, e.cashAvailable("P02"));
    }

    @Test
    void largestPossibleOrderStaysExact() {
        // Bounds cap one order at 10^13 minor units, so the notional guard is a backstop; cash decides here.
        Manifest m = new Manifest("big-01", 1, List.of(new Instrument("SIM-X", 100, 100, 1000)),
                List.of(new AccountSpec("A", 1_000_000_000_000L, new TreeMap<>()),
                        new AccountSpec("B", 0, new TreeMap<>(Map.of("SIM-X", 1_000_000L)))));
        Engine e = active(m);
        assertEquals("INSUFFICIENT_CASH", reason(e.apply(order("A", "SIM-X", Side.BUY, 1_000_000, 1000, Tif.GTC))));
        assertEquals(10_000_000_000_000L, m.instrument("SIM-X").notional(1_000_000, 1000));
        ok(e, order("A", "SIM-X", Side.BUY, 100_000, 1000, Tif.GTC));
        assertEquals(1_000_000_000_000L, e.cashReserved("A"));
        assertTrue(e.checkInvariants().isEmpty());
    }

    @Test
    void sameCommandsGiveTheSameHashesAndDigest() {
        List<Command> cmds = List.of(new Command.Lifecycle(Command.Lifecycle.Action.ACTIVATE),
                order("B", "SIM-A", Side.SELL, 100, 4, Tif.GTC), order("A", "SIM-A", Side.BUY, 105, 6, Tif.GTC),
                new Command.Cancel("A", "demo-01:3"));
        Engine one = Engine.replay(Fixtures.demo("demo-01"), cmds);
        Engine two = Engine.replay(Fixtures.demo("demo-01"), cmds);
        assertEquals(one.lastHash(), two.lastHash());
        assertEquals(one.stateDigest(), two.stateDigest());
        Engine other = Engine.replay(Fixtures.demo("demo-02"), cmds.subList(0, 3));
        assertNotEquals(one.lastHash(), other.lastHash());
    }

    @Test
    void publicTradeViewHidesAccounts() {
        Engine e = active(Fixtures.demo("demo-01"));
        ok(e, order("B", "SIM-A", Side.SELL, 100, 4, Tif.GTC));
        ok(e, order("A", "SIM-A", Side.BUY, 105, 6, Tif.GTC));
        String json = Canon.json(e.trades().get(0).toPublicView());
        assertFalse(json.contains("\"A\"") || json.contains("\"B\""), json);
        assertFalse(json.contains("accountId"));
    }
}
