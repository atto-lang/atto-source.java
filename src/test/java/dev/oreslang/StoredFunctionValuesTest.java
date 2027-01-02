package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Where a function value may be kept, and what a lent one may not do
 * (atto-spec decisions/2027-01-01-stored-function-values.md).
 */
@Timeout(60)
final class StoredFunctionValuesTest {
    private static final Path PROGRAMS = Path.of("src/test/resources/stored-functions");

    private static final String COMMON = """
            define pub class Button as
              let (fnc(int) => int) on_press;
              pub constructor(rebind (fnc(int) => int) on_press) { self.on_press = take! on_press; }
              pub fnc press(int times): int { return self.on_press(times); }
            end
            define pub class Item as
              pub let int n;
              pub constructor(int n) { self.n = n; }
            end
            define pub class Box as
              pub let Item item;
              pub constructor(rebind Item item) { self.item = take! item; }
            end
            fnc twice(int n): int { return n * 2; }
            fnc once((fnc(int) => int) f): int { return f(1); }
            fnc pick((fnc(int) => Item) f): Item { return f(1); }
            fnc maybe((fnc(int) => Option<Item>) f): int { return 1; }
            fnc many((fnc(int) => Array<Item>) f): int { return 1; }
            """;

    private static String program(String declarations, String body) {
        return COMMON + declarations + "\npub fnc main(): int { " + body + " }\n";
    }

    @ParameterizedTest
    @ValueSource(strings = {"kept", "lent"})
    void programsRun(String name) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(PROGRAMS.resolve(name + ".atto"), IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), Set.of(), Map.of(), out, out);
        assertEquals(Files.readString(PROGRAMS.resolve(name + ".out")), out.toString(StandardCharsets.UTF_8));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '#', quoteCharacter = '`', value = {
            // Results of functions and Options without functions still compare.
            " # val (fnc(int) => int) f = twice; return f(1) == f(1) ? 1 : 0;",
            " # val Option<int> a = Some(1); return a == Some(1) ? 1 : 0;",
            // A lambda that is kept may own a function and an object.
            "fnc later(rebind (fnc(int) => int) f): (fnc(int) => int) { return |int n| -> f(n) + 1; } "
                    + "# return later(|int n| -> n)(41);",
    })
    void accepted(String declarations, String body) {
        String code = program(declarations == null ? "" : declarations, body);
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(code), code);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '#', quoteCharacter = '`', value = {
            // A lent function belongs to the caller.
            "fnc bad((fnc(int) => int) f): Button { return new Button(take! f); } # return 0; # E_BORROW",
            "fnc bad((fnc(int) => int) f): (fnc(int) => int) { return f; } # return 0; # E_BORROW",
            "fnc bad((fnc(int) => int) f): Option<fnc(int) => int> { return Some(take! f); } # return 0; # E_BORROW",
            "fnc bad((fnc(int) => int) f): (fnc(int) => int) { return |int n| -> f(n); } # return 0; # E_BORROW",
            "type Change = fnc(int) => int; fnc bad(Change f): Button { return new Button(take! f); } # return 0; # E_BORROW",
            // Giving one away needs `take!`, and then it is gone.
            " # val (fnc(int) => int) f = |int n| -> n; val Button b = new Button(f); return 0; # take!",
            " # val (fnc(int) => int) f = |int n| -> n; val Button b = new Button(take! f); return f(1); # E_MOVED",
            // A lent lambda may read a lent object, but not give it away, keep it or write to it.
            "fnc bad(Item i): Item { return pick(|int m| -> i); } # return 0; # E_BORROW",
            "fnc bad(Item i): Item { return pick(|int m| -> { return i; }); } # return 0; # E_BORROW",
            "fnc bad(Item i): Item { return pick(|int m| -> take! i); } # return 0; # E_BORROW",
            "fnc bad(Item i): Item { return pick(|int m| -> if m == 1 then i else new Item(2) fi); } # return 0; # E_",
            "fnc bad(Box b): Item { return pick(|int m| -> b.item); } # return 0; # E_BORROW",
            "fnc bad(Item i): int { return maybe(|int m| -> Some(i)); } # return 0; # E_LIFETIME",
            "fnc bad(Item i): int { return many(|int m| -> [i]); } # return 0; # E_LIFETIME",
            "fnc bad(Item i): int { return once(|int m| -> { set i.n <- 9; return m; }); } # return 0; # E_BORROW",
            "fnc bad(Item i): int { return once(|int m| -> { val g = |int k| -> i.n + k; return g(m); }); } # return 0; # E_BORROW",
            // Function values have no equality.
            " # val (fnc(int) => int) f = twice; val (fnc(int) => int) g = twice; return f == g ? 1 : 0; # E_FUNCTION_EQUALITY",
            " # val (fnc(int) => int) f = twice; val (fnc(int) => int) g = twice; return f != g ? 1 : 0; # E_FUNCTION_EQUALITY",
            " # val (fnc(int) => int) f = twice; val (fnc(int) => int) g = twice; return f eq g ? 1 : 0; # E_FUNCTION_EQUALITY",
            " # val Option<fnc(int) => int> f = Some(|int n| -> n); val Option<fnc(int) => int> g = Some(|int n| -> n); "
                    + "return f == g ? 1 : 0; # E_FUNCTION_EQUALITY",
    })
    void refused(String declarations, String body, String reason) {
        String code = program(declarations == null ? "" : declarations, body);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(code), code);
        assertTrue(error.getMessage().contains(reason), error.getMessage());
    }
}
