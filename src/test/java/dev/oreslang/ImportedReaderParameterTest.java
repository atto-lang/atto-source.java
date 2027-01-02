package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** An imported function that only reads an unmarked parameter borrows it, as one in the same file does. */
final class ImportedReaderParameterTest {
    private static final String FUNCTIONS = """
            pub fnc size_of(Array<int> xs) -> int { return xs.size; }
            pub fnc keep(Array<int> xs) -> int { val Array<int> kept = xs; return kept.size; }
            """;
    private static final String LIB = "define pub module lib as\n" + FUNCTIONS + """
            pub define class Box as
              pub let int n = 1;
            end
            pub fnc n_of(Box b) -> int { return b.n; }
            end
            """;
    private static final String IMPORT = "import module lib from \"./lib.atto\";\n";

    private static String main(String body) {
        return "pub fnc main(): int { val Array<int> b = Array.of(1, 2); " + body + " }\n";
    }

    /** {@code pairs} is name, source, name, source... */
    private static Map<String, String> units(String... pairs) {
        Map<String, String> units = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) units.put(pairs[i], pairs[i + 1]);
        return units;
    }

    private static void links(String... pairs) {
        assertDoesNotThrow(() -> new IncrementalCompiler().compile(units(pairs)));
    }

    private static void moves(String... pairs) {
        assertMoved(() -> new IncrementalCompiler().compile(units(pairs)));
    }

    private static void assertMoved(org.junit.jupiter.api.function.Executable build) {
        Throwable failure = assertThrows(Throwable.class, build);
        assertTrue(String.valueOf(failure.getMessage()).contains("E_MOVED"), failure.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"b", "borrow! b"})
    void everyImportFormLendsAnArray(String argument) {
        String call = main("val int a = size_of(" + argument + "); return a + b.size;");
        String qualified = call.replace("size_of(", "lib.size_of(");
        links("main.atto", IMPORT + qualified, "lib.atto", LIB);
        links("main.atto", "import * as lib from \"./lib.atto\";\n" + qualified, "lib.atto", FUNCTIONS);
        links("main.atto", "import fnc size_of from \"./lib.atto\";\n" + call, "lib.atto", FUNCTIONS);
    }

    @Test void aFunctionThatKeepsTheArrayStillTakesIt() {
        String body = main("val int a = lib.keep(b); return a + b.size;");
        moves("main.atto", IMPORT + body, "lib.atto", LIB);
        moves("main.atto", "import fnc keep from \"./lib.atto\";\n" + body.replace("lib.keep", "keep"),
                "lib.atto", FUNCTIONS);
        links("main.atto", IMPORT + main("return lib.keep(b);"), "lib.atto", LIB);
    }

    @Test void theCallerMayStillGiveTheArrayAway() {
        links("main.atto", IMPORT + main("return lib.size_of(take! b);"), "lib.atto", LIB);
        links("main.atto", IMPORT + main("return lib.size_of(Array.of(1, 2));"), "lib.atto", LIB);
        moves("main.atto", IMPORT + main("val int a = lib.size_of(take! b); return a + b.size;"), "lib.atto", LIB);
    }

    @Test void aClassArgumentIsLentToo() {
        links("main.atto", IMPORT + "pub fnc main(): int { val x = new lib.Box(); "
                + "val int a = lib.n_of(x); return a + x.n; }\n", "lib.atto", LIB);
    }

    private static final String TABLE = """
            define pub module lib as
            pub define class Handle<T> as
              pub let int slot;
              pub constructor(int slot) { self.slot = slot; }
            end
            pub define class Table<T> as
              pub let mut Array<Handle<T>> kept = new Array<Handle<T>>();
              pub constructor() {}
              pub slot_of(Handle<T> h): int { return h.slot; }
              pub through(Handle<T> h): int { return self.slot_of(h); }
              pub count_with(mut self)(Handle<T> h, int by): int { self.more = self.more + by; return h.slot; }
              pub keep(mut self)(Handle<T> h): void { self.kept.add(take! h); }
              pub let int more = 0;
            end
            end
            """;

    private static String table(String body) {
        return IMPORT + "pub fnc main(): int { const mut t = new lib.Table<String>(); "
                + "const h = new lib.Handle<String>(3); " + body + " }\n";
    }

    /** A method of a generic class lends like one of a class without type parameters. */
    @Test void aGenericClassOnlyReadsAnArgumentToo() {
        for (String call : new String[] {"t.slot_of(h)", "t.through(h)", "t.count_with(h, 1)"}) {
            links("main.atto", table("val a = " + call + "; return a + " + call + ";"), "lib.atto", TABLE);
        }
        moves("main.atto", table("t.keep(h); return t.slot_of(h);"), "lib.atto", TABLE);
    }

    private static final String MIDDLE = IMPORT + """
            define pub module mid as
            pub fnc check(Array<int> xs) -> int { return lib.size_of(xs); }
            end
            """;
    private static final String TWO_AWAY =
            "import module mid from \"./mid.atto\";\n" + main("val int a = mid.check(b); return a + b.size;");

    @Test void forwardingWorksAcrossFilesInAnyOrder() {
        links("main.atto", TWO_AWAY, "mid.atto", MIDDLE, "lib.atto", LIB);
        links("lib.atto", LIB, "mid.atto", MIDDLE, "main.atto", TWO_AWAY);
        moves("main.atto", TWO_AWAY, "mid.atto", MIDDLE.replace("size_of", "keep"), "lib.atto", LIB);
    }

    @Test void aFunctionThatStartsKeepingItsArrayRebuildsItsImporters() throws Exception {
        var compiler = new IncrementalCompiler();
        String keeps = LIB.replace("{ return xs.size; }", "{ val Array<int> kept = xs; return kept.size; }");
        compiler.compile(units("main.atto", TWO_AWAY, "mid.atto", MIDDLE, "lib.atto", LIB));
        assertMoved(() -> compiler.compile(units("main.atto", TWO_AWAY, "mid.atto", MIDDLE, "lib.atto", keeps)));
        var again = compiler.compile(units("main.atto", TWO_AWAY, "mid.atto", MIDDLE, "lib.atto", LIB));
        assertEquals(3, again.units().size());
    }
}
