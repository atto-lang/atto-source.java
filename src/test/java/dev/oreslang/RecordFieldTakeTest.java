package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import org.junit.jupiter.api.Test;

/** Each owned field of a plain record may be taken once; the record itself is then gone. */
class RecordFieldTakeTest {
    private static final String RECORD = """
            define class Command as
              pub val int op;
              pub val Bytes a;
              pub val Bytes b;
              pub val Channel<int> done_signal;
            end
            fnc make() -> Command {
              return new Command(1, Bytes.from_string("a"), Bytes.from_string("b"),
                new Channel<int>(1));
            }
            """;

    private static void check(String body) {
        OwnershipChecker.check(Parser.parse(RECORD + "pub fnc main() -> int {\n" + body + "\nreturn 0;\n}\n"));
    }

    private static void rejected(String body) {
        RuntimeException failure = assertThrows(RuntimeException.class, () -> check(body));
        assertTrue(failure.getMessage().contains("moved value") || failure.getMessage().contains("cannot move")
                || failure.getMessage().contains("borrow"), failure.getMessage());
    }

    @Test
    void takesEachFieldOnce() {
        assertDoesNotThrow(() -> check("val c = make(); val a = take! c.a; val b = take! c.b; a.close(); b.close();"));
        assertDoesNotThrow(() -> check("val c = make(); val n = c.op; val b = take! c.b; b.close();"));
    }

    @Test
    void rejectsASecondTakeOfTheSameField() {
        rejected("val c = make(); val a = take! c.a; val again = take! c.a;");
    }

    @Test
    void rejectsOtherUsesAfterATake() {
        rejected("val c = make(); val a = take! c.a; val d = take! c;");
        rejected("val c = make(); val a = take! c.a; val n = c.op;");
        rejected("val c = make(); val d = take! c; val a = take! c.a;");
        rejected("val c = make(); val a = take! c.a; val view = borrow! c.b;");
    }

    @Test
    void rejectsATakeThatABranchOrLoopCouldRepeat() {
        rejected("val c = make(); let int i = 0; while i < 2 do val a = take! c.a; set i <- i + 1; done");
        rejected("val c = make(); val b = take! c.b; let int i = 0; while i < 2 do val a = take! c.a; set i <- i + 1; done");
        rejected("val c = make(); if c.op == 1 do val a = take! c.a; fi val again = take! c.a;");
        rejected("val c = make(); if c.op == 1 do val d = take! c; fi val a = take! c.a;");
    }

    @Test
    void rejectsATakeUnderALiveLoan() {
        rejected("val c = make(); val view = borrow! c.b; val a = take! c.a; val n = view.size;");
    }
}
