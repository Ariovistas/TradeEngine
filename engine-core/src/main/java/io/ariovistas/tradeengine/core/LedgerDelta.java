package io.ariovistas.tradeengine.core;

import java.util.Map;

/**
 * One signed change to one balance bucket. {@code asset} is "CASH" or a symbol; {@code bucket} is
 * "available" or "reserved". Replaying all deltas from genesis rebuilds every balance.
 */
public record LedgerDelta(String accountId, String asset, String bucket, long delta) {

    public static final String CASH = "CASH";
    public static final String AVAILABLE = "available";
    public static final String RESERVED = "reserved";

    public Map<String, Object> toCanon() {
        // delta may be negative, so it is written with an explicit sign
        return Canon.map("accountId", accountId, "asset", asset, "bucket", bucket, "delta", Long.toString(delta));
    }

    public static LedgerDelta fromCanon(Map<String, Object> m) {
        String d = (String) m.get("delta");
        if (d == null || !d.matches("-?(0|[1-9][0-9]{0,17})")) throw new IllegalArgumentException("bad delta");
        return new LedgerDelta((String) m.get("accountId"), (String) m.get("asset"), (String) m.get("bucket"),
                Long.parseLong(d));
    }
}
