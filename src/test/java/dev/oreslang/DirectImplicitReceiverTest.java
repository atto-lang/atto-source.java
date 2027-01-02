package dev.oreslang;

import dev.oreslang.compiler.StaticNominalAotCompiler;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class DirectImplicitReceiverTest {
    @TempDir Path dir;

    private long execute(String source) throws Exception {
        Path path = Files.writeString(dir.resolve("call.atto"), source);
        Path output = dir.resolve("classes");
        var unit = StaticNominalAotCompiler.compileExecutable(path, Map.of(), output);
        try (var loader = new URLClassLoader(new java.net.URL[]{output.toUri().toURL()}, getClass().getClassLoader())) {
            return (long) loader.loadClass(unit.binaryName()).getMethod("run").invoke(null);
        }
    }

    @Test void lexicalFamilyBeatsSameArityRoot() throws Exception {
        assertEquals(23, execute("""
                fnc sample(int n): int { return 99; }
                define class Meter as
                    let int reading = 20;
                    sample(int n): int { return self.reading + n; }
                    pub result(): int { return sample(3); }
                end
                pub fnc main(): int {
                    let Meter m = new Meter();
                    return m.result();
                }
                """));
    }

    @Test void localCallbackBeatsSameArityMethodAndKeepsTransferredCapture() throws Exception {
        assertEquals(42, execute("""
                define class Item as pub let int x; end
                fnc save(rebind Item p): (fnc(int) => int) { return |int n| -> p.x + n; }
                define class Meter as
                    sample(int n): int { return 99; }
                    pub result(): int {
                        let mut Item a = new Item(41);
                        val sample = save(take! a);
                        return sample(1);
                    }
                end
                pub fnc main(): int {
                    let Meter m = new Meter();
                    return m.result();
                }
                """));
    }

    @Test void discardedResultStillMutatesExactlyOnce() throws Exception {
        assertEquals(12, execute("""
                define class Meter as
                    let int reading = 10;
                    advance(mut self)(int n): int {
                        self.reading = self.reading + n;
                        return self.reading;
                    }
                    pub tick(mut self)(): void { advance(2); return; }
                    pub result(): int { return self.reading; }
                end
                pub fnc main(): int {
                    let mut Meter m = new Meter();
                    m.tick();
                    return m.result();
                }
                """));
    }

    @Test void widthOfRootFunctionCannotReplaceMethodWidth() {
        var error = assertThrows(IllegalArgumentException.class, () -> execute("""
                fnc sample(): int { return 9; }
                define class Meter as
                    sample(): i32 { return 7; }
                    pub result(): int { return sample(); }
                end
                pub fnc main(): int {
                    let Meter m = new Meter();
                    return m.result();
                }
                """));
        assertTrue(error.getMessage().contains("i32") && error.getMessage().contains("int"), error::getMessage);
        assertFalse(Files.exists(dir.resolve("classes")));
    }
}
