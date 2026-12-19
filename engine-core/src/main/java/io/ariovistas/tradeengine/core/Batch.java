package io.ariovistas.tradeengine.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Everything one command did: its sequence number, the command, the outcome, ordered events and
 * ledger deltas. The hash covers all of that plus the previous batch's hash, forming a chain back
 * to the run's genesis.
 */
public record Batch(String runId, long seq, String prevHash, Map<String, Object> command, String outcome,
                    List<Event> events, List<LedgerDelta> deltas, String hash) {

    public static final String ACCEPTED = "ACCEPTED";
    public static final String REJECTED = "REJECTED";

    public Batch {
        events = List.copyOf(events);
        deltas = List.copyOf(deltas);
    }

    public static Batch seal(String runId, long seq, String prevHash, Map<String, Object> command, String outcome,
                             List<Event> events, List<LedgerDelta> deltas) {
        Batch unsigned = new Batch(runId, seq, prevHash, command, outcome, events, deltas, null);
        return new Batch(runId, seq, prevHash, command, outcome, events, deltas, unsigned.computeHash());
    }

    /** Canonical body without the hash field. */
    public Map<String, Object> body() {
        List<Object> ev = new ArrayList<>();
        events.forEach(e -> ev.add(e.toCanon()));
        List<Object> ld = new ArrayList<>();
        deltas.forEach(d -> ld.add(d.toCanon()));
        return Canon.map("schemaVersion", 1L, "runId", runId, "seq", seq, "prevHash", prevHash,
                "command", command, "outcome", outcome, "events", ev, "ledgerDeltas", ld);
    }

    public String computeHash() {
        return Canon.hash(body());
    }

    public Map<String, Object> toCanon() {
        Map<String, Object> m = body();
        m.put("hash", hash);
        return m;
    }

    public Command parsedCommand() {
        return Command.fromCanon(command);
    }

    @SuppressWarnings("unchecked")
    public static Batch fromCanon(Map<String, Object> m) {
        List<Event> events = new ArrayList<>();
        for (Object o : (List<Object>) m.get("events")) events.add(Event.fromCanon((Map<String, Object>) o));
        List<LedgerDelta> deltas = new ArrayList<>();
        for (Object o : (List<Object>) m.get("ledgerDeltas")) deltas.add(LedgerDelta.fromCanon((Map<String, Object>) o));
        return new Batch((String) m.get("runId"), Limits.parseDecimal(m.get("seq"), "seq"), (String) m.get("prevHash"),
                (Map<String, Object>) m.get("command"), (String) m.get("outcome"), events, deltas,
                (String) m.get("hash"));
    }
}
