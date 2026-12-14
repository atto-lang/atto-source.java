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
                "int • |int x| -> x as <bool>",
                "<int> |int x| : int -> x",
                "int • |int x| => int -> x",
                "<int> |int x| -> int { return x; }"
        }) {
            var error = assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                    "fnc f(): void { const g = " + source + "; return; }"), source);
            assertTrue(error.getMessage().contains("duplicate"), error.getMessage());
        }
    }

    @Test
    void leadingGenericAndNestedScopesRetainOwnTypes() {
        var parsed = Parser.parse("""
                fnc f(): void {
                    const a = <List<int>> |int x| -> [x, x * 2];
                    const b = List<int> • |int x| -> [x, x * 2];
                    const c = <Fnc<int, int>> || -> <int> |int y| -> y;
                    return;
                }
                """);
        var fn = (Ast.FunctionDecl) parsed.modules().getFirst().declarations().getFirst();
        for (int i = 0; i < 2; i++) {
            var lambda = assertInstanceOf(Ast.LambdaExpr.class,
                    ((Ast.BindingStmt) fn.body().get(i)).initializer());
            assertEquals("List", lambda.declaredReturnType().name());
            assertEquals("int", lambda.declaredReturnType().arguments().getFirst().name());
        }
        var outer = assertInstanceOf(Ast.LambdaExpr.class,
                ((Ast.BindingStmt) fn.body().get(2)).initializer());
        var inner = assertInstanceOf(Ast.LambdaExpr.class, outer.expressionBody());
        assertEquals("int", inner.declaredReturnType().name());
        assertNotNull(outer.declaredReturnType());
    }

    @Test
    void boundedParserRefinementPreservesResultAndRejectsDuplicates() {
        var types = new String[]{"int", "bool", "List<int>", "List<List<int>>", "Fnc<int, int>"};
        var heads = new String[]{"||", "|int x|"};
        var duplicateTails = new String[]{
                " (: int) -> 1", " : int -> 1", " => int -> 1",
                " -> <int> 1", " -> 1 as <bool>", " -> int { return 1; }"
        };
        for (String type : types) {
            for (String head : heads) {
                var expected = assertInstanceOf(Ast.LambdaExpr.class,
                        initializer(head + " (: " + type + ") -> 1"));
                for (String prefix : new String[]{"<" + type + "> ", type + " • "}) {
                    String leadingHead = prefix + head;
                    var actual = assertInstanceOf(Ast.LambdaExpr.class, initializer(leadingHead + " -> 1"));
                    assertEquals(expected, actual, leadingHead);
                    for (String tail : duplicateTails) {
                        String source = leadingHead + tail;
                        var error = assertThrows(IllegalArgumentException.class, () -> initializer(source), source);
                        assertTrue(error.getMessage().matches(".*duplicate (lambda|value arm) result annotation.*"),
                                error.getMessage());
                    }
                }
            }
        }
        for (String source : new String[]{"x < y", "(x < y)", "x > y", "(x + y)", "x + (y * 2)"}) {
            assertFalse(initializer(source) instanceof Ast.LambdaExpr, source);
        }
    }

    private static Ast.Expr initializer(String expression) {
        var program = Parser.parse("fnc f(int x, int y): void { const g = " + expression + "; return; }");
        var function = (Ast.FunctionDecl) program.modules().getFirst().declarations().getFirst();
        return ((Ast.BindingStmt) function.body().getFirst()).initializer();
    }

    @Test
    void actualGuestLeadingFormsAndPipelinePrecedence() throws Exception {
        String program = """
                pub fnc main(): void {
                    const f = <int> |int x| -> x * 2;
                    const g = int • |int x| -> x + 1;
                    stdio.println(f(21));
                    stdio.println(g(41));
                    stdio.println(20 |> <int> |int x| -> x * 2 |> int • |int y| -> y + 2);
                    return;
                }
                """;
        var checked = TypeChecker.check(Parser.parse(program));
        dev.oreslang.types.OwnershipChecker.check(checked);
        var output = new java.io.ByteArrayOutputStream();
        var guest = org.graalvm.polyglot.Source.newBuilder(OresLanguage.ID, program, "leading-result.ores")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (var ctx = org.graalvm.polyglot.Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            ctx.eval(guest);
        }
        assertEquals("42\n42\n42", output.toString(java.nio.charset.StandardCharsets.UTF_8).trim().replace("\r", ""));
    }
}
