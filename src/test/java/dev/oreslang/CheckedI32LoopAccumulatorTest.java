package dev.oreslang;

import dev.oreslang.compiler.CheckedI32PrimitiveCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.IntUnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedI32LoopAccumulatorTest {
    @TempDir Path root;
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
            new RealtimePrimitiveCompiler.Budget(10000,8);
    private static String source(int start,int end,String init,String body,String after) {
        return """
            pub fnc main(i32 x): i32 {
                let i32 limit = %d;
                let i32 step = 1;
                %s
                for (let i32 i = %d; i < limit; set i <- i + step) {
                    %s
                }
                %s
            }
            """.formatted(end,init,start,body,after);
    }
    private void check(String name,String source,IntUnaryOperator oracle) throws Exception {
        Path output=root.resolve(name);
        var artifact=CheckedI32PrimitiveCompiler.compile(source,"main",1,BUDGET,output);
        assertEquals(1,artifact.classfileReport().verifiedMethods());
        try(var loader=new URLClassLoader(new java.net.URL[]{output.toUri().toURL()})) {
            var method=Class.forName("RtPrimitiveModule",true,loader).getDeclaredMethod("main",int.class);
            method.setAccessible(true);
            for(int x:new int[]{Integer.MIN_VALUE,Integer.MIN_VALUE+1,-1,0,1,2,3,4,63,64,
                    Integer.MAX_VALUE-2,Integer.MAX_VALUE-1,Integer.MAX_VALUE})
                assertEquals(oracle.applyAsInt(x),method.invoke(null,x),"input="+x);
        }
    }
    private void reject(String name,String source) {
        Path out=root.resolve(name);
        var failure=assertThrows(IllegalArgumentException.class,()->
                CheckedI32PrimitiveCompiler.compile(source,"main",1,BUDGET,out));
        assertTrue(failure.getMessage().startsWith("RT-CHECKED-I32"),failure.toString());
        assertFalse(Files.exists(out));
    }
    @Test
    void accumulatorPersistsAcrossIterationsAndZeroTripDoesNotCommit() throws Exception {
        check("sum",source(0,64,"let i32 total = 0;","set total <- total + i;","return total;"),x->2016);
        check("empty",source(4,0,"let i32 total = x;","set total <- i;","return total;"),x->x);
        check("negative",source(-4,0,"let i32 total = 0;","set total <- total + i;","return total;"),x->-10);
    }
    @Test
    void conditionalStoresAndEarlyReturnsPreserveLiveState() throws Exception {
        check("conditional",source(0,4,"let i32 total = 0;",
                "do if i eq x then set total <- total + i; fi","return total;"),
                x->x>=0&&x<4?x:0);
        check("early",source(0,4,"let i32 total = 0;",
                "set total <- total + i; do if i eq x then return total; fi","return total;"),
                x->x>=0&&x<4?x*(x+1)/2:6);
        check("guarded",source(0,1,"""
                const i32 max = 2147483647;
                do if x eq max then return x; fi
                let i32 total = x;
                ""","set total <- total + step;","return total;"),
                x->x==Integer.MAX_VALUE?x:Math.addExact(x,1));
    }
    @Test
    void overflowAndWritesOutsideAccumulatorSubsetReject() {
        reject("intermediate",source(0,1,"let i32 total = 2147483647;",
                "set total <- total + step; set total <- total - step;","return total;"));
        reject("later-trip",source(0,2,"let i32 total = 2147483646;",
                "set total <- total + step;","return total;"));
        reject("unsafe-input",source(0,1,"let i32 total = x;",
                "set total <- total + step;","return total;"));
        reject("endpoint",source(0,4,"let i32 total = 0;",
                "set limit <- limit + step;","return total;"));
        reject("step",source(0,4,"let i32 total = 0;",
                "set step <- i;","return total;"));
        reject("index",source(0,4,"let i32 total = 0;",
                "set i <- i + step;","return total;"));
        reject("local",source(0,4,"let i32 total = 0;",
                "let i32 local = 0; set local <- local + step;","return total;"));
        reject("outside",source(0,4,"let i32 total = 0;",
                "set total <- total + i;","set total <- total + step; return total;"));
    }
}
