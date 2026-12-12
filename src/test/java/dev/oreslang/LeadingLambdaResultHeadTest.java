package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class LeadingLambdaResultHeadTest {
    private static String program(String expression) {
        return "pub fnc main(): int { const f = " + expression + "; return 0; }";
    }

    @Test
    void approvedLeadingScalarFormsRetainDeclaredTypeAndCheck() {
        for (int edition : new int[]{1, 2}) {
            for (String expression : new String[]{
                    "<int> |int x| -> x * 2",
                    "int • |int x| -> x * 2",
                    "<int> || -> 42",
                    "int • |x: int| -> { return x * 2; }"}) {
                var parsed = Parser.parseVersionedAtto(program(expression), edition);
                var main = (Ast.FunctionDecl) parsed.modules().getFirst().declarations().getFirst();
                var lambda = assertInstanceOf(Ast.LambdaExpr.class,
                        ((Ast.BindingStmt) main.body().getFirst()).initializer());
                assertEquals("int", lambda.declaredReturnType().name());
                assertDoesNotThrow(() -> TypeChecker.check(parsed));
            }
        }
    }

    @Test
    void leadingResultDoesNotAdmitBareHeadsOrDuplicateAnnotations() {
        for (int edition : new int[]{1, 2}) {
            for (String expression : new String[]{
                    "<int> x -> x",
                    "int • x -> x",
                    "<int> |int x| (: int) -> x",
                    "int • |int x| -> <int> x",
                    "<int> |int x| -> x as <int>"}) {
                assertThrows(IllegalArgumentException.class,
                        () -> Parser.parseVersionedAtto(program(expression), edition), expression);
            }
        }
    }

    @Test
    void reverseArrowIsNotALambdaResultHead() {
        for (int edition : new int[]{1, 2}) {
            // '<' followed by unary '-' remains ordinary expression grammar.
            // No reverse-arrow lambda alias or callable type may be manufactured.
            var parsed = Parser.parseVersionedAtto(program("int <- |int x| -> x"), edition);
            var main = (Ast.FunctionDecl) parsed.modules().getFirst().declarations().getFirst();
            var initializer = ((Ast.BindingStmt) main.body().getFirst()).initializer();
            assertInstanceOf(Ast.BinaryExpr.class, initializer);
            assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(parsed));
        }
    }

    @Test
    void declaredResultDoesNotPermitWrongBodyType() {
        for (String expression : new String[]{
                "<int> |int x| -> true",
                "int • |int x| -> true"}) {
            var parsed = Parser.parseVersionedAtto(program(expression), 2);
            assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(parsed), expression);
        }
    }
}
