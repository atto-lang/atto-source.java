import dev.oreslang.compiler.StaticNominalAotCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Build-time only. The launch classpath excludes this helper and the compiler. */
final class CompileReactiveGuest {
    public static void main(String[] args) throws Exception {
        Path entry = Path.of(args[0]);
        Path classes = Path.of(args[1]);
        try {
            var executable = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), classes);
            Files.writeString(Path.of(args[2]), executable.binaryName());
        } catch (IllegalArgumentException rejected) {
            if (Files.exists(classes)) throw rejected;
            System.err.println("SOURCE_REJECTED " + rejected);
            System.exit(3);
        }
    }
}
