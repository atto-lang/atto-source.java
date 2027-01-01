package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

/** An owned String may be bound again; a loaned one may not. */
class StringBindingTransferTest {
    private static String run(String source) throws Exception {
        OresCompiler.parseAndTypeCheck(source);
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, source, "string-transfer.atto").build()).toString();
        }
    }

    @Test void ownedStringKeepsItsTextWhenTheSourceIsRebound() throws Exception {
        assertEquals("3", run("""
                pub fnc main(): int {
                  let String kept = "";
                  let String next = "one";
                  set kept <- next;
                  set next <- "three";
                  if kept eq "one" && next eq "three" do return 3; fi
                  return 0;
                }
                """));
    }

    @Test void loanedStringCannotBeRebound() {
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
                fnc keep(String text): int {
                  let String kept = "";
                  val view = borrow! text;
                  set kept <- view;
                  return 1;
                }
                pub fnc main(): int { val text = "one"; return keep(borrow! text); }
                """));
    }
}
