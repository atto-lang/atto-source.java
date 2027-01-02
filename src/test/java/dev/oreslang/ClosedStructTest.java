package dev.oreslang;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import dev.oreslang.compiler.StaticNominalAotCompiler;
import dev.oreslang.compiler.StructAotCli;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;

final class ClosedStructTest {
    private static final String ABCD = """
            define struct Abcd {
                int foo
                bool bar
            } with {
                constructor(int foo) { self.foo = 5; self.bar = true }
            }
            pub fnc main(): int {
                const Abcd a = Abcd::make(17);
                const Abcd b = Abcd::make{17, false};
                return a.foo * 10 + b.foo;
            }
            """;

    @Test void independentValues() throws Exception {
        var entry = Files.writeString(dir.resolve("entry.atto"), ABCD);
        var classes = dir.resolve("classes");
        var unit = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), classes);
        try (var loader = new URLClassLoader(new java.net.URL[]{classes.toUri().toURL()},
                                             getClass().getClassLoader())) {
            assertEquals(67L, loader.loadClass(unit.binaryName()).getMethod("run").invoke(null));
        }
    }

    @TempDir Path dir;

    @Test void preservesExistingArtifacts() throws Exception {
        var entry = Files.writeString(dir.resolve("input.atto"), ABCD);
        var jar = Files.writeString(dir.resolve("old.jar"), "keep");
        var link = Files.createSymbolicLink(dir.resolve("link.jar"), jar);
        for (Path target : new Path[]{jar, link}) {
            assertThrows(java.nio.file.FileAlreadyExistsException.class,
                    () -> StructAotCli.main(new String[]{entry.toString(), target.toString()}));
            assertEquals("keep", Files.readString(jar));
            assertTrue(Files.isSymbolicLink(link));
        }
    }

    @Test void rejectInvalidBodiesEvenWhenUnused() {
        for (String broken : new String[]{
                ABCD.replace("self.bar = true", ""),
                ABCD.replace("self.bar = true", "self.bar=true; self.bar=false"),
                ABCD.replace("self.foo = 5", "self.foo = self.foo"),
                ABCD.replace("self.foo = 5", "self.foo = false"),
                ABCD.replace("self.foo = 5", "self.foo = \"5\""),
                ABCD.replace("self.foo = 5; self.bar = true", "constructor(1);"),
                ABCD.replace("Abcd::make(17)", "Abcd::make(17, false)"),
                ABCD.replace("Abcd::make{17, false}", "Abcd::make{17}"),
                ABCD + " fnc unexpected():int{return 1;}"}) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(broken), broken);
        }
    }
}
