package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.compiler.OresCompiler;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

/** A field leaves a borrowed self only through an explicit, proven copy! or share!. */
final class ExplicitCopyAndShareFieldTest {
    private static final String DECLARATIONS = """
            define class Cell as
              pub let mut int count = 0;
            end
            define class Box<T> as
              pub val T value;
              pub get(): T { return copy! self.value; }
            end
            define class Sub<U> extends Box<U> as
            end
            define class Job<T> as
              pub val Future<T> pending;
              pub handle(): Future<T> { return share! self.pending; }
            end
            fnc make_cell(): Future<Cell> { return task { return new Cell(); }; }
            """;

    @Test
    void copiedStringAndArrayAreIndependentOfTheSource() throws Exception {
        assertEquals("ada|1,2|1,2,3|2", run("""
                define class Names as
                  pub val string first;
                  pub let mut Array<int> ids = new Array<int>();
                  pub add(mut self, int id): void { self.ids.add(id); return; }
                  pub name(): string { return copy! self.first; }
                  pub all(): Array<int> { return copy! self.ids; }
                end
                fnc duplicate(borrow Array<int> source): Array<int> { return copy! source; }
                pub fnc main(): void {
                  let mut Names names = new Names("ada");
                  names.add(1);
                  names.add(2);
                  let mut Array<int> copied = names.all();
                  val Array<int> second = duplicate(borrow! copied);
                  copied.add(3);
                  val Array<int> original = names.all();
                  stdio.stdout.write(names.name());
                  stdio.stdout.write("|");
                  stdio.stdout.write(original.get(0)); stdio.stdout.write(",");
                  stdio.stdout.write(original.get(1)); stdio.stdout.write("|");
                  stdio.stdout.write(copied.get(0)); stdio.stdout.write(",");
                  stdio.stdout.write(copied.get(1)); stdio.stdout.write(",");
                  stdio.stdout.write(copied.get(2)); stdio.stdout.write("|");
                  stdio.stdout.write(second.size);
                  return;
                }
                """));
    }

    @Test
    void genericCopyNeedsACopyArgumentAtEveryConstruction() {
        accepts("fnc ok(): int { val Box<int> b = new Box<int>(7); return b.get(); }");
        accepts("fnc ok(): string { val Sub<string> b = new Sub<string>(\"x\"); return b.get(); }");
        rejects("E_COPY_FORBIDDEN", "fnc bad(): void { val b = new Box<Cell>(new Cell()); return; }");
        rejects("E_COPY_FORBIDDEN", "fnc bad(): void { val b = new Sub<Cell>(new Cell()); return; }");
        rejects("E_COPY_FORBIDDEN",
                "fnc bad(): void { val b = new Box<Array<int>>(new Array<int>()); return; }");
        rejects("E_COPY_FORBIDDEN", "fnc bad<T>(T item): void { val b = new Box<T>(item); return; }");
    }

    @Test
    void sharedFutureNeedsACopyResult() {
        rejects("E_COPY_FORBIDDEN", "fnc bad(): void { val j = new Job<Cell>(make_cell()); return; }");
        rejects("E_SHARE_ALIAS", """
                fnc bad(): void {
                  val Future<Cell> one = make_cell();
                  val two = share! one;
                  return;
                }
                """);
    }

    @Test
    void implicitMovesAndMutableAliasesStayRejected() {
        rejects("E_BORROW", """
                define class Holder as
                  pub let mut Array<int> items = new Array<int>();
                  pub all(): Array<int> { return self.items; }
                end
                """);
        rejects("E_COPY_SHALLOW_ALIAS", """
                define class Holder as
                  pub let mut Array<Array<int>> rows = new Array<Array<int>>();
                  pub all(): Array<Array<int>> { return copy! self.rows; }
                end
                """);
        rejects("E_SHARE_ALIAS", """
                define class Holder as
                  pub let mut Cell cell = new Cell();
                  pub leak(): Cell { return share! self.cell; }
                end
                """);
    }

    private static void accepts(String source) {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(DECLARATIONS + source), source);
    }

    private static void rejects(String code, String source) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(DECLARATIONS + source), source);
        assertTrue(error.getMessage().contains(code), error.getMessage());
    }

    private static String run(String source) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source, "copy-fields.ores")
                    .mimeType(OresLanguage.MIME_TYPE).build());
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
