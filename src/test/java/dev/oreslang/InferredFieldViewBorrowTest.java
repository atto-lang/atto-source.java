package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class InferredFieldViewBorrowTest {
    private static final String HEADER = """
            define class Child as pub let int value = 21; end
            define class Parent as pub let mut Child child; end
            fnc child(Parent p): Borrow<Child> { return p.child; }
            fnc update(mut Parent p): void { set p.child.value <- p.child.value + 1; return; }
            pub fnc main(): int {
                val p = new Parent(new Child());
                val view = child(p);
            """;
    private static final String AFTER = """
                val old = view.value;
                update(borrow! p);
                return old + p.child.value - 1;
            }
            """;

    private static void reject(String source, String category) {
        var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(failure.getMessage().contains(category), failure::getMessage);
    }

    @Test void detachedScalarEndsInferredLoanForDirectAndExplicitArgument() throws Exception {
        for (String arg : new String[]{"p", "borrow! p"}) {
            String source = HEADER.replace("child(p)", "child(" + arg + ")") + AFTER;
            OresCompiler.parseAndTypeCheck(source);
            try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
                assertEquals(42, context.eval(Source.newBuilder(OresLanguage.ID, source, "field-view.atto").build()).asInt());
            }
        }
    }

    @Test void laterReadKeepsParentBorrowed() {
        reject(HEADER + "update(borrow! p); return view.value; }", "E_BORROW");
        reject(HEADER + "val old = view.value; update(borrow! p); return view.value + old; }", "E_BORROW");
        reject(HEADER + "val moved = take! p; return view.value; }", "E_BORROW");
    }

    @Test void parentWriteRequiresSeparateFieldPermission() {
        reject(HEADER.replace("let mut Child", "let Child") + AFTER, "E_MUTABILITY");
    }

    @Test void viewDoesNotConveyWriteOrTakeAuthority() {
        reject(HEADER + "set view.value <- 2; return view.value; }", "E_MUTABILITY");
        reject(HEADER + "val child_copy = take! view; return child_copy.value; }", "E_BORROW");
    }

    @Test void temporaryOwnerCannotBackStoredView() {
        reject(HEADER.replace("child(p)", "child(new Parent(new Child()))") + AFTER, "E_LIFETIME");
    }
}
