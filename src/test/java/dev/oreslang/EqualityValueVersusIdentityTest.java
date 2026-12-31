package dev.oreslang;

import dev.oreslang.compiler.BuildOptions;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The language rule of 2026-12-31: {@code eq} compares values, {@code ==}
 * compares identity where a type has one and values everywhere else.
 */
final class EqualityValueVersusIdentityTest {
    private static final String TYPES = """
            pub define class Point as
              pub val int x;
              pub val int y;
              pub constructor(int x, int y) { self.x = x; self.y = y; }
            end

            pub define class Line as
              pub val Point start;
              pub val String name;
              pub constructor(Point start, String name) { self.start = start; self.name = name; }
            end

            pub define class Pixel as
              pub val int x;
              pub val int y;
              pub constructor(int x, int y) { self.x = x; self.y = y; }
            end

            """;

    @Test
    void classInstancesCompareFieldsWithEqAndTheObjectWithDoubleEquals() throws Exception {
        assertEquals(List.of(
                "true", "false", "false", "true",
                "false", "true",
                "true", "true", "false", "false"), run(TYPES + """
                fnc same(borrow Point left, borrow Point right): bool { return left == right; }
                fnc equal(borrow Point left, borrow Point right): bool { return left eq right; }

                pub fnc main(): void {
                  val Point a = new Point(1, 2);
                  val Point b = new Point(1, 2);
                  val Point c = new Point(1, 3);
                  stdio.println(a eq b);
                  stdio.println(a neq b);
                  stdio.println(a == b);
                  stdio.println(a != b);
                  stdio.println(a eq c);
                  stdio.println(a neq c);
                  stdio.println(equal(a, a));
                  stdio.println(same(a, a));
                  stdio.println(same(a, b));
                  stdio.println(a != a);
                  return;
                }
                """));
    }

    @Test
    void eqComparesEveryLevelOfNestedInstances() throws Exception {
        assertEquals(List.of("true", "false", "false", "false"), run(TYPES + """
                pub fnc main(): void {
                  val Line a = new Line(new Point(1, 2), "edge");
                  val Line b = new Line(new Point(1, 2), "edge");
                  val Line moved = new Line(new Point(1, 9), "edge");
                  val Line renamed = new Line(new Point(1, 2), "side");
                  stdio.println(a eq b);
                  stdio.println(a == b);
                  stdio.println(a eq moved);
                  stdio.println(a eq renamed);
                  return;
                }
                """));
    }

    @Test
    void bothOperatorsAgreeOnTypesWithoutIdentity() throws Exception {
        assertEquals(List.of(
                "true", "true", "true", "true", "true", "true",
                "false", "true", "true", "true"), run("""
                fnc join(String left, String right): String { return left + right; }

                pub fnc main(): void {
                  val int n = 7;
                  val int m = 3 + 4;
                  stdio.println(n == m);
                  stdio.println((n != m) eq (n neq m));
                  stdio.println((1 < 2) == true);
                  stdio.println(join("ab", "c") == join("a", "bc"));
                  stdio.println(join("ab", "c") eq join("a", "bc"));
                  stdio.println(tuple(1, "a") == tuple(1, "a"));
                  val float nan = 0.0 / 0.0;
                  stdio.println(nan == nan);
                  stdio.println(nan != nan);
                  stdio.println(0.0 == -0.0);
                  stdio.println(Some(1) == Some(1));
                  return;
                }
                """));
    }

    @Test
    void arraysHaveIdentity() throws Exception {
        assertEquals(List.of("true", "false", "true", "true"), run("""
                pub fnc main(): void {
                  val a = arr[1, 2];
                  val b = arr[1, 2];
                  val same = rt borrow a;
                  stdio.println(a eq b);
                  stdio.println(a == b);
                  stdio.println(a != b);
                  stdio.println(a == same);
                  return;
                }
                """));
    }

    @Test
    void doubleEqualsOnAnUnboundedGenericNamesEq() {
        for (String operator : List.of("==", "!=")) {
            var error = assertThrows(IllegalArgumentException.class,
                    () -> TypeChecker.check(Parser.parse("""
                            fnc same<T>(borrow T left, borrow T right): bool { return left %s right; }
                            """.formatted(operator))));
            assertTrue(error.getMessage().contains("E_GENERIC_IDENTITY"), error::getMessage);
            assertTrue(error.getMessage().contains(operator.equals("==") ? "'eq'" : "'neq'"), error::getMessage);
        }
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                fnc same<T>(borrow T left, borrow T right): bool { return left eq right; }
                """)));
    }

    @Test
    void strictProfileAcceptsIdentityOnClassInstances() {
        String source = TYPES + """
                pub fnc main(): bool {
                  val Point a = new Point(1, 2);
                  val Point b = new Point(1, 2);
                  return a != b && a eq b && a.x == b.x;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.compileForBuildStrictAtto(source, BuildOptions.executable()));
    }

    private static List<String> run(String program) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, program, "equality.atto")
                .mimeType(OresLanguage.MIME_TYPE)
                .build();
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(output).build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8).lines().filter(line -> !line.isBlank()).toList();
    }
}
