package io.ariovistas.tradeengine.core;

/** An order inside the engine. Terms are fixed; only the quantities and status change. */
public final class Order {
    final String id;
    final String accountId;
    final String symbol;
    final Side side;
    final long limitTicks;
    final long originalLots;
    final Tif tif;
    final long acceptanceSeq;
    long remainingLots;
    long filledLots;
    long terminatedLots;
    OrderStatus status = OrderStatus.OPEN;
    String reason;
    String replacedBy;

    Order(String id, String accountId, String symbol, Side side, long limitTicks, long lots, Tif tif, long seq) {
        this.id = id;
        this.accountId = accountId;
        this.symbol = symbol;
        this.side = side;
        this.limitTicks = limitTicks;
        this.originalLots = lots;
        this.remainingLots = lots;
        this.tif = tif;
        this.acceptanceSeq = seq;
    }

    public String id() { return id; }
    public String accountId() { return accountId; }
    public String symbol() { return symbol; }
    public Side side() { return side; }
    public long limitTicks() { return limitTicks; }
    public long originalLots() { return originalLots; }
    public Tif tif() { return tif; }
    public long acceptanceSeq() { return acceptanceSeq; }
    public long remainingLots() { return remainingLots; }
    public long filledLots() { return filledLots; }
    public long terminatedLots() { return terminatedLots; }
    public OrderStatus status() { return status; }
    public String reason() { return reason; }
    public String replacedBy() { return replacedBy; }

    public java.util.Map<String, Object> toView() {
        java.util.Map<String, Object> m = Canon.map("orderId", id, "accountId", accountId, "symbol", symbol,
                "side", side.name(), "limitTicks", Long.toString(limitTicks), "originalLots", Long.toString(originalLots),
                "remainingLots", Long.toString(remainingLots), "filledLots", Long.toString(filledLots),
                "terminatedLots", Long.toString(terminatedLots), "tif", tif.name(),
                "acceptanceSeq", Long.toString(acceptanceSeq), "status", status.name());
        if (reason != null) m.put("reason", reason);
        if (replacedBy != null) m.put("replacedBy", replacedBy);
        return m;
    }
}
