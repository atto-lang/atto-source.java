package dev.oreslang;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A constructor may call a function that loops or recurses, and gets its
 * value. It used to get the Future of the task that the function ran in.
 */
@Timeout(60)
final class ConstructorCallsTest {
    private static final String CLASSES = """
            fnc sum(int n): int { let int s = 0; for (let int i = 1; i <= n; set i <- i + 1) { set s <- s + i; } return s; }
            fnc down(int n): int { if n == 0 do return 7; fi val int rest = down(n - 1); return rest; }
            define class Totals as
              let Array<int> all;
              let int last;
              constructor(int n) {
                let mut Array<int> made = new Array<int>();
                for (let int i = 0; i < n; set i <- i + 1) { made.add(sum(i)); }
                self.all = take! made;
                self.last = down(5) + sum(3) * 2;
              }
              pub show(): int { return self.all.get(3) * 100 + self.last; }
            end
            define class Outer as
              let Totals inner;
              constructor() { self.inner = new Totals(4); }
              pub show(): int { return self.inner.show(); }
            end
            """;

    @Test void aConstructorGetsTheValueOfAFunctionThatLoops() throws Exception {
        assertEquals("619\n", run(CLASSES + """
                pub fnc main(): void { val t = new Totals(4); stdio.println(t.show()); return; }
                """));
    }

    @Test void alsoInsideATaskAndInANestedConstructor() throws Exception {
        assertEquals("619\n", run(CLASSES + """
                susp pub fnc main(): void {
                  val Future<int> shown = task { val o = new Outer(); return o.show(); };
                  stdio.println(await shown);
                  return;
                }
                """));
    }

    private static String run(String source) throws Exception {
        var output = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source, "constructor-calls.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build());
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
