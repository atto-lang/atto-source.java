package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A move-only struct field that leaves the function uses up the struct, so it cannot leave twice. */
class StructFieldMoveTest {
    private static String program(String body) {
        return """
                define struct Box as
                  int first;
                  List<int> payload;
                end
                fnc eat(List<int> items): int { return items[0]; }
                fnc whole(Box box): int { return eat(box.payload); }
                fnc open(Box box): List<int> { return box.payload; }
                pub fnc main(): int {
                  const Box b = Box{first: 3, payload: [4]};
                """ + body + "\n}\n";
    }

    private static long run(String body) throws Exception {
        OwnershipChecker.check(TypeChecker.check(Parser.parse(program(body))));
        try (Context context = Context.newBuilder("ores").option("engine.WarnInterpreterOnly", "false").build()) {
            return context.eval(Source.newBuilder("ores", program(body), "box.ores").build()).asLong();
        }
    }

    @Test
    void oneMoveAndAnyNumberOfReadsStayLegal() throws Exception {
        assertEquals(4, run("return eat(b.payload);"));
        assertEquals(4, run("return whole(b);"));
        assertEquals(4, run("const List<int> items = open(b); return items[0];"));
        // A local binding is a view of the field (see OwnershipAndClosureTest), not a move.
        assertEquals(8, run("const List<int> x = b.payload; const List<int> y = b.payload; return x[0] + y[0];"));
        assertEquals(10, run("const int a = b.first; const int c = b.payload[0]; return a + b.first + c;"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return eat(b.payload) + eat(b.payload);",
            "const List<int> x = open(b); return x[0] + eat(b.payload);",
            "const int x = eat(b.payload); return x + whole(b);",
            "let int n = 0; do if b.first eq 3 then set n <- eat(b.payload); fi return n + eat(b.payload);",
            "let int n = 0; for const i of [0, 1] { set n <- n + eat(b.payload); } return n;",
            "const r = .{payload: [4]}; return eat(r.payload) + eat(r.payload);",
            "const Channel<List<int>> c = Channel.new<List<int>>(2); nb writech c, b.payload; nb writech c, b.payload; return 1;"})
    void aSecondOwnerIsRefused(String body) {
        String message = String.valueOf(assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(TypeChecker.check(Parser.parse(program(body)))), body).getMessage());
        assertTrue(message.contains("E_MOVED"), message);
    }

    @Test
    void aBorrowedStructKeepsItsField() {
        String source = """
                define struct Box as
                  List<int> payload;
                end
                fnc eat(List<int> items): int { return items[0]; }
                fnc look(borrow Box box): int { return eat(box.payload); }
                """;
        String message = String.valueOf(assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(TypeChecker.check(Parser.parse(source)))).getMessage());
        assertTrue(message.contains("E_BORROW"), message);
    }
}
