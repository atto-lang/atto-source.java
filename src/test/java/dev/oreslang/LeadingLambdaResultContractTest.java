package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class LeadingLambdaResultContractTest {
    @Test
    void approvedLeadingFormsNormalizeToExplicitResult() {
        for (String source : new String[]{
                "<int> |int x| -> x * 2",
                "int • |int x| -> x * 2",
                "|int x| (: int) -> x * 2",
                "|int x| -> <int> x * 2",
                "|int x| -> x * 2 as <int>"
        }) {
            var parsed = Parser.parse("fnc f(): void { const g = " + source + "; return; }");
            var fn = (Ast.FunctionDecl) parsed.modules().getFirst().declarations().getFirst();
            var lambda = assertInstanceOf(Ast.LambdaExpr.class,
                    ((Ast.BindingStmt) fn.body().getFirst()).initializer(), source);
            assertNotNull(lambda.declaredReturnType(), source);
            assertEquals("int", lambda.declaredReturnType().name(), source);
            assertDoesNotThrow(() -> TypeChecker.check(parsed), source);
        }
    }

    @Test
    void leadingResultCannotBeSilentlyOverwritten() {
        for (String source : new String[]{
                "<int> |int x| (: int) -> x",
                "int • |int x| -> <int> x",
                "<int> |int x| -> x as <int>",
                "int • |int x| -> x as <bool>"
        }) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                    "fnc f(): void { const g = " + source + "; return; }"), source);
        }
    }
}
