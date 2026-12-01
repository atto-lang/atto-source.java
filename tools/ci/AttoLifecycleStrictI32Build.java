import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Build-time only. The native image receives only audited generated classfile
 * and the existing static entry, never this driver or the host compiler. */
public final class AttoLifecycleStrictI32Build {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("source and scratch directory required");
        String source = Files.readString(Path.of(args[0]));
        Path root = Path.of(args[1]);
        Files.createDirectory(root);
        var budget = new RealtimePrimitiveCompiler.Budget(10000, 8);
        var first = OresCompiler.compileRealtimePrimitiveStrictAtto(source, "main", 0, budget, root.resolve("first"));
        var second = OresCompiler.compileRealtimePrimitiveStrictAtto(source, "main", 0, budget, root.resolve("second"));
        if (first.sourceReport().reachableFunctions() != 3
                || first.classfileReport().verifiedMethods() != 3
                || !first.bytecodeSha256().equals(second.bytecodeSha256())
                || !Arrays.equals(Files.readAllBytes(first.classFile()), Files.readAllBytes(second.classFile()))) {
            throw new AssertionError("static call graph or deterministic classfile mismatch");
        }
        Path rejected = root.resolve("reject-budget");
        try {
            OresCompiler.compileRealtimePrimitiveStrictAtto(
                    source, "main", 0, new RealtimePrimitiveCompiler.Budget(1, 1), rejected);
            throw new AssertionError("insufficient source budget unexpectedly admitted");
        } catch (IllegalArgumentException expected) {
            if (!expected.getMessage().contains("resource budget exceeded")
                    || Files.exists(rejected)) throw new AssertionError("not a pre-emission budget denial", expected);
        }
        Path wide = root.resolve("reject-wide");
        try {
            OresCompiler.compileRealtimePrimitiveStrictAtto(
                    "pub fnc main(): int { return 42; }", "main", 0, budget, wide);
            throw new AssertionError("i64 unexpectedly admitted by strict i32 profile");
        } catch (IllegalArgumentException expected) {
            if (Files.exists(wide)) throw new AssertionError("wide source published artifacts", expected);
        }
        Path runtime = Files.createDirectory(root.resolve("runtime"));
        Files.copy(first.classFile(), runtime.resolve("RtPrimitiveModule.class"));
        System.out.println("STATIC_LIFECYCLE_CLASSFILE_SHA256=" + first.bytecodeSha256());
        System.out.println("STATIC_LIFECYCLE_METHODS=3 DETERMINISTIC=true NEGATIVE=2");
    }
}
