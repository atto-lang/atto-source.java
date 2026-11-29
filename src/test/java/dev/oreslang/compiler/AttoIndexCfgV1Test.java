package dev.oreslang.compiler;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class AttoIndexCfgV1Test {
    private static final String CHAIN =
        "fnc identity(int input): int { return input; }\n" +
        "fnc main(): int { return identity(identity(42)); }\n";

    @Test void nestedCallsAndExactUnit() {
        String text=AttoIndexCfgV1.emit(CHAIN,"src/日本😀.atto");
        assertTrue(text.contains("\"schema\":\"atto-index-scalar-cfg-v1\""),text);
        assertTrue(text.contains("\"unit\":\"src/日本😀.atto\""),text);
        assertTrue(text.contains("\"producer\":\"atto-source.java\""),text);
        assertTrue(text.contains("\"id\":0,\"type\":\"int\",\"op\":\"Argument\",\"integer\":\"0\""),text);
        assertTrue(text.contains("\"id\":1,\"type\":\"int\",\"op\":\"Call\",\"target\":\"identity\",\"args\":[0]"),text);
        assertTrue(text.contains("\"id\":2,\"type\":\"int\",\"op\":\"Call\",\"target\":\"identity\",\"args\":[1]"),text);
        assertEquals(text,AttoIndexCfgV1.emit(CHAIN,"src/日本😀.atto"));
    }

    @Test void conditionalResultUsesActualJoinPredecessors() {
        String text=AttoIndexCfgV1.emit(
            "fnc main(): int { return if true then 42 else 21 fi; }","main.atto");
        assertTrue(text.contains("\"op\":\"branch\",\"condition\":0,\"yes\":{\"target\":\"b1\",\"args\":[]},\"no\":{\"target\":\"b2\",\"args\":[]}"),text);
        assertTrue(text.contains("\"op\":\"jump\",\"edge\":{\"target\":\"b3\",\"args\":[1]}"),text);
        assertTrue(text.contains("\"op\":\"jump\",\"edge\":{\"target\":\"b3\",\"args\":[2]}"),text);
        assertTrue(text.contains("\"id\":\"b3\",\"params\":[{\"id\":3,\"type\":\"int\"}]"),text);
        assertTrue(text.contains("\"op\":\"return\",\"value\":3"),text);
    }

    @Test void unsupportedOrMalformedInputsReject() {
        for(String source: new String[]{
            "fnc main(): int { return missing; }",
            "fnc main(): int { return 1 + 2; }",
            "fnc main(): int { return true; }",
            "fnc main(): int { val x = 42; return x; }"})
            assertThrows(IllegalArgumentException.class,()->AttoIndexCfgV1.emit(source,"main.atto"),source);
        for(String unit: new String[]{"../main.atto","a//main.atto","main.ores","a:b.atto","a\uD800.atto"})
            assertThrows(IllegalArgumentException.class,()->AttoIndexCfgV1.emit(CHAIN,unit),unit);
    }
}
