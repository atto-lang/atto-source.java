package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import org.junit.jupiter.api.Test;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

final class UnifiedLambdaSwitchResultTest {
    @Test
    void scalarSwitchSpellingEquivalenceExecutes() throws Exception {
        String program = """
                fnc classify(int n): int {
                    return switch n over
                        case -1 (: int) -> 41,
                        case 0 (=> int) -> 41,
                        case 1 -> <int> 41,
                        case 2 -> 40 + 1 as <int>,
                        default -> { return 41; } as <int>
                    end;
                }
                pub fnc main(): void {
                    stdio.println(classify(-1) + 1);
                    stdio.println(classify(0) + 1);
                    stdio.println(classify(1) + 1);
                    stdio.println(classify(2) + 1);
                    stdio.println(classify(3) + 1);
                    return;
                }
                """;
        var typed = TypeChecker.check(Parser.parse(program));
        OwnershipChecker.check(typed);
        var output = new ByteArrayOutputStream();
        var guest = Source.newBuilder(OresLanguage.ID, program, "typed-switch-result.ores")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context ctx = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            ctx.eval(guest);
        }
        assertEquals("42\n42\n42\n42\n42",
                output.toString(StandardCharsets.UTF_8).trim().replace("\r", ""));
    }

    @Test
    void scalarSwitchRetainsLabelAndDefaultChecks() {
        for (String arms : new String[]{
                "case 0 (: int) -> 1, case 0 (=> int) -> 2, default -> 0",
                "case 1 + 1 (: int) -> 1, default -> 0",
                "case 0 (: int) -> 1",
                "default (: int) -> 0, case 1 -> 1",
                "case 0 (: int) -> <int> 1, default -> 0",
                "case 0 -> 1 as <int> as <int>, default -> 0"
        }) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                    "fnc f(int n): int { return switch n over " + arms + " end; }"), arms);
        }
        var parsed = assertDoesNotThrow(() -> Parser.parse("""
                fnc f(int n): int {
                    return switch<int> n over
                        case 0 (: bool) -> true,
                        default -> 0
                    end;
                }
                """));
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(parsed));
    }

    @Test
    void explicitListResultAndScalarLambdaSpellingsRetainDeclaredTypes() {
        var parsed = Parser.parse("""
                fnc f(): void {
                    const a = |int x| (: List<int>) -> [x, x * 2];
                    const b = |x: int| (=> List<int>) -> [x, x * 2];
                    const c = |int x| -> <List<int>> [x, x * 2];
                    const d = |int x| -> [x, x * 2] as <List<int>>;
                    const e = |int x| -> { return [x, x * 2]; } as <List<int>>;
                    const g = || (: int) -> 42;
                    return;
                }
                """);
        var fn = (Ast.FunctionDecl) parsed.modules().getFirst().declarations().getFirst();
        for (int i = 0; i < 5; i++) {
            var lambda = assertInstanceOf(Ast.LambdaExpr.class,
                    ((Ast.BindingStmt) fn.body().get(i)).initializer());
            assertEquals("List", lambda.declaredReturnType().name());
            assertEquals("int", lambda.declaredReturnType().arguments().getFirst().name());
        }
        assertDoesNotThrow(() -> TypeChecker.check(parsed));
    }

    @Test
    void lambdaResultAscriptionRejectsDuplicatesAndMalformedClauses() {
        for (String lambda : new String[]{
                "|int x| (: int) -> <int> x",
                "|int x| (=> int) -> x as <int>",
                "|int x| -> x as <int> as <int>",
                "|int x| (: ) -> x",
                "|int x| -> x as <int"
        }) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                    "fnc f(): void { const g = " + lambda + "; return; }"), lambda);
        }
    }
}
