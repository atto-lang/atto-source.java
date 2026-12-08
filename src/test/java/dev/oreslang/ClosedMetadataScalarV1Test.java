package dev.oreslang;
import dev.oreslang.compiler.ClosedMetadataScalarV1;
import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ClosedMetadataScalarV1Test {
    private static final String SCHEMA="@bind(int scale ?= 2,int bias ?= 1) fnc configured(int x) -> int { return scale*x+bias; }";
    private static String src(String call,String prefix){return SCHEMA+" fnc main() -> int { "+prefix+" return "+call+"; }";}
    private static String src(String call){return src(call,"");}
    private static long guest(String source){
        assertNotNull(ClosedMetadataScalarV1.check(source));
        try(Context c=Context.newBuilder("ores").allowAllAccess(false).build()){
            return c.eval("ores",ClosedMetadataScalarV1.lowerToCheckedSource(source)).asLong();
        }
    }
    @Test void realCheckedGuests(){
        assertEquals(42,guest(src("configured::bind(bias=2,scale=4)(10)")));
        assertEquals(41,guest(src("configured(20)")));
        assertEquals(63,guest(src("configured(10)+a(10)","const a = configured::(scale=4,bias=2);")));
        assertEquals(123,guest(src("a(10)+a(20)+a(30)","const a = configured::();")));
        assertEquals(Long.MIN_VALUE,guest(src("configured::(scale=1,bias=0)(-9223372036854775808)")));
        assertEquals(42,guest("@bind(int bias) fnc f() -> int { return bias; } fnc main() -> int { return f::(bias=42)(); }"));
        assertEquals(42,guest("@bind(int scale ?= 2,int bias) fnc f(int x,int y) -> int { return scale*x-y+bias; } fnc main() -> int { return f::(bias=5)(19,1); }"));
        assertEquals(42,guest("/* leading trivia */\n"+src("configured::(scale=4,bias=2)(10)")));
        assertEquals(ClosedMetadataScalarV1.lowerToCheckedSource(src("configured::(scale=4,bias=2)(10)")),
                ClosedMetadataScalarV1.lowerToCheckedSource(src("configured::bind(bias=2,scale=4)(10)")));
        assertThrows(RuntimeException.class,()->OresCompiler.parseAndTypeCheck(src("configured(10)")));
    }
    @Test void checkedIntermediateAndUnusedArgumentTraps(){
        for(String s:new String[]{src("configured::(scale=2,bias=-9223372036854775807)(9223372036854775807)"),
                "@bind(int bias ?= 0) fnc f(int x,int y) -> int { return bias; } fnc main() -> int { return f::()(1,9223372036854775807+1); }"}){
            assertNotNull(ClosedMetadataScalarV1.check(s));
            try(Context c=Context.newBuilder("ores").allowAllAccess(false).build()){
                PolyglotException ex=assertThrows(PolyglotException.class,()->c.eval("ores",ClosedMetadataScalarV1.lowerToCheckedSource(s)));
                assertTrue(ex.getMessage().contains("ORES_I64_OVERFLOW"),ex::getMessage);
            }
        }
    }
    @Test void rejectsBeforeLowering(){
        for(String s:new String[]{src("configured::(scale=1,scale=2)(10)"),src("configured::(x=1)(10)"),
                src("configured::(scale=true)(10)"),src("configured::()(10,20)"),src("configured::()()"),
                src("configured::()(configured(10))"),src("configured(1)","const unused = configured::();"),
                src("a::()(1)","const a = configured::();"),src("1 |> configured()"),
                src("configured::(bias=9223372036854775808)(1)"),
                "@bind(int x ?= 1) fnc f(int x) -> int { return x; } fnc main() -> int { return f(1); }",
                "@bind(int bias) fnc f() -> int { return bias; } fnc main() -> int { return f(); }",
                src("configured(1)+".repeat(8)+"configured(1)")})
            assertThrows(IllegalArgumentException.class,()->ClosedMetadataScalarV1.lowerToCheckedSource(s),s);
    }
}
