package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** Semantic forward-port of #521, #734 and #905; inferred output type syntax. */
final class SumComposition521GuestTest {
    @Test
    void optionIdentityAndAssociativity() throws Exception {
        String program = """
                fnc plus_three(int x): Option<int> { return Some(x + 3); }
                fnc twice(int x): Option<int> { return Some(x * 2); }
                fnc composed(int x): Option<int> {
                  val Option<int> intermediate = plus_three(x);
                  return intermediate.and_then(twice);
                }
                pub fnc main(): void {
                  val Option<int> m = Some(2);
                  val Option<int> n = Some(2);
                  val Option<int> p = Some(2);
                  val Option<int> left = Some(2).and_then(|int x| -> Some(x + 3));
                  val Option<int> right = m.and_then(|int x| -> Some(x));
                  val Option<int> assoc1 = n.and_then(plus_three).and_then(twice);
                  val Option<int> assoc2 = p.and_then(composed);
                  stdio.stdout.write(left.unwrap());
                  stdio.stdout.write(":");
                  stdio.stdout.write(right.unwrap());
                  stdio.stdout.write(":");
                  stdio.stdout.write(assoc1.unwrap());
                  stdio.stdout.write(":");
                  stdio.stdout.write(assoc2.unwrap());
                  return;
                }
                """;
        assertEquals("5:2:10:10", run(program));
    }

    @Test
    void activeCallbacksRunOnceInactiveCallbacksNeverRun() throws Exception {
        String program = """
                fnc active_some(int x): int { stdio.stdout.write("some:"); return x + 1; }
                fnc inactive_none(int x): Option<int> { stdio.stdout.write("BAD-NONE:"); return Some(x); }
                fnc inactive_ok(String e): String { stdio.stdout.write("BAD-OK:"); return e; }
                fnc inactive_err(int x): int { stdio.stdout.write("BAD-ERR:"); return x; }
                fnc active_err(String e): String { stdio.stdout.write("err"); return e; }
                pub fnc main(): void {
                  val Option<int> yes = Some(1);
                  val Option<int> no = None;
                  val Result<int, String> good = Ok(2);
                  val Result<int, String> bad = Err("bad");
                  val Result<int, String> other_bad = Err("bad");
                  yes.map(active_some);
                  no.and_then(inactive_none);
                  val Result<int, String> kept_ok = good.map_err(inactive_ok);
                  val Result<int, String> kept_err = bad.map(inactive_err);
                  val Result<int, String> mapped_err = other_bad.map_err(active_err);
                  return;
                }
                """;
        assertEquals("some:err", run(program));
    }

    @Test
    void tailCallCallbacksResolveValueBeforeWrapping() throws Exception {
        String program = """
                fnc add_one(int value): int { return value + 1; }
                fnc wrap(int value): Result<int, String> { return Ok(value + 2); }
                pub fnc main(): void {
                  val Option<int> some = Some(4);
                  val Option<int> mapped = some.map(|int x| -> add_one(x));
                  val Result<int, String> good = Ok(6);
                  val Result<int, String> bound = good.and_then(|int x| -> wrap(x));
                  stdio.stdout.write(mapped.unwrap());
                  stdio.stdout.write(":");
                  stdio.stdout.write(bound.unwrap());
                  return;
                }
                """;
        assertEquals("5:8", run(program));
    }

    @Test
    void obsoleteExplicitTypeArgumentsAndWrongFamilyReject() {
        reject("fnc f(Option<int> x): void { x.map<int>(|int n| -> n); return; }",
                "does not accept call-site type arguments");
        reject("fnc f(Option<int> x): void { x.and_then(|int n| -> n); return; }",
                "Option.and_then callback must return Option");
        reject("fnc f(Result<int, String> x): void { x.and_then(|int n| -> Some(n)); return; }",
                "Result.and_then callback must return Result");
        reject("fnc f(Option<int> x): void { x.map(|int n| -> { return n; }); return; }",
                "block lambda result cannot be inferred safely");
    }

    @Test
    void resultIdentityAssociativityAndErrorPreservation() throws Exception {
        String program = """
                fnc plus_three(int x): Result<int, String> { return Ok(x + 3); }
                fnc twice(int x): Result<int, String> { return Ok(x * 2); }
                fnc composed(int x): Result<int, String> {
                  val Result<int, String> intermediate = plus_three(x);
                  return intermediate.and_then(twice);
                }
                fnc inactive(int x): Result<int, String> { stdio.stdout.write("BAD:"); return Ok(x); }
                fnc observe_error(String e): String { stdio.stdout.write(":"); stdio.stdout.write(e); return e; }
                pub fnc main(): void {
                  val Result<int, String> m = Ok(2);
                  val Result<int, String> n = Ok(2);
                  val Result<int, String> p = Ok(2);
                  val Result<int, String> q = Ok(2);
                  val Result<int, String> failure = Err("original");
                  val Result<int, String> left = m.and_then(|int x| -> Ok(x + 3));
                  val Result<int, String> right = n.and_then(|int x| -> Ok(x));
                  val Result<int, String> assoc1 = p.and_then(plus_three).and_then(twice);
                  val Result<int, String> assoc2 = q.and_then(composed);
                  val Result<int, String> unchanged = failure.and_then(inactive);
                  stdio.stdout.write(left.unwrap());
                  stdio.stdout.write(":");
                  stdio.stdout.write(right.unwrap());
                  stdio.stdout.write(":");
                  stdio.stdout.write(assoc1.unwrap());
                  stdio.stdout.write(":");
                  stdio.stdout.write(assoc2.unwrap());
                  val Result<int, String> observed = unchanged.map_err(observe_error);
                  return;
                }
                """;
        assertEquals("5:2:10:10:original", run(program));
    }

    @Test
    void callbackOrderAndFirstStageShortCircuit() throws Exception {
        String program = """
                fnc stop_option(int x): Option<int> {
                  stdio.stdout.write("first:");
                  val Option<int> absent = None;
                  return absent;
                }
                fnc inactive_option(int x): Option<int> { stdio.stdout.write("BAD-NONE:"); return Some(x); }
                fnc stop_result(int x): Result<int, String> {
                  stdio.stdout.write("second:");
                  val Result<int, String> failure = Err("stop");
                  return failure;
                }
                fnc inactive_result(int x): Result<int, String> { stdio.stdout.write("BAD-ERR:"); return Ok(x); }
                fnc observe_error(String e): String { stdio.stdout.write(e); return e; }
                pub fnc main(): void {
                  val Option<int> some = Some(3);
                  val Option<int> stopped = some.and_then(stop_option).and_then(inactive_option);
                  val Result<int, String> good = Ok(4);
                  val Result<int, String> failed = good.and_then(stop_result).and_then(inactive_result);
                  val Result<int, String> observed = failed.map_err(observe_error);
                  return;
                }
                """;
        assertEquals("first:second:stop", run(program));
    }

    private static void reject(String program, String expected) {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(program));
        assertTrue(failure.getMessage().contains(expected), failure::getMessage);
    }

    private static String run(String program) throws Exception {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(program));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, program, "sum-composition-521.ores")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
