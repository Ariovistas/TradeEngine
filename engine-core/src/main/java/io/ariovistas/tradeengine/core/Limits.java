package io.ariovistas.tradeengine.core;

/** Checked bounds from the plan's numerical contract. All arithmetic stays far inside a long. */
public final class Limits {
    private Limits() {}

    public static final long MAX_TICK_PRICE = 1_000_000L;
    public static final long MAX_TICK_VALUE_MINOR = 100L;
    public static final long MAX_LOT_SIZE = 100L;
    public static final long MAX_LOTS_PER_ORDER = 1_000L;
    public static final long MAX_NOTIONAL_MINOR = 10_000_000_000_000L;      // 10^13
    public static final long MAX_RUN_CASH_MINOR = 1_000_000_000_000_000L;   // 10^15
    public static final long MAX_SHARES_PER_INSTRUMENT = 1_000_000_000L;    // 10^9
    public static final int MAX_INSTRUMENTS = 16;
    public static final int MAX_ACCOUNTS = 100;
    public static final int MAX_OPEN_ORDERS = 50_000;

    /** Parses a non-negative decimal string such as "105". Rejects signs, decimals, exponents and leading zeros. */
    public static long parseDecimal(Object value, String field) {
        if ((value instanceof Long || value instanceof Integer) && ((Number) value).longValue() >= 0) {
            return ((Number) value).longValue(); // an in-memory canonical map, not yet serialized
        }
        if (!(value instanceof String s) || !s.matches("0|[1-9][0-9]{0,17}")) {
            throw new IllegalArgumentException(field + " must be a whole number written as a decimal string");
        }
        return Long.parseLong(s);
    }
}
