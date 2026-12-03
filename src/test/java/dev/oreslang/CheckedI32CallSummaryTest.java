package dev.oreslang;

import dev.oreslang.compiler.CheckedI32PrimitiveCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedI32CallSummaryTest {
    @TempDir Path root;
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
            new RealtimePrimitiveCompiler.Budget(1000,8);

    private void check(String name,String source,int methods,
                       java.util.function.IntUnaryOperator oracle) throws Exception {
        Path output=root.resolve(name);
        var artifact=CheckedI32PrimitiveCompiler.compile(source,"main",1,BUDGET,output);
        assertEquals(methods,artifact.classfileReport().verifiedMethods());
        try(var loader=new URLClassLoader(new java.net.URL[]{output.toUri().toURL()})) {
            var method=Class.forName("RtPrimitiveModule",true,loader).getDeclaredMethod("main",int.class);
            method.setAccessible(true);
            for(int x:new int[]{Integer.MIN_VALUE,Integer.MIN_VALUE+1,-32768,-1,0,1,32767,
                    Integer.MAX_VALUE-1,Integer.MAX_VALUE})
                assertEquals(oracle.applyAsInt(x),method.invoke(null,x),"input="+x);
        }
    }

    private void reject(String name,String source) {
        Path output=root.resolve(name);
        assertThrows(IllegalArgumentException.class,()->
                CheckedI32PrimitiveCompiler.compile(source,"main",1,BUDGET,output));
        assertFalse(Files.exists(output),"rejection must precede emission");
    }

    @Test
    void forwardCallsAndNestedSummariesBoundArithmetic() throws Exception {
        check("forward","""
            pub fnc main(i32 x): i32 {
                const i32 y = bounded(x);
                const i32 one = 1;
                return y + one;
            }
            pub fnc bounded(i32 x): i32 {
                const i32 y = choice(x);
                const i32 two = 2;
                return y * two;
            }
            pub fnc choice(i32 x): i32 {
                const i32 zero = 0;
                do if x < zero then return 3; else return 7; fi
            }
            """,3,x->x<0?7:15);
    }

    @Test
    void summariesUnionAllReturnsAndRespectArity() throws Exception {
        check("arity","""
            pub fnc choose(i32 x): i32 {
                const i32 zero = 0;
                do if x < zero then return 2; fi
                return 4;
            }
            pub fnc choose(i32 x,i32 y): i32 { return 10; }
            pub fnc main(i32 x): i32 {
                const i32 a = choose(x);
                const i32 b = choose(x,x);
                return a + b;
            }
            """,3,x->x<0?12:14);
        check("signed","""
            pub fnc bounded(i32 x): i32 {
                const i32 zero = 0;
                do if x < zero then return -7; else return 7; fi
            }
            pub fnc main(i32 x): i32 {
                const i32 y = bounded(x);
                return -y;
            }
            """,2,x->x<0?7:-7);
    }

    @Test
    void unsafeReturnAndUnknownDomainAreNotHiddenByCallers() {
        reject("unsafe-union","""
            pub fnc pick(i32 x): i32 {
                const i32 zero = 0;
                do if x eq zero then return 2147483647; fi
                return 1;
            }
            pub fnc main(i32 x): i32 {
                const i32 one = 1;
                return pick(x) + one;
            }
            """);
        reject("context-insensitive","""
            pub fnc inc(i32 x): i32 { const i32 one = 1; return x + one; }
            pub fnc main(i32 x): i32 { return inc(0); }
            """);
        reject("recursive","""
            pub fnc recur(i32 x): i32 { return recur(x); }
            pub fnc main(i32 x): i32 { return recur(x); }
            """);
        reject("unreachable-unsafe","""
            pub fnc bad(i32 x): i32 { return -x; }
            pub fnc main(i32 x): i32 { return x; }
            """);
    }

    @Test
    void cachedCallSummaryCannotHideOverDepthUnreachableChain() {
        StringBuilder source = new StringBuilder("pub fnc main(i32 x): i32 { return x; }\n");
        // A 33-function chain is outside the checked admission profile,
        // even if its leaf is memoized first or no entry path reaches it.
        for (int i = 32; i >= 0; i--) {
            source.append("pub fnc chain_").append(i).append("(i32 x): i32 { return ");
            if (i == 32) source.append("x");
            else source.append("chain_").append(i + 1).append("(x)");
            source.append("; }\n");
        }
        Path output = root.resolve("over-depth");
        var error = assertThrows(IllegalArgumentException.class, () ->
                CheckedI32PrimitiveCompiler.compile(source.toString(), "main", 1,
                        new RealtimePrimitiveCompiler.Budget(10000,64), output));
        assertTrue(error.getMessage().contains("RT-CHECKED-I32: recursive or deep call graph"),
                error::getMessage);
        assertFalse(Files.exists(output));
    }
}
