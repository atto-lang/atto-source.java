package dev.oreslang;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** Real strict-source parser AST equivalence; guest/type/ownership qualification is separate. */
final class BareInvocationRootParserTest {
    private static String source(String body) {
        return "fnc add(a: int,b: int): int { return a+b; } pub fnc main(): int { " + body + " }";
    }

    @Test void directRootAndGroupAreExactlyOrdinaryCallAst() {
        var control = Parser.parseStrictAtto(source("return add(40,2);"));
        for (String body : List.of("return add 40,2;", "return add\n40,\n2;",
                                   "return (add 40,2);", "return add /*gap*/ 40,2;"))
            assertEquals(control, Parser.parseStrictAtto(source(body)), body);
        assertEquals(Parser.parseStrictAtto(source("val x = add(40,2); return x;")),
                Parser.parseStrictAtto(source("val x = add 40,2; return x;")));
        assertEquals(Parser.parseStrictAtto(source("return add(40,2)+1;")),
                Parser.parseStrictAtto(source("return (add 40,2)+1;")));
    }

    @Test void explicitBoundariesAreRequired() {
        for (String body : List.of("return add 40,2", "return add 40,2\nreturn 0;",
                                   "return add 40,2 /* ; */", "return add 40,,2;",
                                   "return add(add 40,2,0);"))
            assertThrows(IllegalArgumentException.class,
                    () -> Parser.parseStrictAtto(source(body)), body);
    }

    @Test void receiverSyntaxAndOrdinaryArithmeticStayDistinct() {
        String prefix = "pub fnc main(): int { ";
        assertEquals(Parser.parseStrictAtto(prefix + "return counter.call(41); }"),
                Parser.parseStrictAtto(prefix + "return counter.call 41; }"));
        assertThrows(IllegalArgumentException.class,
                () -> Parser.parseStrictAtto(prefix + "return counter.call 41 }"));
        assertEquals(Parser.parseStrictAtto(prefix + "return (counter.call) - 8; }"),
                Parser.parseStrictAtto(prefix + "return counter.call - 8; }"));
        assertThrows(IllegalArgumentException.class,
                () -> Parser.parseStrictAtto(prefix + "return Actor.pipe 1,2; }"));
    }
}
