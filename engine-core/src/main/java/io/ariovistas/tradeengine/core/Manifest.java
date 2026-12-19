package io.ariovistas.tradeengine.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Immutable definition of one experiment run: its seed, synthetic instruments and the genesis
 * balances of each simulated account. Every run's history starts from this manifest's hash.
 */
public record Manifest(String runId, long seed, List<Instrument> instruments, List<AccountSpec> accounts) {

    public static final int RULE_VERSION = 1;

    public Manifest {
        if (runId == null || !runId.matches("[a-z0-9][a-z0-9-]{0,39}")) {
            throw new ManifestException("runId must be 1-40 lower-case letters, digits or '-'");
        }
        if (seed < 0) throw new ManifestException("seed must be >= 0");
        instruments = List.copyOf(instruments);
        accounts = List.copyOf(accounts);
        if (instruments.isEmpty() || instruments.size() > Limits.MAX_INSTRUMENTS) {
            throw new ManifestException("a run needs 1.." + Limits.MAX_INSTRUMENTS + " instruments");
        }
        if (accounts.isEmpty() || accounts.size() > Limits.MAX_ACCOUNTS) {
            throw new ManifestException("a run needs 1.." + Limits.MAX_ACCOUNTS + " accounts");
        }
        Set<String> symbols = new HashSet<>();
        for (Instrument i : instruments) {
            if (!symbols.add(i.symbol())) throw new ManifestException("duplicate symbol " + i.symbol());
        }
        Set<String> ids = new HashSet<>();
        BigInteger cash = BigInteger.ZERO;
        java.util.Map<String, BigInteger> shareTotals = new java.util.HashMap<>();
        for (AccountSpec a : accounts) {
            if (!ids.add(a.accountId())) throw new ManifestException("duplicate account " + a.accountId());
            cash = cash.add(BigInteger.valueOf(a.cash()));
            for (Map.Entry<String, Long> e : a.shares().entrySet()) {
                if (!symbols.contains(e.getKey())) {
                    throw new ManifestException(a.accountId() + " holds unknown symbol " + e.getKey());
                }
                shareTotals.merge(e.getKey(), BigInteger.valueOf(e.getValue()), BigInteger::add);
            }
        }
        if (cash.compareTo(BigInteger.valueOf(Limits.MAX_RUN_CASH_MINOR)) > 0) {
            throw new ManifestException("total run cash exceeds " + Limits.MAX_RUN_CASH_MINOR);
        }
        for (Map.Entry<String, BigInteger> e : shareTotals.entrySet()) {
            if (e.getValue().compareTo(BigInteger.valueOf(Limits.MAX_SHARES_PER_INSTRUMENT)) > 0) {
                throw new ManifestException(e.getKey() + ": total shares exceed " + Limits.MAX_SHARES_PER_INSTRUMENT);
            }
        }
    }

    public Manifest withRunId(String newRunId) {
        return new Manifest(newRunId, seed, instruments, accounts);
    }

    public Instrument instrument(String symbol) {
        for (Instrument i : instruments) if (i.symbol().equals(symbol)) return i;
        return null;
    }

    public Map<String, Object> toCanon() {
        List<Object> ins = new ArrayList<>();
        instruments.forEach(i -> ins.add(i.toCanon()));
        List<Object> acc = new ArrayList<>();
        accounts.forEach(a -> acc.add(a.toCanon()));
        return Canon.map("runId", runId, "seed", seed, "ruleVersion", (long) RULE_VERSION,
                "instruments", ins, "accounts", acc);
    }

    @SuppressWarnings("unchecked")
    public static Manifest fromCanon(Map<String, Object> m) {
        Object rv = m.get("ruleVersion");
        if (rv != null && Limits.parseDecimal(rv, "ruleVersion") != RULE_VERSION) {
            throw new ManifestException("unsupported ruleVersion " + rv);
        }
        if (!(m.get("instruments") instanceof List<?> ins) || !(m.get("accounts") instanceof List<?> acc)) {
            throw new ManifestException("manifest needs instruments and accounts lists");
        }
        List<Instrument> instruments = new ArrayList<>();
        for (Object o : ins) {
            if (!(o instanceof Map)) throw new ManifestException("instrument must be an object");
            instruments.add(Instrument.fromCanon((Map<String, Object>) o));
        }
        List<AccountSpec> accounts = new ArrayList<>();
        for (Object o : acc) {
            if (!(o instanceof Map)) throw new ManifestException("account must be an object");
            accounts.add(AccountSpec.fromCanon((Map<String, Object>) o));
        }
        Object seed = m.get("seed");
        return new Manifest((String) m.get("runId"), seed == null ? 0 : Limits.parseDecimal(seed, "seed"),
                instruments, accounts);
    }

    public String hash() {
        return Canon.hash(toCanon());
    }

    /** The previous-hash of the run's first batch. */
    public String genesisHash() {
        return Canon.hash(Canon.map("type", "Genesis", "manifestHash", hash()));
    }
}
