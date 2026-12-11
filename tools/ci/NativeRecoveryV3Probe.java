package dev.oreslang.launcher;

import dev.oreslang.OresLanguage;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.NativeBuildMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.PolyglotException;

/** Native Image host probe; checks full-width guest values, never exit-code truncation. */
public final class NativeRecoveryV3Probe {
    private static void require(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
    private static long run(String source, String label) throws Exception {
        var checked = OresCompiler.parseAndTypeCheckStrictAtto(source);
        String unit = label + ".atto";
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build();
             var lease = OresLanguage.openPrecheckedProgram(unit, source, checked)) {
            return context.eval(Source.newBuilder(OresLanguage.ID, source, unit)
                    .mimeType(OresLanguage.MIME_TYPE).cached(false).build()).asLong();
        }
    }
    public static void main(String[] args) throws Exception {
        require(args.length == 1, "expected pinned corpus path");
        require(NativeBuildMode.kind() == NativeBuildMode.Kind.AOT, "not AOT host");
        require(org.graalvm.nativeimage.ImageInfo.inImageRuntimeCode(), "not Native Image runtime");
        Path dir = Path.of(args[0]);
        var rows = Files.readAllLines(dir.resolve("expected.tsv"));
        require(rows.getFirst().equals("case\tcategory\tvalue"), "bad corpus header");
        var seen = new HashSet<String>();
        int values = 0, zeros = 0;
        for (String row : rows.subList(1, rows.size())) {
            String[] f = row.split("\t", -1);
            require(f.length == 3 && f[0].matches("[a-z]+(?:-[a-z]+)*") && seen.add(f[0]), "bad case");
            String source = Files.readString(dir.resolve(f[0] + ".atto"));
            if (f[1].equals("ok")) {
                require(run(source, f[0]) == Long.parseLong(f[2]), f[0] + " wrong value");
                values++;
            } else {
                require(f[1].equals("divide-zero") && f[2].equals("-"), "bad category");
                try {
                    run(source, f[0]);
                    throw new AssertionError(f[0] + " unexpectedly succeeded");
                } catch (PolyglotException ex) {
                    require(ex.getMessage().contains("ORES_I64_DIVISION_BY_ZERO"), f[0] + " wrong error");
                }
                zeros++;
            }
        }
        require(values == 8 && zeros == 2, "incomplete corpus");
        int denied = 0;
        for (String bad : new String[] {
            "pub fnc main():int{throw 42;}",
            "pub fnc main():int{try{return 1/0;}catch(e){if e is type ArithmeticOverflowError{return 73;}else{throw other;}}finally{}}",
            "pub fnc main():int{try{return 1/0;}catch(e){throw e;}finally{}}",
            "pub fnc main():int{try{return 1/0;}catch(e){if e is type Error{return 73;}else{throw e;}}finally{}}"
        }) {
            try {
                OresCompiler.parseAndTypeCheckStrictAtto(bad);
                throw new AssertionError("unsupported throw admitted");
            } catch (IllegalArgumentException ex) {
                require(ex.getMessage().contains("ATTO_STRICT_TYPED_TRAP_UNSUPPORTED"), "wrong diagnostic");
                denied++;
            }
        }
        require(denied == 4, "incomplete denials");
        System.out.println("JAVA_NATIVE_IMAGE_RECOVERY_PASS values=8 divide_zero=2 denied=4 host_aot=true guest_aot=NOT_ESTABLISHED");
    }
}
