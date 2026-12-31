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

final class CheckedI32ReturnFlowTest {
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
        assertThrows(IllegalArgumentException.class,()->
                CheckedI32PrimitiveCompiler.compile(source(body),"main",1,BUDGET,output));
        assertFalse(Files.exists(output));
    }
    @Test
    void terminatingGuardsRefineSuccessor() throws Exception {
        check("upper","""
            do if x eq max then return x; fi
            return x + one;
            """,x->x==Integer.MAX_VALUE?x:Math.addExact(x,1));
        check("lower","""
            do if min eq x then return x; fi
            return -x;
            """,x->x==Integer.MIN_VALUE?x:Math.negateExact(x));
        check("two-guards","""
            do if x eq min || x eq max then return x; fi
            return -x - one;
            """,x->x==Integer.MIN_VALUE||x==Integer.MAX_VALUE?x:Math.subtractExact(Math.negateExact(x),1));
    }
    @Test
    void nestedReturnAndLiveJoin() throws Exception {
        check("nested","""
            do if x >= zero then
                do if x eq max then return x; fi
            fi
            return x + one;
            """,x->x==Integer.MAX_VALUE?x:Math.addExact(x,1));
        check("else-live","""
            do if x < max then const i32 branchLocal = x + one;
            else return x; fi
            return x + one;
            """,x->x==Integer.MAX_VALUE?x:Math.addExact(x,1));
    }
    @Test
    void nonterminatingPathsAndWrongGuardsRemainUnsafe() {
        reject("live-max","""
            do if x < max then const i32 y = x + one; fi
            return x + one;
            """);
        reject("wrong","""
            do if x < max then return x; fi
            return x + one;
            """);
        reject("nested-live","""
            do if x >= zero then
                do if x < max then return x; fi
            fi
            return x + one;
            """);
        reject("scope","""
            do if x < max then const i32 y = x + one; else return x; fi
            return y;
            """);
    }
}
