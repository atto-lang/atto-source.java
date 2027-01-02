package dev.oreslang;

import dev.oreslang.compiler.CheckedI32PrimitiveCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import dev.oreslang.compiler.OresCompiler;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.IntUnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedI32UnitLoopTest {
    @TempDir Path root;
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
            new RealtimePrimitiveCompiler.Budget(10000,8);
    private static String source(int start,int end,String body) {
        return """
            pub fnc main(i32 x): i32 {
                const i32 limit = %d;
                const i32 fallback = -1;
                const i32 step = 1;
                for (let i32 i = %d; i < limit; set i <- i + step) {
                    %s
                }
                return fallback;
            }
            """.formatted(end,start,body);
    }
    private static final String SEARCH="do if i eq x then return i; fi";

    private void check(String name,int start,int end,IntUnaryOperator oracle) throws Exception {
        Path output=root.resolve(name);
        var artifact=CheckedI32PrimitiveCompiler.compile(source(start,end,SEARCH),"main",1,BUDGET,output);
        assertEquals(1,artifact.classfileReport().verifiedMethods());
        try(var loader=new URLClassLoader(new java.net.URL[]{output.toUri().toURL()})) {
            var method=Class.forName("RtPrimitiveModule",true,loader).getDeclaredMethod("main",int.class);
            method.setAccessible(true);
            for(int x:new int[]{Integer.MIN_VALUE,Integer.MIN_VALUE+1,-1,0,1,2,3,4,63,64,
                    Integer.MAX_VALUE-2,Integer.MAX_VALUE-1,Integer.MAX_VALUE})
                assertEquals(oracle.applyAsInt(x),method.invoke(null,x),"input="+x);
        }
    }

    @Test
    void searchLoopsExecuteZeroOneAndMaximumTrips() throws Exception {
        check("empty",4,0,x->-1);
        check("one",0,1,x->x==0?x:-1);
        check("four",0,4,x->x>=0&&x<4?x:-1);
        check("cap",0,64,x->x>=0&&x<64?x:-1);
        check("minimum",Integer.MIN_VALUE,Integer.MIN_VALUE+2,
                x->x>=Integer.MIN_VALUE&&x<Integer.MIN_VALUE+2?x:-1);
        check("maximum",Integer.MAX_VALUE-2,Integer.MAX_VALUE,
                x->x>=Integer.MAX_VALUE-2&&x<Integer.MAX_VALUE?x:-1);
    }

    private void reject(String name,String source,RealtimePrimitiveCompiler.Budget budget) {
        Path out=root.resolve(name);
        var failure=assertThrows(IllegalArgumentException.class,()->
                CheckedI32PrimitiveCompiler.compile(source,"main",1,budget,out));
        assertTrue(failure.getMessage().startsWith("RT-"),failure.toString());
        assertFalse(Files.exists(out),"rejection before emission");
    }
    @Test
    void rejectUnboundedShapesAndUnsafeBodiesBeforeEmission() {
        reject("cap",source(0,65,SEARCH),BUDGET);
        reject("inclusive",source(0,4,SEARCH).replace("i < limit","i <= limit"),BUDGET);
        reject("stride",source(0,4,SEARCH).replace("step = 1","step = 0"),BUDGET);
        reject("dynamic",source(0,4,SEARCH).replace("limit = 4","limit = x"),BUDGET);
        reject("mutation",source(0,4,"set i <- i + step;"),BUDGET);
        reject("zero-mutation",source(4,0,"set i <- i + step;"),BUDGET);
        reject("break",source(0,4,"break;"),BUDGET);
        reject("unconditional",source(0,4,"return i;"),BUDGET);
        reject("budget",source(0,64,SEARCH),new RealtimePrimitiveCompiler.Budget(20,8));
        Path shorthand=root.resolve("untyped-shorthand");
        var frontend=assertThrows(IllegalArgumentException.class,()->
                CheckedI32PrimitiveCompiler.compile(source(0,4,SEARCH).replace("set i <- i + step","set i++"),
                        "main",1,BUDGET,shorthand));
        assertTrue(frontend.getMessage().contains("ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH"),frontend.toString());
        assertFalse(Files.exists(shorthand));
    }
}
