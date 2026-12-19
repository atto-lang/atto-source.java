package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.BuildOptions;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.compiler.TreeShaker;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Differential regression at checked AST and closed-world optimizer boundaries. */
final class LeadingLambdaTypedOptimizerTest {
    private static final String[] FORMS = {
            "|int x| (: int) -> x * 2",
            "<int> |int x| -> x * 2",
            "int • |int x| -> x * 2"
    };

    private static String source(String lambda) {
        return """
                fnc dead(): int { return 99; }
                pub fnc main(): void {
                    const f = %s;
                    stdio.println(f(21));
                    return;
                }
                """.formatted(lambda);
    }

    private static Ast.LambdaExpr mainLambda(Ast.Program program) {
        var main = program.modules().stream()
                .flatMap(m -> m.declarations().stream())
                .filter(Ast.FunctionDecl.class::isInstance)
                .map(Ast.FunctionDecl.class::cast)
                .filter(f -> f.name().equals("main"))
                .findFirst().orElseThrow();
        var binding = assertInstanceOf(Ast.BindingStmt.class, main.body().getFirst());
        return assertInstanceOf(Ast.LambdaExpr.class, binding.initializer());
    }

    @Test void typedAndOptimizedFormsMatchGroupedOracle() {
        Ast.Program expected = OresCompiler.parseAndTypeCheck(source(FORMS[0]));
        var baseline = TreeShaker.shake(expected, BuildOptions.executable());
        assertTrue(baseline.removed(Parser.ROOT_MODULE + ".dead"));
        assertEquals("int", mainLambda(expected).declaredReturnType().name());
        assertEquals("int", mainLambda(baseline.program()).declaredReturnType().name());
        for (String form : FORMS) {
            var checked = OresCompiler.parseAndTypeCheck(source(form));
            assertEquals(mainLambda(expected), mainLambda(checked), form);
            var optimized = OresCompiler.compileForBuild(source(form), BuildOptions.executable());
            assertEquals(baseline.program(), optimized.program(), form);
            assertEquals(baseline.retainedSymbols(), optimized.retainedSymbols(), form);
            assertEquals(baseline.removedSymbols(), optimized.removedSymbols(), form);
            assertEquals("int", mainLambda(optimized.program()).declaredReturnType().name(), form);
            var readmitted = TypeChecker.checkTypesWithDiagnostics(optimized.program(), false);
            OwnershipChecker.check(readmitted.program(), readmitted.shortInferredAliases());
        }
    }

    @Test void optimizerCannotHideInvalidResultEvenInDeadDeclaration() {
        for (String form : new String[]{
                "|int x| (: int) -> true",
                "<int> |int x| -> true",
                "int • |int x| -> true"
        }) {
            String program = """
                    fnc dead(): void { const f = %s; return; }
                    pub fnc main(): void { return; }
                    """.formatted(form);
            assertDoesNotThrow(() -> Parser.parse(program), form);
            assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.compileForBuild(program, BuildOptions.executable()), form);
        }
    }
}
