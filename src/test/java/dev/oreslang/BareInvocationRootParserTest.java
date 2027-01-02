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

    @Test void positionalExpressionsBeforeLabelsStayAtTheCurrentDepth() {
        for (String[] forms : List.of(
                new String[]{"add a :b", "add(a, :b)"},
                new String[]{"add getA() b: 2", "add(getA(), b: 2)"},
                new String[]{"add a + 1 b=2", "add(a + 1, b=2)"},
                new String[]{"add getA(a: 4) b: 2", "add(getA(a: 4), b: 2)"},
                new String[]{"add (add a: 2 b=2) :b", "add(add(a: 2,b=2), :b)"},
                new String[]{"add a: (add a: 2 b=2) :b", "add(a: add(a: 2,b=2), :b)"})) {
            assertEquals(Parser.parseStrictAtto(source("return " + forms[1] + ";")),
                    Parser.parseStrictAtto(source("return " + forms[0] + "\n")), forms[0]);
        }
        for (String malformed : List.of("add a b==2;", "add a b=;", "add a b: 2 c;",
                "add getA(a: 4);", "add a + 1\nb: 2;")) {
            assertThrows(IllegalArgumentException.class,
                    () -> Parser.parseStrictAtto(source("return " + malformed)), malformed);
        }
    }

    @Test void groupedLeadingPunRequiresAnotherItemToDisambiguateRecords() {
        for (String[] forms : List.of(
                new String[]{"(add :b :a)", "add(:b, :a)"},
                new String[]{"(add :b a: 4)", "add(:b, a: 4)"},
                new String[]{"(add :b a=4)", "add(:b, a=4)"},
                new String[]{"(add :b)", "(add: b)"},
                new String[]{"(add :b, :a)", "(add: b, a: a)"},
                new String[]{"(:b, :a)", "(b: b, a: a)"})) {
            assertEquals(Parser.parseStrictAtto(source("return " + forms[1] + ";")),
                    Parser.parseStrictAtto(source("return " + forms[0] + ";")), forms[0]);
        }
    }

    @Test void sourceUnitRetainsArgumentGaps() {
        for (String unit : List.of("app.atto", "app.ores", "")) {
            assertEquals(Parser.parseSourceUnit(source("return add(40, b=2);"), unit),
                    Parser.parseSourceUnit(source("return add 40 b=2;"), unit));
        }
    }

    @Test void namedLineUsesOrdinaryCallArguments() {
        for (String[] pair : List.of(
                new String[]{"connect host: \"api.com\" port: 443", "connect(host: \"api.com\", port: 443)"},
                new String[]{"connect host=\"api.com\" port=443", "connect(host=\"api.com\", port=443)"},
                new String[]{"connect :host port=443", "connect(:host, port=443)"},
                new String[]{"connect :host :port", "connect(:host, :port)"},
                new String[]{"add a: add(0, 1) + 3 :b", "add(a: add(0, 1) + 3, :b)"},
                new String[]{"add a=x == y b: 2", "add(a=x == y, b: 2)"})) {
            assertEquals(Parser.parseStrictAtto(source(pair[1] + ";")),
                    Parser.parseStrictAtto(source(pair[0] + "\n")), pair[0]);
        }
        assertEquals(Parser.parseStrictAtto(source("return add(a: 1,b: 2)+3;")),
                Parser.parseStrictAtto(source("return (add a: 1 b=2)+3;")));
        for (String bad : List.of("add a=\"x\"b=2;", "add :a 4 :b;", "add a: 4:b;", "add :a, :b;", "add :a b=;",
                "add :a b==2;", "add a=4 a: 2;", "add a: 4 2;", "add a:\n4 :b;", "add :a :b"))
            assertThrows(IllegalArgumentException.class,
                    () -> Parser.parseStrictAtto(source("return " + bad)), bad);
    }
}
