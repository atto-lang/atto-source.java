package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Scalar local v2 conformance: type-first local == explicit const.
 * Runtime initialization is allowed without changing binding immutability.
 * Historical v1 fixtures are retained byte-for-byte; their v2 admission differs.
 */
final class AttoImplicitConstScalarGuestTest {
    @TempDir Path temp;

    private static final String HELPER = """
            fnc runtime_value(): int { return 42; }
            """;

    private static void valid(String body) {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(
                HELPER + "pub fnc main(): int { " + body + " }")));
    }

    private static void rejected(String body, String diagnostic) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(
                        HELPER + "pub fnc main(): int { " + body + " }")));
        assertTrue(error.getMessage().contains(diagnostic), error.getMessage());
    }

    @Test void typeRightConstAndExplicitMutQualifiers() {
        valid("int shorthand = 10; const explicit_right: int = 20; const int explicit_left = 12;"
                + " return shorthand + explicit_right + explicit_left;");
        rejected("const value: int = 9223372036854775807 + 1; return value;", "E_CONST_OVERFLOW");
        valid("const value: int = runtime_value(); return value;");
        rejected("mut int value = 10; return value;", "E_MUT_QUALIFIER");
        valid("const mut int value = 10; return value;");
    }

    @Test void runtimeValKeepsMainReferentSemantics() {
        // Decision 1 (spec #49) changes only type-first/typed scalar const.
        // `val` stays the runtime fixed binding of docs/LANGUAGE.md: it keeps
        // its referent-mutation permission, so `val mut` stays a duplicate.
        var parsed = Parser.parse(HELPER + "pub fnc main(): int { val int runtime = runtime_value();"
                + " return runtime; }");
        var function = parsed.modules().stream()
                .flatMap(module -> module.declarations().stream())
                .filter(declaration -> declaration instanceof dev.oreslang.ast.Ast.FunctionDecl fn
                        && fn.name().equals("main"))
                .map(declaration -> (dev.oreslang.ast.Ast.FunctionDecl) declaration)
                .findFirst().orElseThrow();
        var binding = (dev.oreslang.ast.Ast.BindingStmt) function.body().get(0);
        assertEquals(dev.oreslang.ast.Ast.BindingKind.VAL, binding.kind());
        assertTrue(binding.mutableReferent(), "val keeps its referent permission");
        valid("val int runtime = runtime_value(); return runtime;");
        valid("val runtime = runtime_value(); return runtime;");
        // Owner ruling 2026-11-20: `val mut` is redundant (warning), not an error.
        assertDoesNotThrow(() -> Parser.parse(
                "pub fnc main(): int { val mut int x = 1; return x; }"));
    }

    @Test void bothSpellingRequirePureAndCheckedConstantEvaluation() {
        valid("int base = 40; const int offset = 2; return base + offset;");
        valid("const int base = 40; int offset = 2; return base + offset;");
        valid("const int base = 40; const int offset = base + 2; return offset;");
        valid("bool yes = true; const bool still_yes = yes; return 42;");
        valid("string greeting = \"hello\"; const string same = greeting; return 42;");
    }

    @Test void runtimeInitializerAllowedForFixedScalarBindings() {
        valid("val int base = runtime_value(); let int offset = 0; "
                + "set offset <- base - 40; return 40 + offset;");
        valid("int x = runtime_value(); return x;");
        valid("const int x = runtime_value(); return x;");
        valid("bool x = runtime_value() == 42; return 42;");
    }

    @Test void typedAndUntypedConstAcceptCheckedRuntimeValues() {
        // Folding is optional for local fixed bindings. Identity casts are
        // not conversions, and the existing type checker remains authoritative.
        valid("const base = 40; int answer = base + 2; return answer;");
        valid("const base = (true ? 40 : 0) as int; const int answer = base + 2; return answer;");
        valid("const yes = true; bool same = yes as bool; return 42;");
        valid("const runtime = runtime_value(); return runtime;");
        valid("const runtime = runtime_value(); int copy = runtime; return copy;");
        valid("val runtime = runtime_value(); const int copy = runtime as int; return copy;");
        rejected("const int x = true; return x;", "initializer");
    }

    @Test void checkedOverflowAndFixedMutableBinding() {
        rejected("int x = 9223372036854775807 + 1; return 42;", "E_CONST_OVERFLOW");
        rejected("const int x = 9223372036854775807 + 1; return 42;", "E_CONST_OVERFLOW");
        valid("const mut int x = 42; return x;");
        valid("const mut int x = runtime_value(); return x;");
        rejected("const mut int x = 42; set x <- 43; return x;", "E_IMMUTABLE_REBIND");
        rejected("val int x = 42; set x <- 43; return x;", "E_IMMUTABLE_REBIND");
    }

    @Test void immutableBindingCannotBeReassigned() {
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(
                "pub fnc main(): int { int x = 40; set x <- 42; return x; }")));
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(
                "pub fnc main(): int { const int x = 40; set x <- 42; return x; }")));
    }

    @Test void exactSharedSourcesHaveIdenticalCompilerBehavior() throws Exception {
        // Preserve historical corpus bytes. The runtime-const cases and scalar
        // const-mut now belong to the positive v2 group.
        for (String name : new String[] {
                "literal-equivalence", "const-arithmetic", "bool-local", "runtime-val-let", "const-reference",
                "implicit-nonconst", "explicit-nonconst", "const-mut-scalar"
        }) {
            Path fixture = Path.of("contracts/implicit-const-scalar-v1/" + name + ".atto");
            assertTrue(Files.isRegularFile(fixture), name);
            var compiled = LinkedProgramRunner.validate(fixture);
            assertNotNull(compiled);
            var result = LinkedProgramRunner.runWithExitStatus(
                    fixture, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                    new ByteArrayOutputStream(), new ByteArrayOutputStream());
            assertEquals(42, result.exitStatus(), name);
        }
        for (String name : new String[] {
                "const-overflow", "implicit-rebind", "explicit-rebind"
        }) {
            Path fixture = Path.of("contracts/implicit-const-scalar-v1/" + name + ".atto");
            assertTrue(Files.isRegularFile(fixture), name);
            RuntimeException error = assertThrows(RuntimeException.class,
                    () -> LinkedProgramRunner.validate(fixture), name);
            String expected = switch (name) {
                case "const-overflow" -> "E_CONST_OVERFLOW";
                case "implicit-rebind", "explicit-rebind" -> "E_IMMUTABLE_REBIND";
                default -> throw new AssertionError("unrecognized fixture");
            };
            assertTrue(error.getMessage().contains(expected),
                    name + ": unexpected diagnostic: " + error.getMessage());
        }
    }

    @Test void exponentialConstantStringExpansionCannotExhaustCompilerMemory() {
        var source = new StringBuilder("pub fnc main(): int { string s0 = \"x\"; ");
        for (int i = 1; i <= 21; i++) {
            source.append("string s").append(i).append(" = s")
                    .append(i - 1).append(" + s").append(i - 1).append("; ");
        }
        source.append("return 42; }");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(source.toString())));
        assertTrue(error.getMessage().contains("E_CONST_EVAL_BUDGET"),
                "exponential expansion must stop at a deterministic budget: " + error.getMessage());
    }

    @Test void realAttoSourceRunsThroughLinkedJavaGuest() throws Exception {
        Path entry = temp.resolve("implicit-const.atto");
        Files.writeString(entry, """
                pub fnc main(): int {
                  int base = 40;
                  const int offset = 2;
                  return base + offset;
                }
                """);
        var result = LinkedProgramRunner.runWithExitStatus(
                entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                new ByteArrayOutputStream(), new ByteArrayOutputStream());
        assertEquals(42, result.exitStatus());
    }
}
