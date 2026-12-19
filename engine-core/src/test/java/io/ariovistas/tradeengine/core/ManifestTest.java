package io.ariovistas.tradeengine.core;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

class ManifestTest {

    @Test
    void roundTripKeepsTheHash() {
        Manifest m = Fixtures.lab("lab-01");
        Manifest back = Manifest.fromCanon(Json.parseObject(Canon.json(m.toCanon())));
        assertEquals(m.hash(), back.hash());
        assertEquals(m, back);
        assertNotEquals(m.hash(), Fixtures.lab("lab-02").hash());
    }

    @Test
    void rejectsBadIdsAndBounds() {
        Instrument ok = new Instrument("SIM-A", 1, 1, 1000);
        AccountSpec acct = new AccountSpec("A", 10, new TreeMap<>());
        assertThrows(RuntimeException.class, () -> new Manifest("Bad Id", 1, List.of(ok), List.of(acct)));
        assertThrows(RuntimeException.class, () -> new Instrument("lower", 1, 1, 10));
        assertThrows(RuntimeException.class, () -> new Instrument("SIM-A", 0, 1, 10));
        assertThrows(RuntimeException.class, () -> new Instrument("SIM-A", 1, 1, 100_000));
        assertThrows(RuntimeException.class,
                () -> new Manifest("r", 1, List.of(ok, ok), List.of(acct)), "duplicate symbol");
        assertThrows(RuntimeException.class, () -> new Manifest("r", 1, List.of(ok),
                List.of(new AccountSpec("A", -1, new TreeMap<>()))));
        assertThrows(RuntimeException.class, () -> new Manifest("r", 1, List.of(ok),
                List.of(new AccountSpec("A", 1, new TreeMap<>(Map.of("NOPE", 1L))))));
        List<Instrument> many = new ArrayList<>();
        for (int i = 0; i < 17; i++) many.add(new Instrument("S" + i, 1, 1, 10));
        assertThrows(RuntimeException.class, () -> new Manifest("r", 1, many, List.of(acct)));
    }

    @Test
    void decimalsMustBeCanonicalStrings() {
        assertEquals(42, Limits.parseDecimal("42", "x"));
        assertThrows(RuntimeException.class, () -> Limits.parseDecimal("042", "x"));
        assertThrows(RuntimeException.class, () -> Limits.parseDecimal("-1", "x"));
        assertThrows(RuntimeException.class, () -> Limits.parseDecimal("1.5", "x"));
        assertThrows(RuntimeException.class, () -> Limits.parseDecimal("1e3", "x"));
        assertThrows(RuntimeException.class, () -> Limits.parseDecimal("99999999999999999999", "x"));
    }
}
