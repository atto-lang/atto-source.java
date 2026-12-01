package dev.oreslang.compiler;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.PolyglotException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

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

    @Test void sameSourceCheckedArithmeticAndActualGraalGuest() throws Exception {
        String[][] cases={
            {"add","a + b","40, 2","CheckedAdd","7a5e699f38ea0d8b0d29636d203ae9390d818063fc590c8ce3adcb4a702b8570"},
            {"subtract","a - b","44, 2","CheckedSubtract","2a3750957741f172e60a9318691a379850b061d39d92fb5a044350625a662e8f"},
            {"multiply","a * b","6, 7","CheckedMultiply","daf102366f2bf8241498ee05ccf819c4cb6cda446996df0871321619fddd55d0"},
            {"intermediate","(a + b) - b","9223372036854775807, 1","CheckedAdd","7f1d18d4959efef754424d1884e81a3483a77938a0d5a37b5ea402e49582a0d9"}
        };
        for(String[] f:cases) {
            String source="fnc calculate(int a, int b): int { return "+f[1]+"; }\n"+
                "pub fnc main(): int { return calculate("+f[2]+"); }\n";
            String sha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8)));
            assertEquals(f[4],sha);
            String unit="src/"+f[0]+".atto";
            String cfg=AttoIndexCfgV1.emit(source,unit);
            assertTrue(cfg.contains("\"source_sha256\":\""+sha+"\""),cfg);
            assertTrue(cfg.contains("\"id\":2,\"type\":\"int\",\"op\":\""+f[3]+"\",\"left\":0,\"right\":1"),cfg);
            assertEquals(cfg,AttoIndexCfgV1.emit(source,unit));
            boolean overflow=f[0].equals("intermediate");
            if(overflow) assertTrue(cfg.contains("\"id\":3,\"type\":\"int\",\"op\":\"CheckedSubtract\",\"left\":2,\"right\":1"),cfg);
            try(Context context=Context.newBuilder("ores").allowAllAccess(false).build()) {
                Source input=Source.newBuilder("ores",source,unit).build();
                if(overflow) {
                    PolyglotException failure=assertThrows(PolyglotException.class,()->context.eval(input));
                    assertTrue(failure.getMessage().contains("ORES_I64_OVERFLOW"),failure.getMessage());
                } else {
                    assertEquals(42L,context.eval(input).asLong());
                }
            }
            System.out.println("GRADUAL_JAVA_CFG_GUEST fixture="+f[0]+" source_sha256="+sha+" result="+(overflow?"overflow":"42"));
        }
        System.out.println("GRADUAL_JAVA_CFG_GUEST_PASS fixtures=4 guest_executions=4");
    }

    @Test void sameSourceCheckedDivisionAndActualGuest() throws Exception {
        String[][] cases={
            {"positive","84, 2","42"},
            {"negative","0 - 7, 3","-2"},
            {"negative_divisor","7, 0 - 3","-2"},
            {"zero","42, 0","ORES_I64_DIVISION_BY_ZERO"},
            {"overflow","0 - 9223372036854775807 - 1, 0 - 1","ORES_I64_OVERFLOW"}
        };
        for (String[] f:cases) {
            String source="fnc calculate(int a, int b): int { return a / b; }\n"+
                "pub fnc main(): int { return calculate("+f[1]+"); }\n";
            String sha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8)));
            String unit="src/division_"+f[0]+".atto";
            String cfg=AttoIndexCfgV1.emit(source,unit);
            assertTrue(cfg.contains("\"source_sha256\":\""+sha+"\""),cfg);
            assertTrue(cfg.contains("\"id\":2,\"type\":\"int\",\"op\":\"CheckedDivide\",\"left\":0,\"right\":1"),cfg);
            assertEquals(cfg,AttoIndexCfgV1.emit(source,unit));
            try(Context context=Context.newBuilder("ores").allowAllAccess(false).build()) {
                Source input=Source.newBuilder("ores",source,unit).build();
                if (f[2].startsWith("ORES_")) {
                    PolyglotException failure=assertThrows(PolyglotException.class,()->context.eval(input));
                    assertTrue(failure.getMessage().contains(f[2]),failure.getMessage());
                } else {
                    assertEquals(Long.parseLong(f[2]),context.eval(input).asLong());
                }
            }
            System.out.println("GRADUAL_JAVA_DIVISION fixture="+f[0]+" source_sha256="+sha+" result="+f[2]);
        }
        System.out.println("GRADUAL_JAVA_DIVISION_PASS fixtures=5 guest_executions=5");
    }

    @Test void unsupportedOrMalformedInputsReject() {
        for(String source: new String[]{
            "fnc main(): int { return missing; }",
            "fnc main(): int { return true / false; }",
            "fnc main(): int { return true + false; }",
            "fnc main(): int { return true; }",
            "fnc main(): int { val x = 42; return x; }"})
            assertThrows(RuntimeException.class,()->AttoIndexCfgV1.emit(source,"main.atto"),source);
        for(String unit: new String[]{"../main.atto","a//main.atto","main.ores","a:b.atto","a\uD800.atto"})
            assertThrows(IllegalArgumentException.class,()->AttoIndexCfgV1.emit(CHAIN,unit),unit);
    }
}
