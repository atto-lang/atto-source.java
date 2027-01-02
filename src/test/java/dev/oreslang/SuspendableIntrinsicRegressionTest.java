package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Routing unresolved callees through SourceTask must not change what
 * intrinsics, argument spread or recover mean. The looping helper forces the
 * suspendable path; the plain programs cover the synchronous one.
 */
final class SuspendableIntrinsicRegressionTest {
    private static final String LOOP = """
            fnc looped(int n): int { let int total = 0; for const i of [1, 2] { set total <- total + n; } return total; }
            """;

    private static String run(String source) throws Exception {
        var out = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source, "intrinsic.atto")
                    .mimeType(OresLanguage.MIME_TYPE).cached(false).build());
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test void singleAggregateBooleanIntrinsics() throws Exception {
        assertEquals("true\nfalse\n", run("""
                pub fnc main(): void {
                  val Array<bool> xs = [true, true];
                  stdio.println(And(xs)); stdio.println(Xor(xs)); return;
                }
                """));
        assertEquals("true\n", run(LOOP + """
                pub fnc main(): void { stdio.println(And([looped(1) eq 2, true])); return; }
                """));
    }

    @Test void argumentSpread() throws Exception {
        String add = "fnc add(int a, int b): int { return a + b; }\n";
        assertEquals("42\n", run(add + "pub fnc main(): void { stdio.println(add(...(19, 23))); return; }"));
        assertEquals("6\n", run(LOOP + add
                + "pub fnc main(): void { stdio.println(add(...(looped(1), looped(2)))); return; }"));
    }

    @Test void recoverHandlesFailureAfterSuspendableWork() throws Exception {
        String body = """
                fnc risky(): int {
                  recover |err, cursor| -> { stdio.println(err.message); return looped(21); };
                  recover |err, cursor| -> { return cursor.next(); };
                  defer { stdio.println("cleanup"); };
                  if looped(1) eq 2 then raise Error("boom"); fi
                  return 7;
                }
                pub fnc main(): void { stdio.println(risky()); return; }
                """;
        assertEquals("cleanup\nboom\n42\n", run(LOOP + body));
    }
}
