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

final class CheckedI32CompoundRefinementTest {
    @TempDir Path root;
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
            new RealtimePrimitiveCompiler.Budget(1000,8);
    private static final String CONSTANTS = """
        const i32 min = -2147483648; const i32 max = 2147483647;
        const i32 zero = 0; const i32 one = 1;
        """;
    private static String source(String body) {
        return "pub fnc main(i32 x): i32 { "+CONSTANTS+body+" }";
    }
    private void check(String name,String body,IntUnaryOperator oracle) throws Exception {
        Path output=root.resolve(name);
        CheckedI32PrimitiveCompiler.compile(source(body),"main",1,BUDGET,output);
        try(var loader=new URLClassLoader(new java.net.URL[]{output.toUri().toURL()})) {
            var method=Class.forName("RtPrimitiveModule",true,loader).getDeclaredMethod("main",int.class);
            method.setAccessible(true);
            for(int x:new int[]{Integer.MIN_VALUE,Integer.MIN_VALUE+1,-32768,-1,0,1,32767,
                    Integer.MAX_VALUE-1,Integer.MAX_VALUE})
                assertEquals(oracle.applyAsInt(x),method.invoke(null,x),"input="+x);
        }
    }
    private void reject(String name,String body) {
        Path output=root.resolve(name);
        var e=assertThrows(IllegalArgumentException.class,()->
                CheckedI32PrimitiveCompiler.compile(source(body),"main",1,BUDGET,output));
        assertTrue(e.getMessage().startsWith("RT-CHECKED-I32:"),e.toString());
        assertFalse(Files.exists(output));
    }
    @Test
    void bothRequiredPredicatesNarrowBothEndpoints() throws Exception {
        check("and","""
            do if x > min && x < max then return -x; fi
            return x;
            """,x->x==Integer.MIN_VALUE||x==Integer.MAX_VALUE?x:Math.negateExact(x));
        check("false-or","""
            do if x eq min || x eq max then return x; else return -x; fi
            """,x->x==Integer.MIN_VALUE||x==Integer.MAX_VALUE?x:Math.negateExact(x));
    }
    @Test
    void alternativePathsUseHullNotIntersection() throws Exception {
        check("or","""
            do if x < zero || x < max then return x + one; fi
            return x;
            """,x->x==Integer.MAX_VALUE?x:Math.addExact(x,1));
        check("false-and","""
            do if x >= max && x eq max then return x; else return x + one; fi
            """,x->x==Integer.MAX_VALUE?x:Math.addExact(x,1));
        reject("unsafe-or","""
            do if x < zero || x >= max then return x + one; fi
            return x;
            """);
        reject("unsafe-false-and","""
            do if x < zero && x < max then return x; else return x + one; fi
            """);
    }
    @Test
    void shortCircuitRightOperandUsesOnlyItsExecutionPath() throws Exception {
        check("rhs-and","""
            do if x < max && x + one > zero then return one; fi
            return zero;
            """,x->x<Integer.MAX_VALUE&&Math.addExact(x,1)>0?1:0);
        check("rhs-or","""
            do if x eq max || x + one > zero then return one; fi
            return zero;
            """,x->x==Integer.MAX_VALUE||Math.addExact(x,1)>0?1:0);
        reject("unsafe-rhs-and","""
            do if x <= max && x + one > zero then return one; fi
            return zero;
            """);
        reject("unsafe-rhs-or","""
            do if x < max || x + one > zero then return one; fi
            return zero;
            """);
    }
}
