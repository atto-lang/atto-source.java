package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A plain name lends its value (atto-spec language/implicit-argument-borrow-v1.md),
 * also when the name is itself a loan, such as a {@code mut} parameter.
 */
final class ForwardedLoanArgumentTest {
    private static final String PRELUDE = """
            define class Data as
              pub let int x = 20;
              pub let int y = 22;
            end
            define class Reader as
              pub let int n = 1;
              pub read(Data a): int { return a.x + a.y; }
            end
            fnc read(Data a): int { return a.x + a.y; }
            fnc both(Data a, Data b): int { return a.x + b.y; }
            fnc write_second(Data a, mut Data b): int { set b.y <- 1; return a.x; }
            fnc write_first(mut Data a, Data b): int { set a.y <- 1; return b.x; }
            fnc id(rebind Data a): Data { return a; }
            fnc eat(rebind Data a): int { return a.x; }

            """;

    private static String refusal(String source) {
        var parsed = Parser.parse(PRELUDE + source);
        return assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(parsed), source).getMessage();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return read(data);",
            "return read(borrow! data);",
            "return both(data, data);",
            "return both(data, borrow! data);",
            "val reader = new Reader(); return reader.read(data);",
            "val n = read(data); set data.x <- n; return read(data);",
    })
    void aMutParameterCanBeReadThroughItsPlainName(String body) {
        var parsed = Parser.parse(PRELUDE + "fnc process(mut Data data): int { " + body + " }");
        assertDoesNotThrow(() -> TypeChecker.check(parsed));
    }

    @Test
    void aLocalLoanCanBeReadThroughItsPlainName() {
        var parsed = Parser.parse(PRELUDE
                + "fnc process(Data data): int { val loan = borrow! data; return read(loan); }");
        assertDoesNotThrow(() -> TypeChecker.check(parsed));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return write_second(data, borrow! data);",
            "return write_first(borrow! data, data);",
    })
    void aReadAndAWriteOfOneValueConflict(String body) {
        String message = refusal("fnc process(mut Data data): int { " + body + " }");
        assertTrue(message.contains("E_BORROW: ") && message.contains("overlapping mutable borrow arguments"), message);
    }

    @ParameterizedTest
    @ValueSource(strings = { "val kept = id(data); return kept.x;", "val loan = borrow! data; val kept = id(loan); return kept.x;" })
    void aLoanCannotBecomeTheOwner(String body) {
        String message = refusal("fnc process(mut Data data): int { " + body + " }");
        assertTrue(message.contains("is kept by the callable"), message);
    }

    /** A plain class parameter is a read loan, so the function that writes through it is refused. */
    @Test
    void writingThroughAPlainParameterIsRefusedWhereItIsWritten() {
        String message = refusal("""
                fnc write_undeclared(Data a): void { set a.x <- 1; return; }
                fnc process(mut Data data): int { write_undeclared(data); return data.x; }
                """);
        assertTrue(message.contains("E_MUTABILITY"), message);
    }

    private static final String SUM = """
            define class Sum as
              let int total;
              constructor(Data d, int more) { self.total = d.x + d.y + more; }
            end
            """;

    /** The constructor copies numbers out of its argument, so the new object keeps no loan. */
    @Test
    void aConstructorThatOnlyReadsAcceptsALoan() {
        for (String caller : new String[] {
                "fnc make(Data d): Sum { return new Sum(d, 1); }",
                "fnc make(mut Data d): Sum { return new Sum(d, d.x); }"}) {
            var parsed = Parser.parse(PRELUDE + SUM + caller);
            assertDoesNotThrow(() -> TypeChecker.check(parsed), caller);
        }
    }

    @Test
    void aConstructorThatKeepsItsArgumentRefusesALoan() {
        for (String body : new String[] {
                "self.kept = d;", "self.kept = take! d;", "val other = d; self.kept = take! other;"}) {
            String message = refusal("""
                    define class Keep as
                      let Data kept;
                      constructor(Data d) { %s }
                    end
                    fnc make(Data d): Keep { return new Keep(d); }
                    """.formatted(body));
            assertTrue(message.contains("cannot retain borrowed constructor arguments"), message);
        }
    }
}
