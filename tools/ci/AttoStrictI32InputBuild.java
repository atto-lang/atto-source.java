import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Build-time compiler only: never part of the native guest runtime classpath. */
public final class AttoStrictI32InputBuild {
    private static final String SOURCE = """
        pub fnc magnitude(i32 x): i32 {
            const i32 zero = 0;
            const i32 one = 1;
            do if x < zero then return -(x + one); fi
            return x;
        }
        pub fnc evaluate(i32 x): i32 {
            const i32 zero = 0;
            const i32 y = magnitude(x);
            do if y eq zero then return 7; fi
            return y;
        }
        """;

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("expected output root");
        Path root = Files.createDirectory(Path.of(args[0]));
        var budget = new RealtimePrimitiveCompiler.Budget(1000, 8);
        var first = OresCompiler.compileRealtimePrimitiveStrictAtto(
                SOURCE, "evaluate", 1, budget, root.resolve("first"));
        var second = OresCompiler.compileRealtimePrimitiveStrictAtto(
                SOURCE, "evaluate", 1, budget, root.resolve("second"));
        if (first.sourceReport().reachableFunctions() != 2
                || first.sourceReport().maxCallDepth() != 2
                || first.classfileReport().verifiedMethods() != 2
                || !first.bytecodeSha256().equals(second.bytecodeSha256())
                || !Arrays.equals(Files.readAllBytes(first.classFile()), Files.readAllBytes(second.classFile())))
            throw new AssertionError("call graph or deterministic classfile mismatch");
        Path denied = root.resolve("denied");
        try {
            OresCompiler.compileRealtimePrimitiveStrictAtto(
                    SOURCE, "evaluate", 1, new RealtimePrimitiveCompiler.Budget(1,1), denied);
            throw new AssertionError("insufficient budget admitted");
        } catch (IllegalArgumentException expected) {
            if (!expected.getMessage().contains("resource budget exceeded") || Files.exists(denied))
                throw new AssertionError("not a pre-emission budget rejection", expected);
        }
        Path runtime = Files.createDirectory(root.resolve("runtime"));
        Files.copy(first.classFile(), runtime.resolve("RtPrimitiveModule.class"));
        System.out.println("STRICT_I32_INPUT_BYTECODE_SHA256=" + first.bytecodeSha256());
        System.out.println("STRICT_I32_INPUT_BUILD_PASS methods=2 depth=2 deterministic=true negative=1");
    }
}
