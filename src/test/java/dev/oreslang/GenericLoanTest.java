package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

/** A plain parameter of a generic function borrows, as it does without type parameters. */
final class GenericLoanTest {
    private static final String SHARED = """
            define class Cell as
              pub let int n;
              constructor(int n) { self.n = n; }
            end
            fnc map<T, U>(Array<T> values, (fnc(T) => U) change): Array<U> {
              let mut Array<U> changed = new Array<U>();
              for (let mut int at = 0; at < values.size; at++) { changed.add(change(values[at])); }
              return changed;
            }
            fnc count<T>(Array<T> values): int { return values.size; }
            fnc number(Cell cell): int { return cell.n; }
            fnc twice(int n): int { return n * 2; }
            """;

    private static long run(String program) {
        OresCompiler.parseAndTypeCheck(program);
        try (Context context = Context.create(OresLanguage.ID)) {
            return context.eval(OresLanguage.ID, program).asLong();
        }
    }

    @Test
    void theCallerKeepsTheArray() {
        assertEquals(6, run(SHARED + """
                pub fnc main(): int {
                  val Array<int> n = [1, 2];
                  return count<int>(n) + count(n) + n.size;
                }"""));
    }

    @Test
    void objectsAreLentToTheFunction() {
        assertEquals(1254, run(SHARED + """
                pub fnc main(): int {
                  val Array<Cell> cells = [new Cell(2), new Cell(5)];
                  val Array<int> first = map<Cell, int>(cells, number);
                  val Array<int> again = map<Cell, int>(cells, number);
                  val Array<int> doubled = map<int, int>(first, twice);
                  return doubled[1] * 125 + first[0] + again[0];
                }"""));
    }

    @Test
    void aModuleFunctionBorrowsToo() {
        assertEquals(4, run("""
                define module lists as
                  pub fnc count<T>(Array<T> values): int { return values.size; }
                end
                pub fnc main(): int { val Array<int> n = [1, 2]; return lists.count<int>(n) + lists.count(n); }"""));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Array<T>         | return values;              | E_MOVED",
            "Option<Array<T>> | return Some(take! values);  | E_MOVED",
            "T                | return values[0];           | E_MOVE_UNPROVEN",
            "Option<T>        | return Some(values[0]);     | E_MOVE_UNPROVEN",
    })
    void aFunctionThatKeepsTheArrayStillMovesIt(String result, String body, String expected) {
        String program = SHARED + """
                fnc keep<T>(Array<T> values): %s { %s }
                pub fnc main(): int { val Array<Cell> n = [new Cell(1)]; val kept = keep<Cell>(n); return n.size; }
                """.formatted(result, body);
        RuntimeException failure = assertThrows(RuntimeException.class, () -> OresCompiler.parseAndTypeCheck(program));
        assertTrue(failure.getMessage().contains(expected), failure::getMessage);
    }

    /** `get` copies an element here, so the array is lent where the element type is a Copy type. */
    private static final String COPIES = SHARED + """
            fnc keep_if<T>(Array<T> values, (fnc(T) => bool) keep): Array<T> {
              let mut Array<T> kept = new Array<T>();
              for (let mut int at = 0; at < values.size; at++) {
                val T value = values.get(at);
                if keep(value) do kept.add(value); fi
              }
              return kept;
            }
            fnc forwards<T>(Array<T> values, (fnc(T) => bool) keep): Array<T> { return keep_if<T>(values, keep); }
            fnc how_many<T>(Array<T> values, (fnc(T) => bool) keep): int {
              let mut int count = 0;
              for (let mut int at = 0; at < values.size; at++) {
                if keep(values.get(at)) do set count <- count + 1; fi
              }
              return count;
            }
            fnc big(int n): bool { return n > 2; }
            fnc big_cell(Cell cell): bool { return cell.n > 2; }
            """;

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "val Array<int> n = [1, 2, 3, 4]; return keep_if<int>(n, big).size * 10 + n.size;    | 24",
            "val Array<int> n = [1, 2, 3, 4]; return keep_if(n, big).size * 10 + n.size;         | 24",
            // An array of owners is given away, as before.
            "val Array<Cell> n = [new Cell(1), new Cell(5)]; return keep_if<Cell>(n, big_cell).size;  | 1",
            "val Array<Cell> n = [new Cell(1), new Cell(5)]; return forwards<Cell>(n, big_cell).size; | 1",
            // An element that is only shown to the function is not taken out.
            "val Array<Cell> n = [new Cell(1), new Cell(5)]; return how_many<Cell>(n, big_cell) * 10 + n.size; | 12",
    })
    void gettingAnElementLendsAnArrayOfCopyValues(String body, long expected) {
        assertEquals(expected, run(COPIES + "pub fnc main(): int { " + body + " }"));
    }

    /**
     * A generic function does not know what its own type parameter is, so it gives the
     * array away, whatever the two functions call their parameters.
     */
    @ParameterizedTest
    @CsvSource({"T", "U"})
    void aGenericCallerGivesItsArrayAway(String name) {
        String program = COPIES + """
                fnc both<%1$s>(%1$s one, (fnc(%1$s) => bool) keep): int {
                  let mut Array<%1$s> mine = new Array<%1$s>();
                  mine.add(one);
                  val Array<%1$s> taken = keep_if<%1$s>(mine, keep);
                  return taken.size + mine.size;
                }
                pub fnc main(): int { return both<Cell>(new Cell(5), big_cell); }
                """.formatted(name);
        RuntimeException failure = assertThrows(RuntimeException.class, () -> OresCompiler.parseAndTypeCheck(program));
        assertTrue(failure.getMessage().contains("E_MOVED"), failure::getMessage);
    }

    @ParameterizedTest
    @CsvSource({"keep_if", "forwards"})
    void anArrayOfOwnersIsGone(String function) {
        String program = COPIES + """
                pub fnc main(): int {
                  val Array<Cell> n = [new Cell(1), new Cell(5)];
                  return %s<Cell>(n, big_cell).size + n.size;
                }""".formatted(function);
        RuntimeException failure = assertThrows(RuntimeException.class, () -> OresCompiler.parseAndTypeCheck(program));
        assertTrue(failure.getMessage().contains("E_MOVED"), failure::getMessage);
    }

    /**
     * `size_of` only reads a parameter that looks the same as the one of `keep`, so its
     * argument is lent. That says nothing about `keep`, which gives the array on.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "fnc keep<T>(Array<T> all): Array<T> { return all; } | val b = keep(n); val c = keep(n);",
            "define class Box<T> as pub let int k; constructor(int k) { self.k = k; } pub fnc keep(Array<T> all): Array<T> { return all; } end "
                    + "| val box = new Box<Array<int>>(1); val b = box.keep(n); val c = box.keep(n);",
            "fnc keep<T>(Array<T> all): T { return all.get(0); } | val b = keep(n); val c = keep(n);",
    })
    void anotherFunctionWithTheSameParameterDoesNotDecide(String declaration, String calls) {
        String program = "fnc size_of(Array<Array<int>> all): int { return all.size; }\n" + declaration
                + "\npub fnc main(): int { val Array<Array<int>> n = [[7, 2]]; val a = size_of(n); " + calls
                + " return a + b.size + c.size; }";
        RuntimeException failure = assertThrows(RuntimeException.class, () -> OresCompiler.parseAndTypeCheck(program));
        assertTrue(failure.getMessage().contains("E_MOVED"), failure::getMessage);
    }
}
