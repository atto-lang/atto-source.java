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

    @Test void sharedCanonicalLogicalUnitIdentity() {
        for (String unit : new String[]{"logical","main.ores","src/日本😀","src/é","src/e\u0301",
                "x".repeat(4096),"é".repeat(600)}) {
            String cfg=AttoIndexCfgV1.emit(CHAIN,unit);
            assertTrue(cfg.contains("\"unit\":\""+unit+"\""),unit);
            assertEquals(cfg,AttoIndexCfgV1.emit(CHAIN,unit));
        }
        for (String unit : new String[]{"","/a","a/","a//b","a/./b","a/../b","a:b","a\\b","a\u0085b","a\uD800b"})
            assertThrows(IllegalArgumentException.class,()->AttoIndexCfgV1.emit(CHAIN,unit),unit);
        assertThrows(IllegalArgumentException.class,()->AttoIndexCfgV1.emit(CHAIN,"x".repeat(1048576)));
    }

    @Test void exactReceiptBudgetAndQuotedIdentity() {
        final int limit = 1_048_576;
        var utf8 = java.nio.charset.StandardCharsets.UTF_8;
        int fixed = AttoIndexCfgV1.emit(CHAIN,"x").getBytes(utf8).length - 1;
        assertTrue(fixed > 0 && fixed < limit);
        int payload = limit - fixed;
        String ascii = "x".repeat(payload);
        String escaped = "\"".repeat(payload / 2) + "x".repeat(payload % 2);
        for (String key : new String[]{ascii, escaped}) {
            assertTrue(AttoIndexFactsV1.validUnitPath(key));
            String receipt = AttoIndexCfgV1.emit(CHAIN,key);
            assertEquals(limit, receipt.getBytes(utf8).length);
            assertTrue(receipt.contains("\"unit\":\"" + key.replace("\"","\\\"") + "\""));
            assertEquals(receipt,AttoIndexCfgV1.emit(CHAIN,key));
            assertThrows(IllegalArgumentException.class,()->AttoIndexCfgV1.emit(CHAIN,key+"x"));
        }
        for (String key : new String[]{"x".repeat(limit+1),"é".repeat(limit/2+1),"\"".repeat(limit/2)}) {
            assertTrue(AttoIndexFactsV1.validUnitPath(key));
            assertThrows(IllegalArgumentException.class,()->AttoIndexCfgV1.emit(CHAIN,key));
        }
        System.out.println("JAVA_CFG_RECEIPT_BOUNDARY_PASS exact=2 one_over=2 preflight=3");
    }

    @Test void flatWhileCarriesHeaderStateAndRetiresTemporary() {
        for(String source:new String[]{
            "fnc main(): int { let int i = 0; while i neq 10 { set i <- i + 1; } return i; }",
            "fnc main(): int { let int i = 0; while i neq 0 { set i <- i + 1; } return i; }",
            "fnc main(): int { let int i = 3; let int a = 7; let int b = 9; while i neq 0 { val int old = a; set a <- b; set b <- old; set i <- i - 1; } return a; }"
        }) {
            String text=AttoIndexCfgV1.emit(source,"src/loop.atto");
            assertEquals(text,AttoIndexCfgV1.emit(source,"src/loop.atto"));
            assertTrue(text.contains("\"id\":\"b1\",\"params\":[{\"id\":"),text);
            assertTrue(text.contains("\"op\":\"NotEqualI64\""),text);
            assertTrue(text.contains("\"op\":\"branch\""),text);
            assertTrue(text.contains("\"op\":\"jump\",\"edge\":{\"target\":\"b1\",\"args\":["),text);
        }
        String swap=AttoIndexCfgV1.emit(
            "fnc main(): int { let int i = 3; let int a = 7; let int b = 9; while i neq 0 { val int old = a; set a <- b; set b <- old; set i <- i - 1; } return a; }",
            "src/loop.atto");
        assertTrue(swap.contains("\"op\":\"jump\",\"edge\":{\"target\":\"b1\",\"args\":[9,5,4]}"),swap);
        assertTrue(swap.contains("\"op\":\"return\",\"value\":4"),swap);
    }
    @Test void unsupportedLoopShapesRemainDenied() {
        for(String source:new String[]{
            "fnc main():int{let int i=0; while i neq 1 { break; } return i;}",
            "fnc main():int{let int i=0; while i neq 1 { while i neq 2 { set i <- i+1; } } return i;}",
            "fnc main():int{let int i=0; while i neq 1 { val int old=i; set i <- i+1; } return old;}",
            "fnc main():int{let int i=0; while i neq 1 { return i; } return i;}"
        }) assertThrows(RuntimeException.class,()->AttoIndexCfgV1.emit(source,"src/loop.atto"),source);
    }
    @Test void unsupportedOrMalformedInputsReject() {
        for(String source: new String[]{
            "fnc main(): int { return missing; }",
            "fnc main(): int { return 1.0 + 2.0; }",
            "fnc main(): int { return true; }",
            "fnc main(): int { val x = 42; return x; }"})
            assertThrows(RuntimeException.class,()->AttoIndexCfgV1.emit(source,"main.atto"),source);
        for(String unit: new String[]{"../main.atto","a//main.atto","a:b.atto","a\uD800.atto"})
            assertThrows(IllegalArgumentException.class,()->AttoIndexCfgV1.emit(CHAIN,unit),unit);
    }
}
