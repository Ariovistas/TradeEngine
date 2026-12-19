package io.ariovistas.tradeengine.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Builds the client-facing receipt for a committed batch. */
public final class Receipts {
    private Receipts() {}

    public static Map<String, Object> of(Batch b) {
        Map<String, Object> r = Canon.map("seq", Long.toString(b.seq()), "outcome", b.outcome(),
                "command", b.command().get("type"), "hash", b.hash());
        String orderId = null;
        String status = null;
        String reason = null;
        long filled = 0;
        List<Object> fills = new ArrayList<>();
        for (Event e : b.events()) {
            switch (e.type()) {
                case "OrderRejected", "CommandRejected" -> { status = "REJECTED"; reason = e.get("reason"); }
                case "OrderAccepted" -> { orderId = e.get("orderId"); status = "OPEN"; }
                case "TradeExecuted" -> {
                    if (e.get("takerOrderId").equals(orderId)) {
                        filled += Long.parseLong(e.get("lots"));
                        fills.add(Canon.map("tradeId", e.get("tradeId"), "lots", e.get("lots"),
                                "priceTicks", e.get("priceTicks")));
                    }
                }
                case "OrderFilled" -> { if (e.get("orderId").equals(orderId)) status = "FILLED"; }
                case "OrderExpired" -> { if (e.get("orderId").equals(orderId)) status = "EXPIRED"; }
                case "OrderCanceled" -> {
                    if (orderId == null && "Cancel".equals(b.command().get("type"))) {
                        r.put("orderId", e.get("orderId"));
                        r.put("canceledLots", e.get("canceledLots"));
                        status = "CANCELED";
                    } else if (e.get("orderId").equals(orderId)) {
                        status = "CANCELED";
                        reason = e.get("reason");
                    }
                }
                case "ReplaceLinked" -> r.put("replacedOrderId", e.get("oldOrderId"));
                case "RunActivated" -> status = "ACTIVE";
                case "RunPaused" -> status = "PAUSED";
                case "RunResumed" -> status = "ACTIVE";
                case "RunClosed" -> status = "CLOSED";
                default -> { }
            }
        }
        if (orderId != null) {
            r.put("orderId", orderId);
            r.put("filledLots", Long.toString(filled));
            r.put("fills", fills);
        }
        if (status != null) r.put("status", status);
        if (reason != null) r.put("reason", reason);
        return r;
    }
}
