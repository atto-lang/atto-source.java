package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** {@code f(x)} and {@code f(borrow! x)} are the same loan when f only reads x (implicit-argument-borrow-v1). */
final class BareArrayForwardingTest {
    /** check() forwards its array to size_of; main uses the array after the call. */
    private static final String FORWARD = """
            fnc size_of(borrow Array<int> xs): int { return xs.size; }
            fnc check(Array<int> input): int { return size_of(input); }
            pub fnc main(): int { val Array<int> b = Array.of(65, 38); val int a = check(b); return a + b.size + 38; }
            """;

    private static long run(String source) throws Exception {
        assertNotNull(OresCompiler.parseAndTypeCheck(source));
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, source, "forward.atto").build()).asLong();
        }
    }

    private static void rejectsMove(String source) {
        String message = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source)).getMessage();
        assertTrue(message.contains("E_MOVED") || message.contains("E_BORROW"), message);
    }

    @Test void bareForwardingLendsLikeAnExplicitBorrow() throws Exception {
        assertEquals(42, run(FORWARD.replace("size_of(input)", "size_of(borrow! input)")));
        assertEquals(42, run(FORWARD));
        assertEquals(42, run(FORWARD.replace("borrow Array", "Array")));
    }

    @Test void recursionKeepsTheLoan() throws Exception {
        assertEquals(42, run("""
                fnc sum(Array<int> xs, int at): int {
                  if at == xs.size do return 0; fi
                  return xs.get(at) + sum(xs, at + 1);
                }
                pub fnc main(): int { val Array<int> b = Array.of(30, 10); val int a = sum(b, 0); return a + b.size; }
                """));
    }

    /** sum() walks its array with for-of; main uses the array after the call. */
    private static final String ITERATE = """
            fnc sum(Array<int> xs): int { let int s = 0; for (const x of xs) { set s <- s + x; } return s; }
            pub fnc main(): int { val Array<int> b = Array.of(30, 10); val int a = sum(b); return a + b.size; }
            """;

    @Test void iteratingAnArrayOnlyReadsIt() throws Exception {
        assertEquals(42, run(ITERATE));
        assertEquals(42, run(ITERATE.replace("sum(Array", "sum(borrow Array")));
        Map<String, String> units = new LinkedHashMap<>();
        units.put("lib.atto", "pub " + ITERATE.lines().findFirst().orElseThrow());
        units.put("main.atto", "import fnc sum from \"./lib.atto\";\n" + ITERATE.lines().skip(1).findFirst().orElseThrow());
        link(units);
    }

    /** The loop lends each element for reading; no element leaves the array. */
    @Test void aBorrowedArrayOfOwnersLendsItsElements() throws Exception {
        String boxes = """
                define class Box as pub let int n = 1; end
                fnc eat(rebind Box b): int { return b.n; }
                fnc sum(borrow Array<Box> xs): int { let int s = 0; for (const x of xs) { set s <- s + x.n; } return s; }
                """;
        OresCompiler.parseAndTypeCheck(boxes);
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(boxes.replace("s + x.n", "s + eat(take! x)")));
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(boxes.replace("set s <- s + x.n;", "set x.n <- 2;")));
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(boxes.replace("const x of", "let x of")));
    }

    @Test void iteratingDoesNotHideAMoveOrAWrite() {
        rejectsMove(ITERATE.replace("return s;", "val Array<int> kept = xs; return s + kept.size;"));
        rejectsMove(ITERATE.replace("set s <- s + x;", "val Array<int> kept = xs; set s <- kept.size;"));
        String message = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                ITERATE.replace("set s <- s + x;", "xs.add(x);"))).getMessage();
        assertTrue(message.contains("E_MUTABILITY"), message);
    }

    @Test void forwardingToAnOwnerStillMoves() {
        rejectsMove(FORWARD.replace("borrow Array", "rebind Array").replace("return size_of(input)", "return size_of(take! input)")
                .replace("check(b)", "check(take! b)"));
        // size_of has no marker, but it gives the array away, so check() owns it as well.
        rejectsMove("fnc eat(rebind Array<int> xs): int { return xs.size; }\n" + FORWARD
                .replace("borrow Array", "Array").replace("return xs.size", "return eat(take! xs)"));
        rejectsMove(FORWARD.replace("borrow Array", "Array")
                .replace("return xs.size", "val Array<int> kept = xs; return kept.size"));
    }

    @Test void spreadArgumentsKeepTheStrictRule() {
        rejectsMove(FORWARD.replace("size_of(borrow Array<int> xs)", "size_of(int n, Array<int> xs)")
                .replace("size_of(input)", "size_of(...(1, input))"));
    }

    @Test void aReadOnlyLoanIsNotForwardedAsAnExclusiveOne() {
        String message = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                FORWARD.replace("borrow Array", "mut Array"))).getMessage();
        assertTrue(message.contains("E_MUTABILITY"), message);
    }

    private static final String LIB = """
            define pub module lib as
              pub fnc size_of(borrow Array<int> xs) -> int { return xs.size; }
            end
            """;

    private static void link(Map<String, String> units) {
        assertDoesNotThrow(() -> new IncrementalCompiler().compile(units));
    }

    @Test void importedReadersKeepTheCallersArray() {
        Map<String, String> units = new LinkedHashMap<>();
        units.put("lib.atto", LIB);
        units.put("main.atto", "import module lib from \"./lib.atto\";\n"
                + FORWARD.replace("size_of(input)", "lib.size_of(input)"));
        link(units);
    }

    @Test void exportedMethodsPublishTheForwardedLoan() {
        Map<String, String> units = new LinkedHashMap<>();
        units.put("lib.atto", LIB);
        units.put("reader.atto", """
                import module lib from "./lib.atto";
                define pub class Reader as
                  let int unused = 0;
                  pub size(Array<int> input) -> int { return lib.size_of(input); }
                end
                """);
        units.put("main.atto", """
                import class Reader from "./reader.atto";
                pub fnc main(): int {
                  val r = new Reader(); val Array<int> b = Array.of(1, 2);
                  val int a = r.size(b);
                  return a + b.size;
                }
                """);
        link(units);
    }
}
