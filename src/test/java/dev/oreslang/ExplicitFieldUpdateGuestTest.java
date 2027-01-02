package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

/**
 * `set place <- value` on fields (atto-spec spec/27-optional-and-named-arguments.md:
 * simple reassignment requires `set place <- expression`). A field write always
 * names its receiver: `set self.f <- v` or `set obj.f <- v`. A bare `set f <- v`
 * never reaches a field; when `f` is a field of the receiver it is rejected with
 * E_FIELD_WRITE_REQUIRES_SELF.
 */
final class ExplicitFieldUpdateGuestTest {
    @TempDir Path temp;

    private static final String BOX = """
            define class Inner as
              pub let int value = 0;
            end

            define class Box as
              pub let int value = 0;
              pub let String name = "start";
              // `let mut` grants writable referent access, as for legacy
              // `b.inner.value = v`; without it the ownership checker rejects
              // the nested write (E_MUTABILITY), for both spellings alike.
              pub let mut Inner inner = new Inner();

              constructor(int seed) {
                set self.value <- seed;
              }

              pub put(mut self Box)(int v): void {
                set self.value <- v;
                return;
              }

              pub add(mut self Box)(int v): void {
                set self.value += v;
                return;
              }

              pub bump(mut self Box)(): void {
                set self.value++;
                set ++self.value;
                return;
              }

              pub rename(mut self Box)(String next): void {
                set self.name <- next;
                return;
              }

              pub double_plus_two(mut self Box)(): void {
                set self.value <- self.value * 2 + 2;
                return;
              }
            end
            """;

    @Test @Timeout(60)
    void actualCompiledFieldUpdateGuests() throws Exception {
        String[] mains = {
            // arrow with a non-literal value from a parameter
            "let mut Box b = new Box(0); b.put(42); return b.value;",
            // constructor initialization through `set self.f <- v`
            "let mut Box b = new Box(42); return b.value;",
            // compound update on a field
            "let mut Box b = new Box(40); b.add(2); return b.value;",
            // postfix and prefix increments on a field
            "let mut Box b = new Box(40); b.bump(); return b.value;",
            // non-scalar (String) field: plain checked reassignment, no copy!! lane
            "let mut Box b = new Box(0); b.rename(\"answer\"); if b.name eq \"answer\" { return 42; } return 1;",
            // non-literal right-hand side that reads the same field
            "let mut Box b = new Box(20); b.double_plus_two(); return b.value;",
            // nested receiver from a local
            "let mut Box b = new Box(0); set b.inner.value <- 42; return b.inner.value;"
        };
        for (int i = 0; i < mains.length; i++) {
            Path entry = temp.resolve("field-positive-" + i + ".atto");
            Files.writeString(entry, BOX + "\npub fnc main(): int { " + mains[i] + " }\n");
            assertNotNull(LinkedProgramRunner.validate(entry), mains[i]);
            var result = LinkedProgramRunner.runWithExitStatus(entry, IsolatePolicy.developer(),
                    ExecutionProfile.serverJit(), new ByteArrayOutputStream(), new ByteArrayOutputStream());
            assertEquals(42, result.exitStatus(), mains[i]);
        }
        System.out.println("EXPLICIT_FIELD_UPDATE_JAVA_GUEST_PASS positives=" + mains.length);
    }

    @Test
    void bareFieldWriteRequiresSelf() throws Exception {
        Path entry = temp.resolve("bare-field-write.atto");
        Files.writeString(entry, """
                define class Box as
                  pub let int value = 0;
                  pub put(mut self Box)(int v): void {
                    set value <- v;
                    return;
                  }
                end
                pub fnc main(): int { let mut Box b = new Box(); b.put(42); return b.value; }
                """);
        RuntimeException error = assertThrows(RuntimeException.class, () -> LinkedProgramRunner.validate(entry));
        assertTrue(messageChain(error).contains("E_FIELD_WRITE_REQUIRES_SELF"), messageChain(error));
        assertTrue(messageChain(error).contains("set self.value <-"), messageChain(error));
    }

    @Test
    void rejectsInvalidFieldUpdatesBeforeExecution() throws Exception {
        String[] methods = {
            // the receiver itself is not a place
            "pub put(mut self Box)(Box other): void { set self <- other; return; }",
            // unknown field
            "pub put(mut self Box)(int v): void { set self.missing <- v; return; }",
            // set! admits no transfer arrow, for fields as for locals
            "pub put(mut self Box)(int v): void { set! self.value <- v; return; }",
            // a dangling '.' is not a place
            "pub put(mut self Box)(int v): void { set self. <- v; return; }",
            // a legacy bare write to a field is rejected the same way
            "pub put(mut self Box)(int v): void { set value <- v; return; }"
        };
        // Nested writes need a writable referent: `set` adds no authority
        // beyond the legacy `a.b.c = v` form.
        Path readOnlyNested = temp.resolve("field-negative-readonly-nested.atto");
        Files.writeString(readOnlyNested, """
                define class Inner as
                  pub let int value = 0;
                end
                define class Box as
                  pub let Inner inner = new Inner();
                end
                pub fnc main(): int { let mut Box b = new Box(); set b.inner.value <- 42; return b.inner.value; }
                """);
        RuntimeException nested = assertThrows(RuntimeException.class, () -> LinkedProgramRunner.validate(readOnlyNested));
        assertTrue(messageChain(nested).contains("E_MUTABILITY"), messageChain(nested));
        for (int i = 0; i < methods.length; i++) {
            Path entry = temp.resolve("field-negative-" + i + ".atto");
            Files.writeString(entry, "define class Box as\n  pub let int value = 0;\n  " + methods[i]
                    + "\nend\npub fnc main(): int { return 42; }\n");
            assertThrows(RuntimeException.class, () -> LinkedProgramRunner.validate(entry), methods[i]);
        }
        System.out.println("EXPLICIT_FIELD_UPDATE_JAVA_REJECT_PASS negatives=" + methods.length);
    }

    private static String messageChain(Throwable error) {
        StringBuilder out = new StringBuilder();
        for (Throwable t = error; t != null; t = t.getCause()) out.append(t.getMessage()).append(" | ");
        return out.toString();
    }
}
