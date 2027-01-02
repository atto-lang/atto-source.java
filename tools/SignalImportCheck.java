import dev.oreslang.compiler.StaticNominalAotCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Fail closed on unresolved library names, hidden dependencies and wrong arities. */
public final class SignalImportCheck {
    private static void reject(Path dir, String name, String imports, String condition) throws Exception {
        Path source = dir.resolve(name + ".atto");
        Path output = dir.resolve(name + ".classes");
        Files.writeString(source, imports + "\npub fnc main(): int { if " + condition
                + " do return 42; fi return 3; }\n");
        try {
            StaticNominalAotCompiler.compileExecutable(source, Map.of(), output);
            throw new AssertionError("accepted " + name);
        } catch (IllegalArgumentException rejected) {
            if (Files.exists(output)) throw new AssertionError("published " + name, rejected);
            System.out.println("Rejected " + name + " before emission: " + rejected.getMessage());
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory(Path.of("target"), "signal-imports-").toAbsolutePath();
        String imported = "import fnc reactive_can_grow from \"atto.alloc/reactive\";";
        reject(dir, "wrong_arity", imported, "reactive_can_grow(1, 2, 3)");
        reject(dir, "transitive", imported, "reactive_fits(1, 2, 3)");
        reject(dir, "missing", "", "reactive_can_grow(1, 2, 3, 4)");
        reject(dir, "wrong_layer", imported.replace("atto.alloc", "atto.core"),
                "reactive_can_grow(1, 2, 3, 4)");
    }
}
