package io.ariovistas.tradeengine.core;

import java.util.Map;

/** A fill. Executes at the resting (maker) order's price. */
public record Trade(String tradeId, long seq, String symbol, long lots, long priceTicks, Side aggressorSide,
                    String makerOrderId, String takerOrderId) {

    /** Public tape entry: no account identifiers. */
    public Map<String, Object> toPublicView() {
        return Canon.map("tradeId", tradeId, "seq", Long.toString(seq), "symbol", symbol, "lots", Long.toString(lots),
                "priceTicks", Long.toString(priceTicks), "aggressorSide", aggressorSide.name());
    }
}
