package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.compiler.SelectArmsGuestV1;
import dev.oreslang.compiler.SelectArmsV1;
import java.net.URI;
import java.net.URLClassLoader;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The shared select-arms corpus. Rejections match byte for byte. Accepted
 * programs compute the recorded result both in the Truffle evaluator and as a
 * directly compiled class.
 */
final class SelectArmsV1Test {
    private record Case(String name, String expect, String source, String output) { }

    private static List<Case> corpus() throws Exception {
        String text = Files.readString(Path.of("tests/select_arms_v1/corpus.txt"));
        var cases = new ArrayList<Case>();
        for (String entry : text.split("=== ")) {
            if (entry.isEmpty()) continue;
            String[] head = entry.split("\n", 3);
            String[] body = head[2].split("--- output\n", 2);
            cases.add(new Case(head[0], head[1].substring(4), body[0], body[1]));
        }
        assertTrue(cases.size() >= 100, "corpus is truncated");
        return cases;
    }

    private static List<Case> accepted() throws Exception {
        return corpus().stream().filter(c -> !c.expect.startsWith("reject")).toList();
    }

    @Test
    void lowering_matches_every_other_compiler() throws Exception {
        for (Case c : corpus()) {
            if (c.expect.startsWith("reject")) {
                var failure = assertThrows(SelectArmsV1.Rejection.class, () -> SelectArmsV1.lower(c.source), c.name);
                assertEquals(c.output, failure.getMessage() + "\n", c.name);
                assertThrows(SelectArmsV1.Rejection.class, () -> SelectArmsGuestV1.emitJava(c.source), c.name);
            } else {
                assertEquals(c.output, SelectArmsV1.lower(c.source), c.name);
            }
        }
    }

    @Test
    void the_evaluator_computes_every_result() throws Exception {
        for (Case c : accepted()) {
            try (var context = Context.newBuilder("ores").option("engine.WarnInterpreterOnly", "false").build()) {
                var program = Source.newBuilder("ores", SelectArmsV1.lower(c.source), "select-arms.atto").buildLiteral();
                if (c.expect.startsWith("result ")) {
                    assertEquals(Long.parseLong(c.expect.substring(7)), context.eval(program).asLong(), c.name);
                } else {
                    var fault = assertThrows(PolyglotException.class, () -> context.eval(program), c.name);
                    assertTrue(fault.getMessage().toLowerCase(java.util.Locale.ROOT).contains("overflow"), c.name + ": " + fault.getMessage());
                }
            }
        }
    }

    @Test
    void the_directly_compiled_class_computes_every_result(@TempDir Path dir) throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        for (Case c : accepted()) {
            Path classes = Files.createDirectory(dir.resolve(c.name));
            String java = SelectArmsGuestV1.emitJava(c.source);
            assertFalse(java.contains("oreslang"), "the class must not use the evaluator");
            var file = new SimpleJavaFileObject(URI.create("string:///AttoGuest.java"), JavaFileObject.Kind.SOURCE) {
                @Override public CharSequence getCharContent(boolean ignore) { return java; }
            };
            assertTrue(compiler.getTask(null, null, null,
                    List.of("-Xlint:all", "-Werror", "-d", classes.toString()), null, List.of(file)).call(), c.name);
            try (var loader = new URLClassLoader(new URL[] {classes.toUri().toURL()}, null)) {
                var run = loader.loadClass("AttoGuest").getMethod("run");
                if (c.expect.startsWith("result ")) {
                    assertEquals(Long.parseLong(c.expect.substring(7)), run.invoke(null), c.name);
                } else {
                    var fault = assertThrows(java.lang.reflect.InvocationTargetException.class, () -> run.invoke(null), c.name);
                    assertInstanceOf(ArithmeticException.class, fault.getCause(), c.name);
                }
            }
        }
    }
}
