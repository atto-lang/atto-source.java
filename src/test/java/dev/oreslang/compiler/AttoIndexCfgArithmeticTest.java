package dev.oreslang.compiler;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import static org.junit.jupiter.api.Assertions.*;

class AttoIndexCfgArithmeticTest {
    static String literal(long x) {
        return x==Long.MIN_VALUE ? "(-9223372036854775807 - 1)" : Long.toString(x);
    }
    @Test void checkedReceiptsAndActualGuestsAgreeOnBoundaryMatrix() throws Exception {
        long[] points={Long.MIN_VALUE,Long.MIN_VALUE+1,-2,-1,0,1,2,Long.MAX_VALUE-1,Long.MAX_VALUE};
        String[] operators={"+","-","*","/"};
        String[] names={"CheckedAdd","CheckedSubtract","CheckedMultiply","CheckedDivide"};
        int ok=0,overflow=0,zero=0;
        for(int k=0;k<operators.length;k++) for(long a:points) for(long b:points) {
            try(Context context=Context.newBuilder("ores").allowAllAccess(false).build()) {
                String result=k==3?"Integer.div_trunc(a,b)":"a"+operators[k]+"b";
                String src="fnc calculate(int a,int b):int{return "+result+";}\n"
                    +"pub fnc main():int{return calculate("+literal(a)+","+literal(b)+");}\n";
                String receipt=AttoIndexCfgV1.emit(src,"logical/日本😀");
                String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(src.getBytes(StandardCharsets.UTF_8)));
                assertTrue(receipt.contains("\"source_sha256\":\""+digest+"\""));
                assertTrue(receipt.contains("\"id\":2,\"type\":\"int\",\"op\":\""+names[k]+"\",\"left\":0,\"right\":1"),receipt);
                assertEquals(receipt,AttoIndexCfgV1.emit(src,"logical/日本😀"));
                BigInteger x=BigInteger.valueOf(a),y=BigInteger.valueOf(b);
                BigInteger value=switch(k){case 0->x.add(y);case 1->x.subtract(y);case 2->x.multiply(y);default->b==0?null:x.divide(y);};
                Source guest=Source.newBuilder("ores",src,"cfg-boundary.atto").build();
                if(value==null || value.bitLength()>63) {
                    String diagnostic=value==null?"ORES_I64_DIVISION_BY_ZERO":"ORES_I64_OVERFLOW";
                    PolyglotException failure=assertThrows(PolyglotException.class,()->context.eval(guest));
                    assertTrue(failure.getMessage().contains(diagnostic),failure::getMessage);
                    if(value==null)zero++;else overflow++;
                } else {
                    assertEquals(value.longValueExact(),context.eval(guest).asLong(),src);
                    ok++;
                }
            }
        }
        assertEquals(240,ok);assertEquals(75,overflow);assertEquals(9,zero);
        System.out.println("JAVA_CFG_ARITHMETIC_PASS cases=324 success=240 overflow=75 zero=9");
    }
    @Test void intermediateOverflowAndLazyBranchRemainDistinct() throws Exception {
        String src="fnc calc(int a,int b):int{return (a+b)-b;}\npub fnc main():int{return calc(9223372036854775807,1);}";
        String receipt=AttoIndexCfgV1.emit(src,"logical");
        assertTrue(receipt.contains("\"op\":\"CheckedAdd\",\"left\":0,\"right\":1"));
        assertTrue(receipt.contains("\"op\":\"CheckedSubtract\",\"left\":2,\"right\":1"));
        try(Context context=Context.newBuilder("ores").allowAllAccess(false).build()) {
            Source guest=Source.newBuilder("ores",src,"intermediate.atto").build();
            assertTrue(assertThrows(PolyglotException.class,()->context.eval(guest)).getMessage().contains("ORES_I64_OVERFLOW"));
            String branch="pub fnc main():int{return true ? 42 : Integer.div_trunc(42, 0);}";
            assertTrue(AttoIndexCfgV1.emit(branch,"logical").contains("\"op\":\"CheckedDivide\""));
            assertEquals(42L,context.eval(Source.newBuilder("ores",branch,"branch.atto").build()).asLong());
        }
    }
}
