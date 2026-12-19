package io.ariovistas.tradeengine.core;

import java.util.Map;

/**
 * A synthetic instrument. Prices are whole ticks; one tick is worth {@code tickValueMinor} minor
 * currency units per share. Orders are in lots of {@code lotSize} shares.
 */
public record Instrument(String symbol, long tickValueMinor, long lotSize, long maxLots) {

    public Instrument {
        if (symbol == null || !symbol.matches("[A-Z][A-Z0-9-]{0,11}")) {
            throw new ManifestException("symbol must be 1-12 upper-case letters, digits or '-'");
        }
        if (tickValueMinor < 1 || tickValueMinor > Limits.MAX_TICK_VALUE_MINOR) {
            throw new ManifestException(symbol + ": tickValueMinor must be 1.." + Limits.MAX_TICK_VALUE_MINOR);
        }
        if (lotSize < 1 || lotSize > Limits.MAX_LOT_SIZE) {
            throw new ManifestException(symbol + ": lotSize must be 1.." + Limits.MAX_LOT_SIZE);
        }
        if (maxLots < 1 || maxLots > Limits.MAX_LOTS_PER_ORDER) {
            throw new ManifestException(symbol + ": maxLots must be 1.." + Limits.MAX_LOTS_PER_ORDER);
        }
    }

    public long units(long lots) {
        return Math.multiplyExact(lots, lotSize);
    }

    /** Minor currency units for {@code lots} at {@code ticks}. */
    public long notional(long ticks, long lots) {
        return Math.multiplyExact(Math.multiplyExact(ticks, tickValueMinor), units(lots));
    }

    public Map<String, Object> toCanon() {
        return Canon.map("symbol", symbol, "tickValueMinor", tickValueMinor, "lotSize", lotSize, "maxLots", maxLots);
    }

    public static Instrument fromCanon(Map<String, Object> m) {
        return new Instrument((String) m.get("symbol"),
                Limits.parseDecimal(m.get("tickValueMinor"), "tickValueMinor"),
                Limits.parseDecimal(m.get("lotSize"), "lotSize"),
                Limits.parseDecimal(m.get("maxLots"), "maxLots"));
    }
}
