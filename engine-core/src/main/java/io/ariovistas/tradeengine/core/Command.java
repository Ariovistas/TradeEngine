package io.ariovistas.tradeengine.core;

import java.util.Map;

/** Every state change in a run is one of these commands, applied in sequence by a single writer. */
public sealed interface Command {

    String type();

    Map<String, Object> toCanon();

    /** Hash of the command body, used to detect an idempotency key reused with a different body. */
    default String requestHash() {
        return Canon.hash(toCanon());
    }

    record NewOrder(String accountId, String symbol, Side side, long limitTicks, long lots, Tif tif) implements Command {
        public NewOrder {
            requireAll(accountId, symbol, side, tif);
        }

        public String type() { return "NewOrder"; }

        public Map<String, Object> toCanon() {
            return Canon.map("type", type(), "accountId", accountId, "symbol", symbol, "side", side.name(),
                    "limitTicks", limitTicks, "lots", lots, "tif", tif.name());
        }
    }

    record Cancel(String accountId, String orderId) implements Command {
        public Cancel {
            requireAll(accountId, orderId);
        }

        public String type() { return "Cancel"; }

        public Map<String, Object> toCanon() {
            return Canon.map("type", type(), "accountId", accountId, "orderId", orderId);
        }
    }

    /** Atomic cancel-and-replace. The new order keeps side and symbol and joins the back of the queue. */
    record Replace(String accountId, String orderId, long limitTicks, long lots, Tif tif) implements Command {
        public Replace {
            requireAll(accountId, orderId, tif);
        }

        public String type() { return "Replace"; }

        public Map<String, Object> toCanon() {
            return Canon.map("type", type(), "accountId", accountId, "orderId", orderId,
                    "limitTicks", limitTicks, "lots", lots, "tif", tif.name());
        }
    }

    record Lifecycle(Action action) implements Command {
        public enum Action { ACTIVATE, PAUSE, RESUME, CLOSE }

        public Lifecycle {
            requireAll(action);
        }

        public String type() { return "Lifecycle"; }

        public Map<String, Object> toCanon() {
            return Canon.map("type", type(), "action", action.name());
        }
    }

    static Command fromCanon(Map<String, Object> m) {
        Object type = m.get("type");
        if (!(type instanceof String t)) throw new IllegalArgumentException("command type missing");
        return switch (t) {
            case "NewOrder" -> new NewOrder(str(m, "accountId"), str(m, "symbol"), Side.valueOf(str(m, "side")),
                    Limits.parseDecimal(m.get("limitTicks"), "limitTicks"), Limits.parseDecimal(m.get("lots"), "lots"),
                    Tif.valueOf(str(m, "tif")));
            case "Cancel" -> new Cancel(str(m, "accountId"), str(m, "orderId"));
            case "Replace" -> new Replace(str(m, "accountId"), str(m, "orderId"),
                    Limits.parseDecimal(m.get("limitTicks"), "limitTicks"), Limits.parseDecimal(m.get("lots"), "lots"),
                    Tif.valueOf(str(m, "tif")));
            case "Lifecycle" -> new Lifecycle(Lifecycle.Action.valueOf(str(m, "action")));
            default -> throw new IllegalArgumentException("unknown command type " + t);
        };
    }

    private static String str(Map<String, Object> m, String k) {
        if (!(m.get(k) instanceof String s)) throw new IllegalArgumentException(k + " missing");
        return s;
    }

    private static void requireAll(Object... values) {
        for (Object v : values) if (v == null) throw new IllegalArgumentException("command field missing");
    }
}
