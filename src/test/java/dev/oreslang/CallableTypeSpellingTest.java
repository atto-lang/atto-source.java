package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Every spelling of a function type names the same type (atto-spec unit-tuple-record-v3). */
final class CallableTypeSpellingTest {
    private static final String CANONICAL = "fnc(int, string) => bool";
    private static final List<String> SPELLINGS = List.of(
            CANONICAL,
            "fnc(int, string) -> bool",
            "fnc(int, string). => bool",
            "fnc(int, string). -> bool",
            "(int, string) => bool",
            "(int, string) -> bool",
            "(int, string). => bool",
            "(int, string). -> bool",
            "|int, string|. => bool",
            "|int, string|. -> bool",
            "Fnc<bool, (int, string)>",
            "Fnc<bool, .(int, string)>",
            "Fnc<bool, (|int, string|)>",
            "Fnc<bool, (int, string).>",
            "Fnc<bool(int, string)>");

    /** Declarations with a hole for the type; {@code @} marks it. */
    private static final Map<String, String> POSITIONS = Map.of(
            "alias", "type Op = @;",
            "parameter", "fnc f(@ op): void { return; }",
            "name-first parameter", "fnc f(op: @): void { return; }",
            "local", "fnc f(): void { val @ op = g; return; }",
            "name-first local", "fnc f(): void { val op: @ = g; return; }",
            "type argument", "fnc f(Option<@> op): void { return; }",
            "lambda parameter", "fnc f(): void { val h = |@ op| -> 1; return; }",
            "nested parameter", "fnc f(fnc(@) => int h): void { return; }",
            "class field", "class Box as\n  val @ op;\nend",
            "module binding", "define module m as\n  const @ op = g;\nend");

    private static final String ADD = "fnc add(int a, int b): int { return a + b; }\n";

    private static Object tree(String position, String type) {
        return Parser.parse(position.replace("@", type)).modules().stream()
                .map(Ast.ModuleDecl::declarations).toList().toString();
    }

