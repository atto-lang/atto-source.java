package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

/** `set x <- e` for owned values: handed over by a call, `new` or `take!`, never aliased or loaned. */
class OwnedBindingUpdateTest {
    private static final String BOX = """
            define class Box as
              pub val int value;
            end
            fnc make(int value): Box { return new Box(value); }
            """;

    private static String run(String source) throws Exception {
        OresCompiler.parseAndTypeCheck(source);
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, source, "owned-update.atto").build()).toString();
        }
    }

    @Test void callNewAndTakeReplaceTheOwner() throws Exception {
        assertEquals("123", run(BOX + """
                pub fnc main(): int {
                  let Box box = make(0);
                  let int total = 0;
                  set box <- make(1);
                  set total <- total * 10 + box.value;
                  set box <- new Box(2);
                  set total <- total * 10 + box.value;
                  val next = make(3);
                  set box <- take! next;
                  return total * 10 + box.value;
                }
                """));
    }

    @Test void bytesReadTheirOperandThroughALoan() throws Exception {
        assertEquals("7", run("""
                fnc join(Bytes left, Bytes right): Bytes {
                  let joined = Bytes.from_string("<").concat(left);
                  set joined <- joined.concat(right);
                  return joined;
                }
                pub fnc main(): int {
                  val a = Bytes.from_string("abc");
                  val b = Bytes.from_string("def");
                  val c = join(borrow! a, borrow! b);
                  if !a.equals(b) do return c.size(); fi
                  return 0;
                }
                """));
    }

    @Test void movedNamesStayRejected() {
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(BOX + """
                pub fnc main(): int {
                  let Box box = make(0);
                  val next = make(3);
                  set box <- take! next;
                  return next.value;
                }
                """));
    }

    /** atto-spec decisions/2026-12-31-arrow-borrows.md: a plain name is lent. */
    @Test void aPlainNameIsLent() throws Exception {
        assertEquals("6", run(BOX + """
                pub fnc main(): int {
                  let Box box = make(0);
                  val next = make(3);
                  set box <- next;
                  return next.value + box.value;
                }
                """));
    }

    @Test void aLoanFromACallCannotOutliveItsOwner() {
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(BOX + """
                fnc same(Box box): borrow! Box { return box; }
                pub fnc main(): int {
                  let Box kept = make(0);
                  val next = make(3);
                  set kept <- same(borrow! next);
                  return kept.value;
                }
                """));
    }

    @Test void aFieldMayStartAsAnEmptyBoundedChannel() throws Exception {
        assertEquals("42", run("""
                define class Gate as
                  val Channel<int> closed = Channel<int>.bounded(1);
                  pub close_it(mut self)(): void { self.closed.close(); return; }
                end
                pub fnc main(): int { val mut gate = new Gate(); gate.close_it(); return 42; }
                """));
    }

    @Test void aTrappedReceiveReportsBothTheMessageAndTheClosedChannel() throws Exception {
        assertEquals("42", run("""
                pub susp fnc main(): int {
                  val Channel<int> numbers = Channel<int>.bounded(2);
                  let int last = 0;
                  writech numbers, 40;
                  val first = trap! readch numbers;
                  if first.is_err() do return 1; fi
                  writech numbers, 2;
                  set last <- readch numbers;
                  numbers.close();
                  val second = trap! readch numbers;
                  if second.is_err() do return first.unwrap() + last; fi
                  return 2;
                }
                """));
    }

    @Test void anElementReadDoesNotHandOverTheStoredObject() {
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(BOX + """
                pub fnc main(): int {
                  val boxes = new Array<Box>();
                  boxes.push(make(1));
                  let Box box = make(0);
                  set box <- boxes.get(0);
                  return box.value;
                }
                """));
    }
}
