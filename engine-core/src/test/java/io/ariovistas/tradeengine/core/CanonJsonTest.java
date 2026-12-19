package io.ariovistas.tradeengine.core;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CanonJsonTest {

    @Test
    void canonicalJsonSortsKeysAndWritesIntegersAsStrings() {
        String json = Canon.json(Canon.map("b", 2L, "a", List.of("x", true), "c", Side.BUY));
        assertEquals("{\"a\":[\"x\",true],\"b\":\"2\",\"c\":\"BUY\"}", json);
        assertEquals(Canon.hash(Canon.map("x", "1", "y", "2")), Canon.hash(Canon.map("y", "2", "x", "1")));
    }

    @Test
    void parserKeepsNumbersAsTextAndRejectsAmbiguity() {
        Map<String, Object> m = Json.parseObject("{\"n\":12345678901234567890,\"s\":\"\\u00e9\"}");
        assertEquals("12345678901234567890", m.get("n"), "big numbers are never rounded");
        assertEquals("é", m.get("s"));
        assertThrows(RuntimeException.class, () -> Json.parse("{\"a\":1,\"a\":2}"), "duplicate keys");
        assertThrows(RuntimeException.class, () -> Json.parse("{\"a\":1} x"), "trailing text");
        assertThrows(RuntimeException.class, () -> Json.parse("[".repeat(100) + "]".repeat(100)), "too deep");
        assertThrows(RuntimeException.class, () -> Json.parse("{'a':1}"));
    }
}