    private static String run(String source) throws Exception {
        var out = new ByteArrayOutputStream();
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                .option("engine.WarnInterpreterOnly", "false").out(out).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source, "spelling.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build());
        }
        return out.toString(StandardCharsets.UTF_8).trim();
    }

    private static String prints(String value) {
        return "pub fnc main(): void { stdio.println(" + value + "); return; }\n";
    }

    @TestFactory List<DynamicTest> everySpellingIsTheSameTypeInEveryPosition() {
        List<DynamicTest> tests = new ArrayList<>();
        POSITIONS.forEach((name, position) -> SPELLINGS.forEach(type -> tests.add(
                DynamicTest.dynamicTest(name + ": " + type,
                        () -> assertEquals(tree(position, CANONICAL), tree(position, type))))));
        return tests;
    }

    @TestFactory List<DynamicTest> everySpellingRuns() {
        return List.of("fnc(int, int) => int", "fnc(int, int) -> int", "(int, int) => int", "(int, int) -> int",
                "(int, int). => int", "(int, int). -> int", "|int, int|. => int", "|int, int|. -> int",
                "Fnc<int, (int, int)>").stream().map(type -> DynamicTest.dynamicTest(type, () ->
                assertEquals("42", run(ADD + "fnc apply(" + type + " f): int { return f(40, 2); }\n"
                        + prints("apply(add)"))))).toList();
    }

    @Test void emptyParameterListsHaveArityZero() {
        for (String type : List.of("fnc() -> int", "() -> int", "(). => int", "||. => int", "||. -> int",
                "Fnc<int, ()>", "Fnc<int, .()>", "Fnc<int, (||)>", "Fnc<int, ().>")) {
            assertEquals(tree("type F = @;", "() => int"), tree("type F = @;", type), type);
        }
    }

    @Test void returnFirstFormKeepsParameterAndResultApart() {
        String f = "type F = @;";
        assertNotEquals(tree(f, "(string) => int"), tree(f, "(int) => string"));
        assertEquals(tree(f, "(string) => int"), tree(f, "Fnc<int, (string)>"));
        assertEquals(tree(f, "((int) => string) => bool"), tree(f, "Fnc<bool, (Fnc<string, (int)>)>"));
        assertEquals(tree(f, "(int) => ((bool) => string)"), tree(f, "Fnc<Fnc<string, (bool)>, (int)>"));
        // Without a parenthesized list the older comma form is unchanged: the result comes last.
        assertEquals(tree(f, "(int) => string"), tree(f, "Fnc<int, string>"));
        assertEquals(tree(f, "(int, bool) => string"), tree(f, "Fnc<int, bool, string>"));
    }

    @Test void unionsInsidePipesKeepTheirArms() {
        assertEquals(tree("type F = @;", "(int | string, int) => bool"),
                tree("type F = @;", "|int | string, int|. => bool"));
    }

    @Test void aSlimArrowAfterALambdaResultStillStartsTheBody() throws Exception {
        assertEquals("42", run("""
                fnc swap((int, int) => (int, int) f): int { val (a, b) = f(1, 42); return a; }
                """ + prints("swap(|int a, int b| : (int, int) -> (b, a))")));
        assertEquals("42", run("""
                fnc next(int a): int { return a + 1; }
                pub fnc main(): void {
                  val make = |int a| : fnc(int) -> int -> next;
                  val f = make(0);
                  stdio.println(f(41));
                  return;
                }
                """));
    }

    @Test void aNamedFunctionResultNeedsAnUnambiguousSpelling() throws Exception {
        for (String type : SPELLINGS) {
            String source = "fnc pick(): " + type + " { return g; }";
            if (type.equals("(int, string) -> bool")) {
                // `: (A, B) -> body` declares a tuple result.
                assertThrows(IllegalArgumentException.class, () -> Parser.parse(source));
            } else {
                assertEquals(tree("fnc pick(): @ { return g; }", CANONICAL), tree("@", source), type);
            }
        }
    }

    @Test void aPipeDirectlyAfterACallAngleIsStillThePipelineOperator() throws Exception {
        String keep = ADD + "fnc keep<T>(T x): T { return x; }\n"
                + "pub fnc main(): void { val f = keep<@>(add); stdio.println(f(40, 2)); return; }";
        assertThrows(IllegalArgumentException.class,
                () -> Parser.parse(keep.replace("@", "|int, int|. => int")));
        assertEquals("42", run(keep.replace("@", " |int, int|. => int")));
        assertEquals("42", run(keep.replace("@", "(int, int) -> int")));
    }

    @Test void malformedTypesAreRejected() {
        for (String type : List.of("fnc(int) -> ", "|int|. int", "(int).. => int", "(int. => int",
                "|int|. -> ", "Fnc<int, (int,)>", "Fnc<int, (|int)>", "Fnc<int, (int|)>", "|int => int")) {
            assertThrows(IllegalArgumentException.class, () -> tree("type F = @;", type), type);
        }
    }

    @Test void aMismatchIsRejectedBeforeGuestCodeForEverySpelling() {
        for (String type : List.of("fnc(string) -> int", "(string) -> int", "|string|. => int", "Fnc<int, (string)>")) {
            var out = new ByteArrayOutputStream();
            try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                    .option("engine.WarnInterpreterOnly", "false").out(out).build()) {
                var error = assertThrows(PolyglotException.class, () -> context.eval(OresLanguage.ID,
                        "fnc name(int a): string { return \"x\"; }\n"
                                + "fnc apply(" + type + " f): int { return f(\"a\"); }\n"
                                + "pub fnc main(): void { stdio.println(\"ran\"); stdio.println(apply(name)); return; }"));
                assertTrue(error.getMessage().contains("argument 1 has type"), type + ": " + error.getMessage());
            }
            assertEquals("", out.toString(StandardCharsets.UTF_8), type);
        }
    }
}
