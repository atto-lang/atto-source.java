package dev.oreslang;

import dev.oreslang.compiler.CheckedI32PrimitiveCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedI32BranchRefinementTest {
    @TempDir Path root;
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
            new RealtimePrimitiveCompiler.Budget(1000,8);

    private void check(String name,String body,java.util.function.IntUnaryOperator oracle) throws Exception {
        Path output=root.resolve(name);
        CheckedI32PrimitiveCompiler.compile("pub fnc main(i32 x): i32 { "+body+" }",
                "main",1,BUDGET,output);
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
                CheckedI32PrimitiveCompiler.compile("pub fnc main(i32 x): i32 { "+body+" }",
                        "main",1,BUDGET,output));
        assertTrue(e.getMessage().startsWith("RT-CHECKED-I32:"),e.toString());
        assertFalse(Files.exists(output));
    }

    @Test
    void signedUpperAndLowerGuardsPermitCheckedArithmetic() throws Exception {
        check("upper","""
            const i32 max = 2147483647; const i32 one = 1;
            do if x < max then return x + one; fi
            return x;
            """,x->x==Integer.MAX_VALUE?x:Math.addExact(x,1));
        check("lower","""
            const i32 min = -2147483648; const i32 one = 1;
            do if min < x then return x - one; fi
            return x;
            """,x->x==Integer.MIN_VALUE?x:Math.subtractExact(x,1));
    }

    @Test
    void falseBranchAndEndpointExclusionPermitCheckedArithmetic() throws Exception {
        check("false","""
            const i32 min = -2147483648;
            do if x eq min then return x; else return -x; fi
            """,x->x==Integer.MIN_VALUE?x:Math.negateExact(x));
        check("neq","""
            const i32 max = 2147483647; const i32 one = 1;
            do if x neq max then return x + one; fi
            return x;
            """,x->x==Integer.MAX_VALUE?x:Math.addExact(x,1));
    }

    @Test
    void unsafeInclusiveWrongDirectionAndEscapingFactsReject() {
        reject("inclusive","""
            const i32 max = 2147483647; const i32 one = 1;
            do if x <= max then return x + one; fi return x;
            """);
        reject("wrong","""
            const i32 max = 2147483647; const i32 one = 1;
            do if x eq max then return x + one; fi return x;
            """);
        reject("join","""
            const i32 max = 2147483647; const i32 one = 1;
            do if x < max then const i32 y = x + one; fi
            return x + one;
            """);
        reject("interior","""
            const i32 zero = 0; const i32 one = 1;
            do if x neq zero then return x + one; fi return x;
            """);
    }
    @Test
    void signedMinimumIsAdmittedOnlyInRepresentableContexts() throws Exception {
        check("min-literal","return -2147483648;",x->Integer.MIN_VALUE);
        reject("min-negation","""
            const i32 min = -2147483648;
            return -min;
            """);
        Path output=root.resolve("positive-magnitude");
        assertThrows(IllegalArgumentException.class,()->
                CheckedI32PrimitiveCompiler.compile(
                        "pub fnc main(i32 x): i32 { return 2147483648; }",
                        "main",1,BUDGET,output));
        assertFalse(Files.exists(output));
    }
    @Test
    void namedSingletonOperandOrientationIsSymmetric() throws Exception {
        check("reverse-upper","""
            const i32 max = 2147483647; const i32 one = 1;
            do if max > x then return x + one; fi
            return x;
            """,x->x==Integer.MAX_VALUE?x:Math.addExact(x,1));
        check("reverse-ne","""
            const i32 min = -2147483648;
            do if min neq x then return -x; fi
            return x;
            """,x->x==Integer.MIN_VALUE?x:Math.negateExact(x));
        check("reverse-false","""
            const i32 max = 2147483647; const i32 one = 1;
            do if max <= x then return x; else return x + one; fi
            """,x->x==Integer.MAX_VALUE?x:Math.addExact(x,1));
        reject("reverse-inclusive","""
            const i32 max = 2147483647; const i32 one = 1;
            do if max >= x then return x + one; fi
            return x;
            """);
    }
}
