package dev.oreslang.compiler;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.PolyglotException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AttoIndexValueIfRuntimeTest {
    @Test void valueIfStrictReceiptAndActualRuntimeAgree() throws Exception {
        int cases=0;
        for(boolean outer:new boolean[]{false,true}) for(boolean inner:new boolean[]{false,true})
            for(int a:new int[]{0,7,42}) for(int b:new int[]{1,9,42}) {
                String source="pub fnc main():int{return if "+outer+" then if "+inner+
                    " then "+a+" else "+b+" fi else 17 fi;}";
                String cfg=AttoIndexCfgV1.emit(source,"logical");
                assertTrue(cfg.contains("\"op\":\"branch\""));
                assertEquals(cfg,AttoIndexCfgV1.emit(source,"logical"));
                try(Context context=Context.newBuilder("ores").allowAllAccess(false).build()) {
                    long expected=outer?(inner?a:b):17;
                    assertEquals(expected,context.eval(Source.newBuilder("ores",source,"value-if.atto").build()).asLong());
                }
                cases++;
            }
        assertEquals(36,cases);
        for(boolean cond:new boolean[]{false,true}) {
            String src="pub fnc main():int{return if "+cond+" then 42 else Integer.div_trunc(42, 0) fi;}";
            assertTrue(AttoIndexCfgV1.emit(src,"logical").contains("\"op\":\"CheckedDivide\""));
            try(Context context=Context.newBuilder("ores").allowAllAccess(false).build()) {
                Source guest=Source.newBuilder("ores",src,"lazy.atto").build();
                if(cond)assertEquals(42L,context.eval(guest).asLong());
                else assertTrue(assertThrows(PolyglotException.class,()->context.eval(guest)).getMessage().contains("ORES_I64_DIVISION_BY_ZERO"));
            }
        }
        System.out.println("JAVA_VALUE_IF_RUNTIME_PASS cases=38");
    }
    @Test void ordinaryStatementAndLegacyWrappingRemainUnchanged() throws Exception {
        try(Context context=Context.newBuilder("ores").allowAllAccess(false).build()) {
            String src="pub fnc main():int{return if true then 9223372036854775807+1 else 0 fi;}";
            assertEquals(Long.MIN_VALUE,context.eval(Source.newBuilder("ores",src,"legacy.ores").build()).asLong());
        }
        try(Context context=Context.newBuilder("ores").allowAllAccess(false).build()) {
            assertEquals(42L,context.eval(Source.newBuilder("ores","pub fnc main():int{if true then return 42; fi return 0;}","statement.atto").build()).asLong());
        }
    }
}
