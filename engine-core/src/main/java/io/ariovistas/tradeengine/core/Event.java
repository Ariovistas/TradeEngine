package io.ariovistas.tradeengine.core;

import java.util.Collections;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

/** One fact inside a committed batch. Field values are strings, so the canonical form has no numbers. */
public record Event(int index, String type, SortedMap<String, String> data) {

    public Event {
        data = Collections.unmodifiableSortedMap(new TreeMap<>(data));
    }

    public static Event of(int index, String type, String... kv) {
        if (kv.length % 2 != 0) throw new IllegalArgumentException("odd key/value count");
        TreeMap<String, String> d = new TreeMap<>();
        for (int i = 0; i < kv.length; i += 2) d.put(kv[i], kv[i + 1]);
        return new Event(index, type, d);
    }

    public String get(String key) {
        return data.get(key);
    }

    public Map<String, Object> toCanon() {
        return Canon.map("index", (long) index, "type", type, "data", new TreeMap<String, Object>(data));
    }

    @SuppressWarnings("unchecked")
    public static Event fromCanon(Map<String, Object> m) {
        TreeMap<String, String> d = new TreeMap<>();
        ((Map<String, Object>) m.get("data")).forEach((k, v) -> d.put(k, (String) v));
        return new Event((int) Limits.parseDecimal(m.get("index"), "index"), (String) m.get("type"), d);
    }

    /** Compact one-line form, used by the differential oracle comparison. */
    public String line() {
        StringBuilder sb = new StringBuilder(type);
        data.forEach((k, v) -> sb.append(' ').append(k).append('=').append(v));
        return sb.toString();
    }
}
