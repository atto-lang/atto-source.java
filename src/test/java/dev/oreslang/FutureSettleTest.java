package dev.oreslang;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code Future.settle}: how one Future ended, as a value (atto-spec
 * std-async-composition-v1, "settle"). Also the chaining rule it relies on: a
 * mapped Future whose awaited Future was cancelled is itself cancelled.
 */
@Timeout(20)
final class FutureSettleTest {
    private static final String HELPERS = """
            fnc ok(int x): Future<int> { return task { await sleep(5); return x; }; }
            fnc bad(): Future<int> { return task { await sleep(1); throw! Error("boom"); }; }
            fnc fault(): Future<int> { return task { await sleep(1); panic! Error("kaboom"); }; }
            fnc gone(): Future<int> {
              const Future<int> f = task { await sleep(60000); return 1; };
              f.cancel();
              return f;
            }
            """;

    @Test
    void reportsSuccessFailureAndCancellation() throws Exception {
        assertEquals("Ok(4)|Err(Error{message=boom})|Err(#cancelled)", main("""
                stdio.stdout.write(await Future.settle(ok(4)));
                stdio.stdout.write("|");
                stdio.stdout.write(await Future.settle(bad()));
                stdio.stdout.write("|");
                stdio.stdout.write(await Future.settle(gone()));
                """));
    }

    @Test
    void cancellationCanBeTestedFor() throws Exception {
        assertEquals("true false", main("""
                val Result<int, Error> a = await Future.settle(gone());
                val Result<int, Error> b = await Future.settle(bad());
                stdio.stdout.write(a == Err(#cancelled));
                stdio.stdout.write(" ");
                stdio.stdout.write(b == Err(#cancelled));
                """));
    }

    @Test
    void aPanicIsNeverAValue() {
        PolyglotException panic = assertThrows(PolyglotException.class,
                () -> main("stdio.stdout.write(await Future.settle(fault()));"));
        assertTrue(panic.getMessage().contains("kaboom"), panic.getMessage());
    }

    @Test
    void worksOnAGenericFuture() throws Exception {
        assertEquals("Ok(a)", run(HELPERS + """
                fnc end_of<T>(Future<T> f): Future<Result<T, Error>> { return Future.settle(f); }
                fnc word(): Future<string> { return task { return "a"; }; }
                pub async fnc main(): void { stdio.stdout.write(await end_of(word())); }
                """));
    }

    @Test
    void illTypedCallsAreRefusedBeforeAnyGuestCodeRuns() {
        refused("stdio.stdout.write(await Future.settle(4));", "Future.settle expects Future<T>");
        refused("stdio.stdout.write(await Future.settle([ok(1)]));", "Future.settle expects Future<T>");
        refused("stdio.stdout.write(await Future.settle(ok(1), ok(2)));", "expects exactly one Future value");
        refused("stdio.stdout.write(await Future.settle<int>(ok(1)));", "does not accept call-site type arguments");
    }

    @Test
    void aMappedFutureIsCancelledWithItsSource() throws Exception {
        assertEquals("Err(#cancelled)", main("""
                stdio.stdout.write(await Future.settle(gone().map(|int x| -> x + 1)));
                """));
    }

    @Test
    void aFlatMappedFutureIsCancelledWithTheFutureItReturns() throws Exception {
        assertEquals("Err(#cancelled)", main("""
                stdio.stdout.write(await Future.settle(ok(1).flat_map(|int x| -> gone())));
                """));
    }

    @Test
    void aFlatMappedFailureStaysAFailure() throws Exception {
        assertEquals("Err(Error{message=boom})", main("""
                stdio.stdout.write(await Future.settle(ok(1).flat_map(|int x| -> bad())));
                """));
    }

    private static void refused(String body, String why) {
        PolyglotException error = assertThrows(PolyglotException.class,
                () -> main("stdio.stdout.write(\"ran\");" + body));
        assertTrue(error.getMessage().contains(why), error.getMessage());
    }

    private static String main(String body) throws Exception {
        return run(HELPERS + "pub async fnc main(): void {\n" + body + "}\n");
    }

    private static String run(String sourceText) throws Exception {
        Source source = Source.newBuilder(OresLanguage.ID, sourceText, "future-settle.ores")
                .mimeType(OresLanguage.MIME_TYPE)
                .build();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
