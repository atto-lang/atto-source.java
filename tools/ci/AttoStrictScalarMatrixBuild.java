import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Build-time compiler only; no compiler code enters the native guest classpath. */
public final class AttoStrictScalarMatrixBuild {
    private static final String SOURCE = """
        pub fnc ordering(i32 a, i32 b): i32 {
            do if a < b then return 1; fi
            do if a eq b then return 2; fi
            return 3;
        }
        pub fnc arithmetic(i32 a, i32 b): i32 {
            return a * b + a - b;
        }
        pub fnc evaluate(i32 a, i32 b, bool reverse, bool compute): i32 {
            do if compute then return arithmetic(a,b); fi
            do if reverse then return ordering(b,a); fi
            return ordering(a,b);
        }
        """;

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("expected output root");
        Path root = Files.createDirectory(Path.of(args[0]));
        var budget = new RealtimePrimitiveCompiler.Budget(1000, 8);
        var a = OresCompiler.compileRealtimePrimitiveStrictAtto(
                SOURCE, "evaluate", 4, budget, root.resolve("a"));
        var b = OresCompiler.compileRealtimePrimitiveStrictAtto(
                SOURCE, "evaluate", 4, budget, root.resolve("b"));
        if (a.sourceReport().reachableFunctions()!=3
                || a.sourceReport().maxCallDepth()!=2
                || a.classfileReport().verifiedMethods()!=3
                || !a.bytecodeSha256().equals(b.bytecodeSha256())
                || !Arrays.equals(Files.readAllBytes(a.classFile()),Files.readAllBytes(b.classFile())))
            throw new AssertionError("call graph or deterministic bytecode mismatch");
        Path denied = root.resolve("denied");
        try {
            OresCompiler.compileRealtimePrimitiveStrictAtto(
                    SOURCE,"evaluate",4,new RealtimePrimitiveCompiler.Budget(1,1),denied);
            throw new AssertionError("budget denial missing");
        } catch (IllegalArgumentException e) {
            if (!e.getMessage().contains("resource budget exceeded") || Files.exists(denied))
                throw new AssertionError("not a pre-emission budget denial",e);
        }
        Path runtime = Files.createDirectory(root.resolve("runtime"));
        Files.copy(a.classFile(),runtime.resolve("RtPrimitiveModule.class"));
        System.out.println("STRICT_SCALAR_MATRIX_BYTECODE_SHA256="+a.bytecodeSha256());
        System.out.println("STRICT_SCALAR_MATRIX_BUILD_PASS methods=3 depth=2 deterministic=true negative=1");
    }
}
