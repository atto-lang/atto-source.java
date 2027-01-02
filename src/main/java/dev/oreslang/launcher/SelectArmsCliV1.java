package dev.oreslang.launcher;

import dev.oreslang.compiler.SelectArmsGuestV1;
import dev.oreslang.compiler.SelectArmsV1;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

/**
 * {@code --select-arms-v1 run input.atto} runs the lowered program with the
 * Truffle evaluator and prints what main returned.
 * {@code --select-arms-v1 input.atto -o AttoGuest.java} writes the directly
 * compiled class instead. A .jar destination builds the executable guest.
 */
final class SelectArmsCliV1 {
    private SelectArmsCliV1() { }

    static final String USAGE = "usage: --select-arms-v1 run input.atto | --select-arms-v1 input.atto -o AttoGuest.java | " + SelectArmsJarV1.USAGE;

    /** Returns the exit status, or -1 when the arguments are wrong. */
    static int run(String[] args) throws IOException {
        if (args.length == 4 && args[3].endsWith(".jar")) return SelectArmsJarV1.run(args);
        boolean evaluate = args.length == 3 && args[1].equals("run");
        boolean emit = args.length == 4 && args[2].equals("-o")
                && Path.of(args[3]).getFileName().toString().equals("AttoGuest.java");
        if (!evaluate && !emit) return -1;
        Path input = Path.of(args[evaluate ? 2 : 1]);
        if (!input.toString().endsWith(".atto") || !Files.isRegularFile(input, LinkOption.NOFOLLOW_LINKS)) return -1;
        String source = dev.oreslang.runtime.BoundedSourceReader.readUtf8(input);
        try {
            if (emit) {
                // Never replaces an existing file.
                Files.write(Path.of(args[3]), SelectArmsGuestV1.emitJava(source).getBytes(StandardCharsets.UTF_8),
                        java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
                return 0;
            }
            // The .atto name selects checked 64-bit arithmetic.
            var program = Source.newBuilder("ores", SelectArmsV1.lower(source), "select-arms.atto").buildLiteral();
            try (var context = Context.newBuilder("ores").option("engine.WarnInterpreterOnly", "false").build()) {
                System.out.println(context.eval(program).asLong());
                return 0;
            }
        } catch (SelectArmsV1.Rejection | PolyglotException failure) {
            System.err.println(failure.getMessage());
            return 1;
        }
    }
}
