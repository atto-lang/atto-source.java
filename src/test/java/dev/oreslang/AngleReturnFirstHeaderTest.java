package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class AngleReturnFirstHeaderTest {
    @Test
    void receiverlessEntrypointsAndClassMethodsNormalize() {
        for (String separator : new String[]{"", " <-", " •"}) {
            for (String marker : new String[]{"", "mtd "}) {
                String source = """
                    define class C as
                        pub %s<int>%s answer() { return 42; }
                    end
                    pub %s<int>%s main() { return new C().answer(); }
                    """.formatted(marker, separator, marker, separator);
                assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(source)), source);
            }
        }
    }

    @Test
    void nominalContractRequirementsAcceptAllWrappedForms() {
        for (String kind : new String[]{"interface", "trait"}) {
            for (String separator : new String[]{"", " <-", " •"}) {
                for (String marker : new String[]{"", "mtd "}) {
                    String source = "define " + kind + " Required as " + marker
                            + "<int>" + separator + " answer(); end";
                    assertDoesNotThrow(() -> Parser.parse(source), source);
                }
            }
        }
    }

    @Test
    void nestedTypeClosingsAndPostNameGenericBindersStayDistinct() {
        for (String sep : new String[]{"", " <-", " •"}) {
            String source = "pub <Option<Option<int>>>" + sep
                    + " nested() { return Some(Some(42)); }";
            Ast.Program p = Parser.parse(source);
            Ast.FunctionDecl f = assertInstanceOf(Ast.FunctionDecl.class,
                    p.modules().getFirst().declarations().getFirst());
            assertEquals("nested", f.name());
            assertEquals("Option", f.returnType().name());
            assertEquals("Option", f.returnType().arguments().getFirst().name());
            assertDoesNotThrow(() -> Parser.parse("pub <T>" + sep
                    + " identity<T>(T value) { return value; }"));
        }
    }

    @Test
    void malformedWrappersAndNewActorLifecycleFormsFailClosed() {
        for (String head : new String[]{"<> f()", "<int,string> f()", "<int> <- • f()",
                "<int> • <- f()", "<int> <- <- f()", "<int> f(): int",
                "<int> f() -> int", "<Option<int> f()"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> Parser.parse("pub " + head + " { return 42; }"), head);
        }
        for (String hook : new String[]{"tear_down", "handle_state", "on_panic", "receive"}) {
            for (String sep : new String[]{"", " <-", " •"}) {
                String source = "define actor A as mtd <void>" + sep + " " + hook
                        + "() { return; } end";
                assertThrows(IllegalArgumentException.class, () -> Parser.parse(source), source);
            }
        }
    }

    @Test
    void contextualMtdCallableNameAndTypeRemainDistinct() {
        assertDoesNotThrow(() -> Parser.parse("""
            define class C as
                pub mtd(): int { return 42; }
                pub mtd_generic<T>(T v): T { return v; }
            end
            """));
        assertDoesNotThrow(() -> Parser.parse("define interface I as int mtd; mtd(): int; end"));
    }
}
