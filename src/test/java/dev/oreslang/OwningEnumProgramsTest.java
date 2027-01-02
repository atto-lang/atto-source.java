package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.ReturnCleanupChecker;
import dev.oreslang.types.TypeChecker;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Generic enums and enums that own their fields. The programs are the ones that
 * atto-source.net runs in fixtures/enums-v1, with `define pub class` where a
 * public constructor needs it, and with this compiler's own refusals.
 */
final class OwningEnumProgramsTest {
    private static final Path ROOT = Path.of("src/test/resources/enums-v1");

    static Stream<Path> pass() throws IOException { return programs("pass"); }

    static Stream<Path> reject() throws IOException { return programs("reject"); }

    private static Stream<Path> programs(String folder) throws IOException {
        try (Stream<Path> files = Files.list(ROOT.resolve(folder))) {
            return files.sorted().toList().stream();
        }
    }

    private static String note(String source, String key) {
        return source.lines().filter(line -> line.startsWith("// " + key + ": ")).findFirst()
                .orElseThrow(() -> new AssertionError("no `" + key + "` line"))
                .substring(key.length() + 5);
    }

    private static void check(String source) {
        Ast.Program typed = TypeChecker.check(Parser.parse(source));
        OwnershipChecker.check(typed);
        ReturnCleanupChecker.check(typed);
    }

    @ParameterizedTest
    @MethodSource("pass")
    void runs(Path program) throws IOException {
        String source = Files.readString(program);
        check(source);
        assertEquals(Integer.parseInt(note(source, "exit")), run(source));
    }

    @ParameterizedTest
    @MethodSource("reject")
    void refuses(Path program) throws IOException {
        String source = Files.readString(program);
        String message = String.valueOf(assertThrows(RuntimeException.class, () -> check(source)).getMessage());
        assertTrue(message.contains(note(source, "expect")), message);
    }

    static Stream<Path> importsPass() throws IOException { return programs("imports/pass"); }

    static Stream<Path> importsReject() throws IOException { return programs("imports/reject"); }

    /** Enums of another file, under the names that the importing file uses for them. */
    @ParameterizedTest
    @MethodSource("importsPass")
    void runsWithEnumsOfAnotherFile(Path program) throws Exception {
        String source = Files.readString(program);
        var output = new java.io.ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithExitStatus(program, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), output, OutputStream.nullOutputStream());
        assertEquals(Integer.parseInt(note(source, "exit")), result.exitStatus());
        // An actor can only say what it got.
        if (source.contains("// says: "))
            assertEquals(note(source, "says"), String.join(" ", output.toString(StandardCharsets.UTF_8).lines().toList()));
    }

    @ParameterizedTest
    @MethodSource("importsReject")
    void refusesWrongUseOfEnumsOfAnotherFile(Path program) throws Exception {
        String message = String.valueOf(assertThrows(Exception.class,
                () -> LinkedProgramRunner.validate(program)).getMessage());
        assertTrue(message.contains(note(Files.readString(program), "expect")), message);
    }

    /** A generic function that copies a field out of a lent enum needs a type that can be copied. */
    @Test
    void aGenericCopyOutOfALentEnumNeedsACopyType() {
        String program = """
                define enum Poll<T> { Ready { value: T }, Pending }
                define pub class Box as pub let int value; pub constructor(int value) { self.value = value; } end
                fnc or_else<T>(Poll<T> poll, T other): T {
                  return match poll over on Ready { value } -> value, on Pending -> other end;
                }
                fnc outer<T>(Poll<T> poll, T other): T { return or_else(poll, other); }
                pub fnc main(): int { return %s; }
                """;
        check(program.formatted("outer(Poll.Ready { value: 3 }, 1)"));
        String message = assertThrows(RuntimeException.class, () -> check(program.formatted(
                "outer(Poll.Ready { value: new Box(3) }, new Box(1)).value"))).getMessage();
        assertTrue(message.contains("needs a Copy type for 'T'"), message);
    }

    @Test
    void aFieldOfAnObjectIsTakenOnlyWhenTheNextStatementFillsItAgain() {
        String program = """
                define enum Tree<T> { Leaf, Node { left: Tree<T>, value: T, right: Tree<T> } }
                define pub class Holder as
                  let Tree<int> tree = Tree.Leaf;
                  pub swap(): void { let Tree<int> old = take! self.tree; %s }
                end
                """;
        check(program.formatted("set self.tree <- Tree.Leaf;"));
        assertThrows(RuntimeException.class, () -> check(program.formatted("")));
    }

    private static int run(String source) throws IOException {
        Source guest = Source.newBuilder(OresLanguage.ID, source, "owning-enums.atto")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(guest).asInt();
        } catch (PolyglotException stopped) {
            if (stopped.isExit()) return stopped.getExitStatus();
            throw stopped;
        }
    }
}
