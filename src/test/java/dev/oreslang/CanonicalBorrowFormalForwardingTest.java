package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

final class CanonicalBorrowFormalForwardingTest {
    private static final Path ROOT = Path.of("src/test/resources/atto/canonical-formal-forwarding");

    private static String fixture(String name) throws Exception {
        return Files.readString(ROOT.resolve(name + ".atto"));
    }

    @Test void sharedCorpusCompilesAndExecutes() throws Exception {
        for (String name : new String[]{"canonical_formal_forward_implicit", "canonical_formal_forward_explicit", "canonical_formal_two_readers"} ) {
            String text = fixture(name);
            assertNotNull(OresCompiler.parseAndTypeCheck(text), name);
            try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
                assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID,text,name+".atto").build()).asLong(),name);
            }
            System.out.println("JAVA_CANONICAL_FORWARD_PASS|" + name + "|exit=42");
        }
    }

    @Test void sharedCorpusRejectsAuthorityEscalationAndOverlap() throws Exception {
        for (String name : new String[]{"canonical_formal_mutable_escalation", "canonical_formal_read_then_write_conflict"} ) {
            String text = fixture(name);
            // Parse success is required: a spelling failure cannot count.
            assertNotNull(Parser.parse(text),name);
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(text),name);
            String diagnostic = failure.getMessage().toLowerCase(java.util.Locale.ROOT);
            assertTrue(diagnostic.contains("borrow") &&
                    !diagnostic.contains("parse error") &&
                    (diagnostic.contains("mutable") || diagnostic.contains("exclusive") ||
                     diagnostic.contains("mutably") || diagnostic.contains("conflict") ||
                     diagnostic.contains("active") || diagnostic.contains("e_borrow")),
                    failure::getMessage);
            System.out.println("JAVA_CANONICAL_FORWARD_REJECT|" + name + "|" + failure.getMessage());
        }
    }

    @Test void freshOwnedTemporaryCanBeReadBorrowedButCannotEscape() throws Exception {
        String base = """
                define class Box as
                  pub val int value;
                end
                fnc fresh(): Box { return new Box(42); }
                fnc read(Box value): int { return value.value; }
                pub fnc main(): int { return read(fresh()); }
                """;
        assertNotNull(OresCompiler.parseAndTypeCheck(base));
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID,base,"fresh-loan.atto").build()).asLong());
        }
        // A `mut` parameter accepts ownership, so it can also take a fresh value.
        assertNotNull(OresCompiler.parseAndTypeCheck(base.replace("read(Box value)", "read(mut Box value)")));
    }

    @Test void freshReadLoanCannotCrossLaterArgumentSuspension() {
        String source = """
                define class Box as
                  pub val int value;
                end
                fnc fresh(): Box { return new Box(41); }
                fnc read(Box value, int suffix): int { return value.value + suffix; }
                suspends fnc later(): int { rt cooperate; return 1; }
                pub suspends fnc main(): int { return read(fresh(), later()); }
                """;
        assertNotNull(Parser.parse(source));
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(failure.getMessage().contains("E_LOAN_SUSPEND"), failure::getMessage);
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source.replace(
                "return read(fresh(), later());", "val int suffix = later(); return read(fresh(), suffix);")));
    }

    private static Ast.Param param(String type) {
        Ast.Program p = Parser.parse("fnc read(" + type + " data): int { return 42; }");
        return ((Ast.FunctionDecl) p.modules().getFirst().declarations().getFirst()).parameters().getFirst();
    }

    @Test void anAdjacentOperatorIsRefusedAndASeparatedOneIsAComplementType() {
        for (String written : new String[]{"borrow! Data", "borrow! mut Data"}) {
            String message = assertThrows(IllegalArgumentException.class, () -> param(written)).getMessage();
            assertTrue(message.contains("E_SIGNATURE"), message);
        }
        assertNotEquals(param("borrow Data").type(),param("borrow !Data").type());
        assertThrows(IllegalArgumentException.class, () -> param("borrow!! Data"));
    }

    @Test void futureCallbackParameterIsNotAnAcquiredLoanButRealLoansRemainLive() {
        String base = """
                define class Box as
                  pub let int value = 0;
                end
                suspends fnc slow(): void { return; }
                suspends fnc outer(): void {
                  val Fnc<borrow mut Box, void> callback =
                    |borrow mut s| -> void { s.value = 42; return; };
                  MARKER
                  slow();
                  return;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(base.replace("MARKER","")));
        String live = base.replace("MARKER", """
                  val Box box = new Box();
                  val borrow Box loan = borrow! box;
                """);
        var failure=assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(live));
        assertTrue(failure.getMessage().contains("E_LOAN_SUSPEND"),failure::getMessage);
        String rebindable=base.replace("MARKER","").replace("val Fnc<","let Fnc<");
        var rebindFailure=assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(rebindable));
        assertTrue(rebindFailure.getMessage().contains("E_LOAN_SUSPEND"),rebindFailure::getMessage);
    }
}
