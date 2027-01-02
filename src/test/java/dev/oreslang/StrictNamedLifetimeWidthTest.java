package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.PermissionCheckMode;
import dev.oreslang.runtime.RuntimePermissions;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class StrictNamedLifetimeWidthTest {
    @TempDir Path directory;
    private static final String SELECTOR = """
            define class Item as pub val int value; end
            fnc pick<lt! a>(bool first, Borrow<Item, lt=a> left, Borrow<Item, lt=a> right) -> Borrow<Item, lt=a> {
              if first do return left; fi
              return right;
            }
            """;

    @Test void exactFieldAndNamedSelectionWidthsSurviveInferredBindings() throws Exception {
        String source = SELECTOR + """
                pub fnc main() -> int {
                  val x = new Item(17);
                  val y = new Item(25);
                  val a = pick(true, x, y).value;
                  val b = pick(false, x, y).value;
                  if a neq x.value || b neq y.value do return 1; fi
                  return a + b;
                }
                """;
        runFor42(source);
    }

    @Test void lexicalEffectsPrecedeFormalPlacement() throws Exception {
        runFor42("""
                define class Counter as pub let int value = 0; end
                fnc step(mut Counter counter, int digit): int {
                    set counter.value <- counter.value * 10 + digit;
                    return counter.value;
                }
                fnc combine(int first, int second): int { return first * 2 + second; }
                pub fnc main(): int {
                    val c = new Counter();
                    return combine(second: step(borrow! c, 2), first = step(borrow! c, 0));
                }
                """);
    }

    @Test void lexicalLoansRemainLiveUntilAllOperandsAreEvaluated() {
        String source = """
                define class Box as pub let int value = 21; end
                fnc inspect(rebind Box first, Box second): int { return first.value + second.value; }
                pub fnc main(): int {
                    val x = new Box();
                    return inspect(second: x, first: take! x);
                }
                """;
        rejects(source, "E_BORROW");
        rejects(source.replace("rebind Box first, Box second", "Box first, rebind Box second")
                .replace("second: x, first: take! x", "second: take! x, first: x"), "E_MOVED");
    }

    @Test void malformedLifetimeSyntaxIsDistinctFromUnprovenStorage() {
        rejects(SELECTOR.replace("lt=a", "a"), "E_SYNTAX");
        rejects(SELECTOR.replace("lt! a", "'a"), "E_SYNTAX");
        rejects(SELECTOR.replace("-> Borrow<Item, lt=a>", "-> Borrow<Item, lt=static>"), "E_LIFETIME");
    }

    private static void rejects(String source, String code) {
        var error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
        assertTrue(error.getMessage().contains(code), error::getMessage);
    }

    private void runFor42(String source) throws Exception {
        Path path = directory.resolve("main.atto");
        Files.writeString(path, source);
        var policy = IsolatePolicy.developer();
        var err = new ByteArrayOutputStream();
        assertEquals(42, LinkedProgramRunner.runStrictStandaloneAtto(path, policy,
                RuntimePermissions.fromCapabilities(policy.capabilities()), PermissionCheckMode.COMPILE,
                ExecutionProfile.serverJit(), Set.of(), Map.of(), null,
                new ByteArrayOutputStream(), err).exitStatus(), err.toString());
    }

    @Test void exactFieldWitnessPreservesDeclaredWidthsWithoutWidening() {
        String source = """
                define class Sized as pub val i32 value; end
                pub fnc same(i32 x, i64 other) -> bool {
                  val box = new Sized(x);
                  val actual = box.value;
                  return actual eq other;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto(source.replace("i64 other", "i32 other")));
        var error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
        assertTrue(error.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"), error::getMessage);
    }

    @Test void unresolvedNominalProducerDoesNotAcquireAnExactWidth() {
        String source = """
                define class Sized as pub val i32 value; end
                fnc make(i32 x) -> Sized { return new Sized(x); }
                pub fnc same(i32 x) -> bool {
                  val box = make(x);
                  return box.value eq x;
                }
                """;
        var error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
        assertTrue(error.getMessage().contains("ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH"), error::getMessage);
    }

    @Test void namedSelectorCannotLaunderMismatchedPrimitiveWidth() {
        String source = SELECTOR + """
                pub fnc compare(i32 expected) -> bool {
                  val x = new Item(17);
                  val y = new Item(25);
                  return pick(true, x, y).value eq expected;
                }
                """;
        var error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
        assertTrue(error.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"), error::getMessage);
    }
}
