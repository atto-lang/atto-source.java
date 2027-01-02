package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A method that hands the object in an Option or a Result to a function uses up that Option or Result. */
final class OptionMapMovesItsReceiverTest {
    private static final String BOX = """
            define class Box as
              pub val int size;
              constructor(int size) { self.size = size; }
            end
            define class Shelf as
              pub val Option<Box> box;
              constructor(Option<Box> box) { self.box = take! box; }
            end
            """;

    private static String refusal(String source) {
        return String.valueOf(assertThrows(RuntimeException.class,
                () -> OresCompiler.parseAndTypeCheck(BOX + source)).getMessage());
    }

    private static String option(String statements) {
        return "pub fnc main(): int {\n  val Option<Box> held = Some(new Box(3));\n" + statements + "\n}\n";
    }

    private static String result(String statements) {
        return "pub fnc main(): int {\n  val Result<Box, string> held = Ok(new Box(3));\n" + statements + "\n}\n";
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "held.map(|Box box| -> box.size)",
        "held.and_then(|Box box| -> Some(box.size))",
        "held.filter(|Box box| -> box.size > 2)",
        "held.ok_or_else(|| -> 7)",
    })
    void anOptionIsGoneAfterTheCall(String call) {
        String refusal = refusal(option("  val first = " + call + ";\n  return held.unwrap().size;"));
        assertTrue(refusal.contains("E_MOVED: use of moved value 'held'"), refusal);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "held.map(|Box box| -> box.size)",
        "held.map_err(|string problem| -> 7)",
        "held.and_then(|Box box| -> Ok(box.size))",
    })
    void aResultIsGoneAfterTheCall(String call) {
        String refusal = refusal(result("  val first = " + call + ";\n  return held.unwrap().size;"));
        assertTrue(refusal.contains("E_MOVED: use of moved value 'held'"), refusal);
    }

    @Test
    void theFunctionCannotReadWhatItIsGiven() {
        String refusal = refusal(option("  return held.map(|Box box| -> box.size + held.unwrap().size).unwrap();"));
        assertTrue(refusal.contains("held"), refusal);
    }

    @Test
    void anArgumentAndAFieldHaveOneOwner() {
        String twice = refusal("fnc size_of(Option<Box> given): int { return given.map(|Box box| -> box.size).unwrap(); }\n"
                + option("  return size_of(held) + size_of(held);"));
        assertTrue(twice.contains("E_MOVED"), twice);
        String field = refusal("pub fnc main(): int {\n  val Shelf shelf = new Shelf(Some(new Box(3)));\n"
                + "  return shelf.box.map(|Box box| -> box.size).unwrap();\n}\n");
        assertTrue(field.contains("E_UNSUPPORTED"), field);
    }

    @Test
    void oneCallAndCopiedValuesAreFine() {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(
                BOX + option("  return held.map(|Box box| -> box.size).unwrap();")));
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(
                BOX + option("  return held.filter(|Box box| -> box.size > 2).map(|Box box| -> box.size).unwrap();")));
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck("""
                pub fnc main(): int {
                  val Option<int> held = Some(3);
                  return held.map(|int n| -> n + 1).unwrap() + held.map(|int n| -> n + 2).unwrap();
                }
                """));
    }
}
