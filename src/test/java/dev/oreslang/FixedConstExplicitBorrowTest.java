package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class FixedConstExplicitBorrowTest {
    private static final String TYPES = """
            define class FixedLoanCell as pub let int number = 21; end
            define class OtherLoanCell as pub let int number = 21; end
            """;
    @TempDir Path temp;

    private void execute(String name, String body, int expected) throws Exception {
        String text = TYPES + "pub fnc main(): int {\n" + body + "\n}";
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(text));
        Path source = Files.writeString(temp.resolve(name + ".atto"), text);
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithExitStatus(source, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, err);
        assertEquals(expected, result.exitStatus());
        assertEquals("", out.toString(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("", err.toString(java.nio.charset.StandardCharsets.UTF_8));
    }

    private void reject(String body, String expected) {
        String text = TYPES + body;
        assertDoesNotThrow(() -> Parser.parse(text), "must reach semantic checking");
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(text));
        String diagnostic = String.valueOf(failure.getMessage()).toLowerCase(Locale.ROOT);
        assertFalse(diagnostic.matches("(?s).*(unsupported|not implemented|unexpected token|unknown identifier|unknown type).*"), diagnostic);
        assertTrue(diagnostic.matches("(?s).*(" + expected + ").*"), diagnostic);
    }

    @Test void canonicalFixedConstIsScopedReadLoan() throws Exception {
        execute("canonical", """
                const FixedLoanCell v = new FixedLoanCell();
                const FixedLoanCell y = borrow! v;
                return v.number + y.number;
                """, 42);
    }

    @Test void legacyFixedConstMatchesCanonical() throws Exception {
        execute("legacy", """
                const FixedLoanCell v = new FixedLoanCell();
                const FixedLoanCell y = rt borrow v;
                return v.number + y.number;
                """, 42);
    }

    @Test void typedValCompatibility() throws Exception {
        execute("val", """
                const FixedLoanCell v = new FixedLoanCell();
                val FixedLoanCell y = borrow! v;
                return v.number + y.number;
                """, 42);
    }

    @Test void explicitLoanEndsBeforeOwnerTransfer() throws Exception {
        execute("scope", """
                const FixedLoanCell v = new FixedLoanCell();
                let int n = 0;
                block {
                  const FixedLoanCell y = borrow! v;
                  set n <- y.number;
                }
                const FixedLoanCell owned = take! v;
                return n + owned.number;
                """, 42);
    }

    @Test void wrongNominalDoesNotEraseBorrowedType() {
        reject("""
                pub fnc main(): int {
                  const FixedLoanCell v = new FixedLoanCell();
                  const OtherLoanCell y = borrow! v;
                  return y.number;
                }
                """, "initializer for y.*fixedloancell.*otherloancell");
    }

    @Test void readonlyBorrowCannotWrite() {
        reject("""
                pub fnc main(): int {
                  const FixedLoanCell v = new FixedLoanCell();
                  const FixedLoanCell y = borrow! v;
                  y.number = 42;
                  return y.number;
                }
                """, "e_mutability.*immutable borrow|e_borrow.*(mutate|write)");
    }

    @Test void loanCannotTransferOwner() {
        reject("""
                pub fnc main(): int {
                  const FixedLoanCell v = new FixedLoanCell();
                  const FixedLoanCell y = borrow! v;
                  const FixedLoanCell owned = take! y;
                  return owned.number;
                }
                """, "e_borrow.*borrow cannot regain ownership|e_borrow.*requires owned");
    }

    @Test void ownerCannotMoveDuringLiveLoan() {
        reject("""
                pub fnc main(): int {
                  const FixedLoanCell v = new FixedLoanCell();
                  const FixedLoanCell y = borrow! v;
                  const FixedLoanCell owned = take! v;
                  return y.number + owned.number;
                }
                """, "e_borrow.*cannot move.*while.*borrow");
    }

    @Test void loanCannotReturnAsOwned() {
        reject("""
                fnc invalid(): FixedLoanCell {
                  const FixedLoanCell v = new FixedLoanCell();
                  const FixedLoanCell y = borrow! v;
                  return y;
                }
                pub fnc main(): int { return 0; }
                """, "return value has type borrow.*expected named.*fixedloancell|e_lifetime.*borrow|e_borrow.*owned");
    }
}
