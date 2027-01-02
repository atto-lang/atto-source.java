package dev.oreslang;

import dev.oreslang.compiler.CheckedI32PrimitiveCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedI32StridedLoopTest {
    @TempDir Path root;
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
            new RealtimePrimitiveCompiler.Budget(10000,8);
    private static String source(int start,int end,int stride,String cmp,String op,String body,String after) {
        return """
            pub fnc main(i32 x): i32 {
                const i32 limit = %d;
                const i32 step = %d;
                const i32 fallback = -1;
                let i32 total = 0;
                for (let i32 i = %d; i %s limit; set i <- i %s step) {
                    %s
                }
                %s
            }
            """.formatted(end,stride,start,cmp,op,body,after);
    }
    private void search(String name,int start,int end,int stride,String cmp,String op) throws Exception {
        String guest=source(start,end,stride,cmp,op,"do if i eq x then return i; fi","return fallback;");
        Path out=root.resolve(name);
        var artifact=CheckedI32PrimitiveCompiler.compile(guest,"main",1,BUDGET,out);
        assertEquals(1,artifact.classfileReport().verifiedMethods());
        long delta=op.equals("+")?(long)stride:-(long)stride;
        java.util.Set<Integer> expected=new java.util.HashSet<>();
        for(long i=start;cmp.equals("<")?i<end:i>end;i+=delta) {
            assertTrue(expected.size()<64);
            expected.add(Math.toIntExact(i));
            Math.toIntExact(i+delta);
        }
        try(var loader=new URLClassLoader(new java.net.URL[]{out.toUri().toURL()})) {
            var method=Class.forName("RtPrimitiveModule",true,loader).getDeclaredMethod("main",int.class);
            method.setAccessible(true);
            java.util.Set<Integer> inputs=new java.util.LinkedHashSet<>(expected);
            for(int x:new int[]{Integer.MIN_VALUE,Integer.MIN_VALUE+1,-1,0,1,2,3,4,5,63,64,127,128,
                    Integer.MAX_VALUE-2,Integer.MAX_VALUE-1,Integer.MAX_VALUE}) inputs.add(x);
            for(int x:inputs) assertEquals(expected.contains(x)?x:-1,method.invoke(null,x),"input="+x);
        }
    }
    @Test
    void ascendingDescendingAndPartialFinalStride() throws Exception {
        search("up",0,7,2,"<","+");
        search("down",7,0,2,">","-");
        search("negative-add",7,0,-2,">","+");
        search("negative-subtract",0,7,-2,"<","-");
        search("cap",0,128,2,"<","+");
        search("empty",0,7,2,">","-");
    }
    @Test
    void widenedDeltaAndTerminalBoundaries() throws Exception {
        search("max",Integer.MAX_VALUE-4,Integer.MAX_VALUE,2,"<","+");
        search("min",Integer.MIN_VALUE+4,Integer.MIN_VALUE,2,">","-");
        search("wide-up",Integer.MIN_VALUE,0,Integer.MIN_VALUE,"<","-");
        search("wide-down",0,Integer.MIN_VALUE,Integer.MIN_VALUE,">","+");
    }
    private void reject(String name,String guest) {
        Path out=root.resolve(name);
        var failure=assertThrows(IllegalArgumentException.class,()->
            CheckedI32PrimitiveCompiler.compile(guest,"main",1,BUDGET,out));
        assertTrue(failure.getMessage().startsWith("RT-CHECKED-I32-LOOP:"),failure.toString());
        assertFalse(Files.exists(out));
    }
    @Test
    void rejectsWrongDirectionCapAndOverflowingTerminalUpdate() {
        String body="do if i eq x then return i; fi", after="return fallback;";
        reject("zero",source(0,7,0,"<","+",body,after));
        reject("wrong-up",source(0,7,1,"<","-",body,after));
        reject("wrong-down",source(7,0,1,">","+",body,after));
        reject("cap",source(0,129,2,"<","+",body,after));
        reject("overflow-up",source(Integer.MAX_VALUE-1,Integer.MAX_VALUE,2,"<","+",body,after));
        reject("overflow-down",source(Integer.MIN_VALUE+1,Integer.MIN_VALUE,2,">","-",body,after));
        reject("wide-overflow",source(0,Integer.MAX_VALUE,Integer.MIN_VALUE,"<","-",body,after));
        reject("dynamic",source(0,7,1,"<","+",body,after).replace("step = 1","step = x"));
    }
}
