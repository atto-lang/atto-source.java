package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class AttoReturnOfTest {
    private static void check(String source) {
        TypeChecker.check(Parser.parseVersionedAtto(source, 2));
    }

    @Test
    void projectsNamedFunctionAndCallableAlias() {
        assertDoesNotThrow(() -> check("""
                fnc xyz(): int { return 42; }
                denote type X = ReturnOf<xyz>;
                denote type F = ((). -> int);
                denote type Y = ReturnOf<F>;
                pub fnc main(): int {
                    const X a = 21;
                    const Y b = 21;
                    return a + b;
                }
                """));
    }

    @Test
    void projectsInferredModuleLambdaWithoutInvokingIt() {
        assertDoesNotThrow(() -> check("""
                const v = -> "foo";
                denote type R = ReturnOf<v>;
                pub fnc main(): int {
                    val R result = v();
                    return 42;
                }
                """));
    }

    @Test
    void rejectsNoncallablesWrongArityAmbiguityAndCycles() {
        for (String source : new String[] {
                "const v = 42; denote type R = ReturnOf<v>;",
                "denote type R = ReturnOf<int>;",
                "denote type R = ReturnOf<int, bool>;",
                "denote type F = ((). -> ReturnOf<F>);",
                "fnc f(): int { return 42; } fnc f(int n): int { return n; } denote type R = ReturnOf<f>;",
                "fnc f(): int { return 42; } denote type R = ReturnOf<f()>;"
        }) {
            assertThrows(IllegalArgumentException.class, () -> check(source), source);
        }
    }

    // An unused alias proves only admission, not preservation of the carrier.
    // Use each projected type in both directions with a declared Task<int>
    // and require the payload-only assignment to fail.
    private static void assertTaskCarrierProjection() {
        String declarations = """
                denote type F = ((). -> Task<int>);
                denote type T = ReturnOf<F>;
                """;
        String control = """
                fnc forward(Task<int> value): Task<int> { return value; }
                fnc reverse(Task<int> value): Task<int> { return value; }
                pub fnc main(): int { return 42; }
                """;
        String projected = """
                fnc forward(T value): Task<int> { return value; }
                fnc reverse(Task<int> value): T { return value; }
                pub fnc main(): int { return 42; }
                """;
        assertDoesNotThrow(() -> check(control), "unprojected carrier control");
        assertDoesNotThrow(() -> check(declarations + projected),
                "ReturnOf must preserve Task<int> in both signature positions");
        assertThrows(IllegalArgumentException.class, () -> check("""
                pub fnc main(): int { val Task<int> wrong = 42; return 42; }
                """), "unprojected payload assignment control");
        assertThrows(IllegalArgumentException.class, () -> check(declarations + """
                pub fnc main(): int { val T wrong = 42; return 42; }
                """), "projected carrier must not accept its bare int payload");
    }

    @Test
    void projectedTypeCannotAcceptIncompatibleValue() {
        assertTaskCarrierProjection();
        // A static result projection must retain the Task carrier, rather than
        // accepting the awaited int payload as the carrier itself.
        assertThrows(IllegalArgumentException.class, () -> check("""
                denote type F = ((). -> Task<int>);
                denote type T = ReturnOf<F>;
                pub fnc main(): int { val T v = 42; return 42; }
                """));
        assertThrows(IllegalArgumentException.class, () -> check("""
                fnc xyz(): int { return 42; }
                denote type R = ReturnOf<xyz>;
                pub fnc main(): int { val R v = "wrong"; return 42; }
                """));
    }

    @Test
    void projectionDoesNotExecuteNamedCallableAndRetainsResult() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("atto-return-of-");
        java.nio.file.Path source = dir.resolve("main.atto");
        try {
            java.nio.file.Files.writeString(source, """
                    fnc must_not_run(): int {
                        stdio.println("unexpected invocation");
                        return 99;
                    }
                    denote type R = ReturnOf<must_not_run>;
                    denote type F = ((). -> Task<int>);
                    denote type T = ReturnOf<F>;
                    pub fnc main(): int {
                        const R answer = 42;
                        return answer;
                    }
                    """);
            dev.oreslang.runtime.LinkedProgramRunner.validate(source, java.util.Map.of());
            var stdout = new java.io.ByteArrayOutputStream();
            var stderr = new java.io.ByteArrayOutputStream();
            var result = dev.oreslang.runtime.LinkedProgramRunner.runWithExitStatus(
                    source, dev.oreslang.runtime.IsolatePolicy.developer(),
                    dev.oreslang.runtime.ExecutionProfile.serverJit(), stdout, stderr);
            assertEquals(42, result.exitStatus());
            assertEquals("", stdout.toString(java.nio.charset.StandardCharsets.UTF_8));
            assertEquals("", stderr.toString(java.nio.charset.StandardCharsets.UTF_8));
        } finally {
            java.nio.file.Files.deleteIfExists(source);
            java.nio.file.Files.deleteIfExists(dir);
        }
    }

    @Test
    void sharedDirectCallableFixturesPreserveParameterOrderAndGrouping() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("atto-callable-shared-");
        java.nio.file.Path source = dir.resolve("main.atto");
        try {
            record Case(String body, int expected) {}
            for (Case fixture : new Case[] {
                    new Case("const f = |int x| -> (x) + 1; return f(41);", 42),
                    new Case("const f = |int x| -> (x) * 2; return f(21);", 42),
                    new Case("const f = |int x, int y| -> <int> x * 10 + y; return f(4, 2);", 42),
                    new Case("val f = -> 42 - 42; return f();", 0),
                    new Case("val f = -> 20 - 3; return f();", 17),
                    new Case("val f = -> 3 + 2 * 13; return f();", 29),
                    new Case("val f = -> (3 + 2) * 13; return f();", 65),
                    new Case("val f = -> -(-19); return f();", 19),
                    new Case("val f = -> 100 - (70 - 1); return f();", 31),
                    new Case("val f = -> 9223372036854775807 - 9223372036854775796; return f();", 11),
                    new Case("val f = |int x, int y| -> x + y; return f(40,2);", 42),
                    new Case("val f = |int x, int y| -> x - y; return f(20,3);", 17),
                    new Case("val f = |int x, int y| -> y - x; return f(3,20);", 17),
                    new Case("val f = |int x, int y| -> x * y; return f(7,6);", 42),
                    new Case("val f = |int x, int y| -> x * y; return f((-9223372036854775807-1),0);", 0),
                    new Case("val f = |int a, int b, int c, int d, int e, int k, int g, int h| -> g-h; return f(1,2,3,4,5,6,9223372036854775807,9223372036854775796);", 11),
                    new Case("val f = |int x| -> x; return f(40+2);", 42),
                    new Case("val f = |int x, int y| -> x-y; return f(3*7,1+3);", 17),
                    new Case("val f = |int x, int y| -> y-x; return f(1+3,3*7);", 17),
                    new Case("val f = |int x, int y| -> x-y; return f((3+2)*13,2*17);", 31),
                    new Case("val f = |int x, int y| -> x*y; return f(-9223372036854775807-1,0);", 0),
                    new Case("val f = |int x| -> -x; return f(-(10+9));", 19),
                    new Case("const int offset = 10; val f = |int x| -> x+offset; return f(32);", 42),
                    new Case("const int a = 20; const int b = 3; val f = |int x| -> b-a+x; return f(34);", 17),
                    new Case("const int offset = 10; val f = |int x| -> offset+x+offset; return f(22);", 42),
                    new Case("const int a = 10; const int b = a+2; val f = |int x| -> b+x; return f(30);", 42),
                    new Case("const int offset = 10; val f = |int x| -> x+offset; return f(4*8);", 42),
                    new Case("const int ignored = 99; const int offset = 10; val f = |int x| -> x+offset; return f(32);", 42),
                    new Case("const int x = 99; val f = |int x| -> x+1; return f(41);", 42),
                    new Case("const int offset = 9223372036854775807; val f = |int x| -> offset-x; return f(9223372036854775796);", 11),
                    new Case("const int offset = 10; val f = |int x| -> x+offset; return f(1)+f(21);", 42),
                    new Case("const int a = 20; const int b = 3; val f = |int x| -> b-a+x; return f(34)-f(17);", 17),
                    new Case("const int offset = 3; val f = |int x,int y| -> x-y+offset; return f(3*7,1+3)+f(20,1);", 42),
                    new Case("val f = |int x| -> x*2; return f(10)+f(11);", 42)
            }) {
                String body = fixture.body();
                java.nio.file.Files.writeString(source, "pub fnc main(): int { " + body + " }");
                dev.oreslang.runtime.LinkedProgramRunner.validate(source, java.util.Map.of());
                var stdout = new java.io.ByteArrayOutputStream();
                var stderr = new java.io.ByteArrayOutputStream();
                var result = dev.oreslang.runtime.LinkedProgramRunner.runWithExitStatus(
                        source, dev.oreslang.runtime.IsolatePolicy.developer(),
                        dev.oreslang.runtime.ExecutionProfile.serverJit(), stdout, stderr);
                assertEquals(fixture.expected(), result.exitStatus(), body);
                assertEquals("", stdout.toString(java.nio.charset.StandardCharsets.UTF_8), body);
                assertEquals("", stderr.toString(java.nio.charset.StandardCharsets.UTF_8), body);
            }
        } finally {
            java.nio.file.Files.deleteIfExists(source);
            java.nio.file.Files.deleteIfExists(dir);
        }
    }
}
