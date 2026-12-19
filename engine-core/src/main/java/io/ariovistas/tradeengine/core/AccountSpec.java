package io.ariovistas.tradeengine.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

/** Genesis balances for one simulated participant account. */
public record AccountSpec(String accountId, long cash, SortedMap<String, Long> shares) {

    public AccountSpec {
        if (accountId == null || !accountId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,31}")) {
            throw new ManifestException("accountId must be 1-32 letters, digits, '_' or '-'");
        }
        if (cash < 0) throw new ManifestException(accountId + ": cash must be >= 0");
        shares = new TreeMap<>(shares == null ? Map.of() : shares);
        for (Map.Entry<String, Long> e : shares.entrySet()) {
            if (e.getValue() == null || e.getValue() < 0) {
                throw new ManifestException(accountId + ": shares must be >= 0");
            }
        }
    }

    public Map<String, Object> toCanon() {
        Map<String, Object> s = new LinkedHashMap<>();
        shares.forEach(s::put);
        return Canon.map("accountId", accountId, "cash", cash, "shares", s);
    }

    @SuppressWarnings("unchecked")
    public static AccountSpec fromCanon(Map<String, Object> m) {
        SortedMap<String, Long> shares = new TreeMap<>();
        Object raw = m.get("shares");
        if (raw != null) {
            if (!(raw instanceof Map)) throw new ManifestException("shares must be an object");
            ((Map<String, Object>) raw).forEach((k, v) -> shares.put(k, Limits.parseDecimal(v, "shares")));
        }
        return new AccountSpec((String) m.get("accountId"), Limits.parseDecimal(m.get("cash"), "cash"), shares);
    }
}
