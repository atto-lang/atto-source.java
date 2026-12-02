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
                pub fnc main(): void {
                  val Option<int> m = Some(2);
                  val Option<int> left = Some(2).and_then(|int x| -> { return Some(x + 3); });
                  val Option<int> right = m.and_then(|int x| -> { return Some(x); });
                  val Option<int> assoc1 = m.and_then(|int x| -> { return Some(x + 3); })
                     .and_then(|int x| -> { return Some(x * 2); });
                  val Option<int> assoc2 = m.and_then(|int x| -> {
                     return Some(x + 3).and_then(|int y| -> { return Some(y * 2); });
                  });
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
                pub fnc main(): void {
                  val Option<int> yes = Some(1);
                  val Option<int> no = None;
                  val Result<int, String> good = Ok(2);
                  val Result<int, String> bad = Err("bad");
                  yes.map(|int x| -> { stdio.stdout.write("some:"); return x + 1; });
                  no.and_then(|int x| -> { stdio.stdout.write("BAD-NONE:"); return Some(x); });
                  good.map_err(|String e| -> { stdio.stdout.write("BAD-OK:"); return e; });
                  bad.map(|int x| -> { stdio.stdout.write("BAD-ERR:"); return x; });
                  bad.map_err(|String e| -> { stdio.stdout.write("err"); return e; });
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
                  val Option<int> mapped = some.map(|int x| -> { return add_one(x); });
                  val Result<int, String> good = Ok(6);
                  val Result<int, String> bound = good.and_then(|int x| -> { return wrap(x); });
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
        reject("fnc f(Option<int> x): void { x.map<int>(|int n| -> { return n; }); return; }",
                "does not accept call-site type arguments");
        reject("fnc f(Option<int> x): void { x.and_then(|int n| -> { return n; }); return; }",
                "Option.and_then callback must return Option");
        reject("fnc f(Result<int, String> x): void { x.and_then(|int n| -> { return Some(n); }); return; }",
                "Result.and_then callback must return Result");
    }

    @Test
    void resultIdentityAssociativityAndErrorPreservation() throws Exception {
        String program = """
                pub fnc main(): void {
                  val Result<int, String> m = Ok(2);
                  val Result<int, String> failure = Err("original");
                  val Result<int, String> left = m.and_then(|int x| -> { return Ok(x + 3); });
                  val Result<int, String> right = m.and_then(|int x| -> { return Ok(x); });
                  val Result<int, String> assoc1 = m.and_then(|int x| -> { return Ok(x + 3); })
                     .and_then(|int x| -> { return Ok(x * 2); });
                  val Result<int, String> assoc2 = m.and_then(|int x| -> {
                     val Result<int, String> intermediate = Ok(x + 3);
                     return intermediate.and_then(|int y| -> { return Ok(y * 2); });
                  });
                  val Result<int, String> unchanged = failure.and_then(|int x| -> {
                     stdio.stdout.write("BAD:");
                     return Ok(x);
                  });
                  stdio.stdout.write(left.unwrap());
                  stdio.stdout.write(":");
                  stdio.stdout.write(right.unwrap());
                  stdio.stdout.write(":");
                  stdio.stdout.write(assoc1.unwrap());
                  stdio.stdout.write(":");
                  stdio.stdout.write(assoc2.unwrap());
                  unchanged.map_err(|String e| -> {
                     stdio.stdout.write(":");
                     stdio.stdout.write(e);
                     return e;
                  });
                  return;
                }
                """;
        assertEquals("5:2:10:10:original", run(program));
    }

    @Test
    void callbackOrderAndFirstStageShortCircuit() throws Exception {
        String program = """
                pub fnc main(): void {
                  val Option<int> some = Some(3);
                  val Option<int> stopped = some.and_then(|int x| -> {
                     stdio.stdout.write("first:");
                     val Option<int> absent = None;
                     return absent;
                  }).and_then(|int x| -> {
                     stdio.stdout.write("BAD-NONE:");
                     return Some(x);
                  });
                  val Result<int, String> good = Ok(4);
                  val Result<int, String> failed = good.and_then(|int x| -> {
                     stdio.stdout.write("second:");
                     val Result<int, String> failure = Err("stop");
                     return failure;
                  }).and_then(|int x| -> {
                     stdio.stdout.write("BAD-ERR:");
                     return Ok(x);
                  });
                  failed.map_err(|String e| -> {
                     stdio.stdout.write(e);
                     return e;
                  });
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
