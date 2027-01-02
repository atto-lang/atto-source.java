package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** atto-spec language/ready-or-future-v1.md: await on an ordinary value gives that value. */
final class AwaitReadyValueTest {
    private static final String DECLARATIONS = """
            define class Box as
              pub let int value = 42;
            end
            define enum Color as
              Red,
              Blue
            end
            define pub trait HasFuture<T> as
              get_future(): Future<T>;
            end
            define trait Shape as
              sides(): int;
            end
            fnc later(): Future<int> { return task { return 7; }; }
            define class Square as
              implements HasFuture<int>, Shape as
              pub val Future<int> pending;
              pub get_future(): Future<int> { return share! self.pending; }
              pub sides(): int { return 42; }
            end
            """;

    @TempDir Path directory;

    private String run(String source) throws Exception {
        Path file = directory.resolve("main.atto");
        Files.writeString(file, source);
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        assertEquals(42, LinkedProgramRunner.runWithExitStatus(file, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, err).exitStatus(), source + err);
        return out.toString(StandardCharsets.UTF_8);
    }

    private static String refusal(String source) {
        return assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(DECLARATIONS + source), source).getMessage();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if await true; do return 42; fi return 0;",
            "val string s = await \"abc\"; if s eq \"abc\"; do return 42; fi return 0;",
            "val float f = await 1.5; if f eq 1.5; do return 42; fi return 0;",
            "val n = 41; return (await n) + 1;",
            "val box = new Box(); val same = await box; return same.value;",
            "val Option<int> o = await Some(42); return o.unwrap();",
            "val Array<int> a = await [40, 2]; return a[0] + a[1];",
            "val color = await Color.Blue; if color eq Color.Blue; do return 42; fi return 0;",
            "val int|string a = 42; val int|string b = await a; return 42;",
            "val f = |int x| -> x + 1; val g = await f; return g(41);",
            "val string s = \"abc\" |> await; if s eq \"abc\"; do return 42; fi return 0;",
    })
    void givesTheValueBack(String body) throws Exception {
        run(DECLARATIONS + "pub susp fnc main(): int { " + body + " }");
    }

    @Test
    void evaluatesTheOperandOnce() throws Exception {
        assertEquals("x", run("""
                fnc noisy(): string { stdio.stdout.write("x"); return "abc"; }
                pub susp fnc main(): int {
                  val s = await noisy();
                  if s eq "abc"; do return 42; fi
                  return 0;
                }
                """));
    }

    @Test
    void unwrapsOneFutureLayerAndNoResult() throws Exception {
        run(DECLARATIONS + """
                fnc risky(): Result<int, string> { return Ok(42); }
                pub susp fnc main(): int {
                  val Result<int, string> r = await risky();
                  val seven = await later();
                  return r.unwrap() + seven - await 7;
                }
                """);
    }

    /** The static type decides: a Shape is a plain value even when its class has a Future. */
    @Test
    void aHiddenFutureIsNotAwaited() throws Exception {
        run(DECLARATIONS + """
                pub susp fnc main(): int {
                  val Shape shape = new Square(later());
                  val Shape same = await shape;
                  return same.sides();
                }
                """);
        run(DECLARATIONS + """
                pub susp fnc main(): int {
                  val int seven = await new Square(later());
                  return seven * 6;
                }
                """);
    }

    @Test
    void ownershipRulesStay() {
        String message = refusal("""
                pub susp fnc main(): int {
                  val box = new Box();
                  val moved = await box;
                  return box.value + moved.value;
                }
                """);
        assertTrue(message.contains("box") && message.toLowerCase().contains("move"), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "fnc nothing(): void { return; }\npub susp fnc main(): int { val n = nothing(); await n; return 0; }",
            "pub susp fnc main(): int { val Any a = 42; val Any b = await a; return 0; }",
            "pub susp fnc main(): int { val int|Future<int> a = later(); val b = await a; return 0; }",
            "pub susp fnc main(): int { return 42 |> std.await; }",
    })
    void otherOperandsAreRefused(String source) {
        String message = refusal(source);
        assertTrue(message.contains("E_AWAIT_TYPE") || message.contains("std.await requires"), message);
    }

    @Test
    void anUnmarkedCallableStillCannotAwait() {
        String message = refusal("pub fnc main(): int { val s = await \"abc\"; return 0; }");
        assertTrue(message.contains("E_SUSP_REQUIRED"), message);
    }

    @Test
    void aTypeThatMayHoldAFutureIsExplained() {
        String message = refusal(
                "pub susp fnc main(): int { val Any a = 42; val Any b = await a; return 0; }");
        assertTrue(message.contains("E_AWAIT_TYPE"), message);
        assertTrue(message.contains("ordinary non-void value"), message);
    }

    @Test
    void theFactFollowsARewrittenAwait() {
        var source = new Ast.AwaitExpr(new Ast.NameExpr("x"));
        var target = new Ast.AwaitExpr(new Ast.NameExpr("x"));
        Ast.copyCheckedMetadata(source, target);
        assertEquals(false, Ast.CheckedReadyAwait.contains(target));
        Ast.CheckedReadyAwait.record(source);
        assertEquals(false, Ast.CheckedReadyAwait.contains(target));
        Ast.copyCheckedMetadata(source, target);
        assertEquals(true, Ast.CheckedReadyAwait.contains(target));
        assertDoesNotThrow(() -> Ast.copyCheckedMetadata(source, new Ast.NameExpr("x")));
    }
}
