package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

/** A field may start as None, and a method may take what a field holds and put something else there. */
final class OptionFieldRefillTest {
    private static final String SLOT = """
            define class Cell as
              pub let int n;
              constructor(int n) { self.n = n; }
            end
            define class Slot<T> as
              let mut Option<T> held = None;
              let mut Array<T> all = new Array<T>();
              pub replace(rebind T next): Option<T> {
                let Option<T> previous = take! self.held;
                self.held = Some(take! next);
                return take! previous;
              }
              pub empty(): Option<T> {
                let Option<T> previous = take! self.held;
                self.held = None;
                return take! previous;
              }
              pub put(rebind T next): void { self.all.add(take! next); return; }
              pub drain(): Array<T> {
                let Array<T> owned = take! self.all;
                self.all = new Array<T>();
                return take! owned;
              }
            end
            fnc value(rebind Option<Cell> cell): int {
              do match cell over on Some(c) -> { return c.n; } on None -> { return 0; } end
            }
            """;

    private static long run(String program) {
        OresCompiler.parseAndTypeCheck(program);
        try (Context context = Context.create(OresLanguage.ID)) {
            return context.eval(OresLanguage.ID, program).asLong();
        }
    }

    @Test
    void eachObjectComesBackOnce() {
        assertEquals(56, run(SLOT + """
                pub fnc main(): int {
                  let mut Slot<Cell> slot = new Slot<Cell>();
                  val int first = value(slot.replace(new Cell(5)));
                  val int second = value(slot.replace(new Cell(6)));
                  val int third = value(slot.empty());
                  val int fourth = value(slot.empty());
                  return first * 100 + second * 10 + third + fourth * 100;
                }"""));
        assertEquals(20, run(SLOT + """
                pub fnc main(): int {
                  let mut Slot<Cell> slot = new Slot<Cell>();
                  slot.put(new Cell(1));
                  slot.put(new Cell(2));
                  val first = slot.drain();
                  val second = slot.drain();
                  return first.size * 10 + second.size;
                }"""));
    }

    @Test
    void fieldsStartAsVariantsOfPlainValues() {
        assertEquals(114, run("""
                define class Start as
                  let mut Option<int> some = Some(4);
                  let mut Result<int, string> bad = Err("no");
                  let mut Option<string> none = None;
                  pub sum(): int {
                    return self.some.unwrap_or(0) + (self.bad.is_ok() ? 0 : 10) + (self.none.is_none() ? 100 : 0);
                  }
                end
                pub fnc main(): int { val s = new Start(); return s.sum(); }"""));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "self.held = Some(make());",
            "val int n = 1; self.held = None;",
            "self.other = None;",
    })
    void theFieldIsFilledAtOnceByCodeThatCannotFail(String refill) {
        refused("E_MOVE_UNPROVEN", """
                define class Cell as
                  pub let int n;
                  constructor(int n) { self.n = n; }
                end
                fnc make(): Cell { throw! new Error("no cell"); }
                define class Slot as
                  let mut Option<Cell> held = None;
                  let mut Option<Cell> other = None;
                  pub go(): Option<Cell> { let Option<Cell> previous = take! self.held; %s return take! previous; }
                end
                pub fnc main(): int { return 0; }""".formatted(refill));
    }

    @Test
    void aFieldCannotStartWithACallThatMayFail() {
        refused("class field initializer", """
                fnc f(): int { throw! new Error("x"); }
                define class P as
                  let mut Option<int> n = Some(f());
                end
                pub fnc main(): int { return 0; }""");
    }

    private static void refused(String expected, String program) {
        RuntimeException failure = assertThrows(RuntimeException.class, () -> OresCompiler.parseAndTypeCheck(program));
        assertTrue(failure.getMessage().contains(expected), failure::getMessage);
    }
}
