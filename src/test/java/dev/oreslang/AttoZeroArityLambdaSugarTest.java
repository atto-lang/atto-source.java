package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class AttoZeroArityLambdaSugarTest {
    private static String source(String declaration) {
        return "pub fnc main(): int { " + declaration + "; return 42; }";
    }

    private static Ast.BindingStmt binding(Ast.Program program) {
        var main = (Ast.FunctionDecl) program.modules().getFirst().declarations().getFirst();
        return assertInstanceOf(Ast.BindingStmt.class, main.body().getFirst());
    }

    @Test
    void allHeadsNormalizeToExistingClosureNodes() {
        for (int edition : new int[] {1, 2}) {
            var expression = binding(Parser.parseVersionedAtto(source("const v = || -> 42"), edition)).initializer();
            var block = binding(Parser.parseVersionedAtto(source("const v = || -> { return 42; }"), edition)).initializer();
            for (String head : new String[] {"-> 42", "-> { return 42; }",
                    "|| { return 42; }", "{ -> return 42; }"}) {
                var node = assertInstanceOf(Ast.LambdaExpr.class,
                        binding(Parser.parseVersionedAtto(source("const v = " + head), edition)).initializer());
                assertTrue(node.parameters().isEmpty(), head);
                assertEquals(head.equals("-> 42") ? expression : block, node, head);
            }
        }
    }

    @Test
    void standaloneStringInferenceAndGroupedCallableTypes() {
        for (int edition : new int[] {1, 2}) {
            String inferred = "pub fnc main(): int { const v = -> \"foo\"; val String result = v(); return 42; }";
            assertDoesNotThrow(() -> TypeChecker.check(Parser.parseVersionedAtto(inferred, edition)));
            for (String type : new String[] {"(). -> String", "(). => String",
                    "||. -> String", "||. => String"}) {
                String typed = "pub fnc main(): int { const (" + type + ") v = -> \"foo\"; val String result = v(); return 42; }";
                var program = Parser.parseVersionedAtto(typed, edition);
                assertTrue(assertInstanceOf(Ast.LambdaExpr.class, binding(program).initializer()).parameters().isEmpty());
                assertDoesNotThrow(() -> TypeChecker.check(program), type);
            }
        }
    }

    @Test
    void callbacksInArgumentsAndDeferAreAdmittedByParser() {
        for (String head : new String[] {"-> work()", "-> { work(); }",
                "|| { work(); }", "{ -> work(); }"}) {
            for (int edition : new int[] {1, 2}) {
                assertDoesNotThrow(() -> Parser.parseVersionedAtto(
                        "pub fnc main(): int { val v = schedule(" + head + "); defer(" + head + "); return 42; }",
                        edition), head);
            }
        }
    }

    @Test
    void rejectMissingBodiesAndArrowlessParameterizedHeads() {
        for (int edition : new int[] {1, 2}) {
            for (String head : new String[] {"->", "|| 42", "|x| { return x; }"}) {
                assertThrows(IllegalArgumentException.class, () -> Parser.parseVersionedAtto(
                        source("val v = " + head), edition), head);
            }
        }
    }

    @Test
    void infixBooleanOrStillParsesAsAnExpression() {
        var expr = binding(Parser.parseVersionedAtto(source("val v = false || true"), 2)).initializer();
        assertInstanceOf(Ast.BinaryExpr.class, expr);
    }
}
