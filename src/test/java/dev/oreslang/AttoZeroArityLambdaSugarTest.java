package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.nodes.OresEvalRootNode;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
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

    @Test
    void executesAllZeroAritySpellingsAndDelayedDeferInRealGuest() throws Exception {
        String guest = """
                fnc message(): String {
                    stdio.println("invoke");
                    return "foo";
                }
                pub fnc main(): int {
                    const a = -> "foo";
                    const ((). -> String) b = -> "foo";
                    const c = -> { return "foo"; };
                    const d = || { return "foo"; };
                    const e = { -> return "foo"; };
                    const f = || -> "foo";
                    val delayed = -> message();
                    stdio.println("before");
                    stdio.println(a() + b() + c() + d() + e() + f());
                    stdio.println(delayed());
                    stdio.println(delayed());
                    defer(-> stdio.println("first"));
                    defer(-> { stdio.println("second"); });
                    defer(|| { stdio.println("third"); });
                    defer({ -> stdio.println("fourth"); });
                    stdio.println("body");
                    return 42;
                }
                """;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).out(out).build()) {
            var entry = context.parse(Source.newBuilder(OresLanguage.ID, guest, "zero-arity-lambdas.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build());
            assertEquals(42, entry.execute(OresEvalRootNode.INVOKE_PUBLIC_COMMAND, "main").asInt());
        }
        assertEquals("before\nfoofoofoofoofoofoo\ninvoke\nfoo\ninvoke\nfoo\nbody\nfourth\nthird\nsecond\nfirst\n",
                out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void zeroArityIsNotOneUnitOrIntegerArgument() {
        for (String argument : new String[] {"1", "()"}) {
            String source = "pub fnc main(): int { const v = -> 42; return v(" + argument + "); }";
            var program = Parser.parseVersionedAtto(source, 2);
            assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(program), argument);
        }
    }

    @Test
    void typedLambdaHeadersPreserveBodyKindAndStaticResult() {
        for (String head : new String[] {"-> <int> 42", "-> int { return 42; }",
                "-> <int> { return 42; }"}) {
            var program = Parser.parseVersionedAtto(source("const v = " + head), 2);
            var lambda = assertInstanceOf(Ast.LambdaExpr.class, binding(program).initializer());
            assertEquals("int", lambda.declaredReturnType().name(), head);
            assertTrue(lambda.parameters().isEmpty(), head);
            assertDoesNotThrow(() -> TypeChecker.check(program), head);
        }
        var program = Parser.parseVersionedAtto(source("const v = |int x| -> <int> x + 1"), 2);
        var lambda = assertInstanceOf(Ast.LambdaExpr.class, binding(program).initializer());
        assertEquals(1, lambda.parameters().size());
        assertEquals("int", lambda.declaredReturnType().name());
        assertDoesNotThrow(() -> TypeChecker.check(program));
    }

    @Test
    void groupedAnnotationPreservesOrdinaryGroupingAndImperativeBody() {
        var grouped = Parser.parseVersionedAtto(source("const v = -> (20 + 22)"), 2);
        var value = assertInstanceOf(Ast.LambdaExpr.class, binding(grouped).initializer());
        assertNull(value.declaredReturnType());
        assertNotNull(value.expressionBody());
        for (String head : new String[] {"-> <void> do if true then return; fi",
                "-> (void) do if true then return; fi"}) {
            var p = Parser.parseVersionedAtto(source("val v = " + head), 2);
            var lambda = assertInstanceOf(Ast.LambdaExpr.class, binding(p).initializer());
            assertEquals("void", lambda.declaredReturnType().name());
            assertNull(lambda.expressionBody());
            assertInstanceOf(Ast.IfStmt.class, lambda.blockBody().getFirst());
            assertDoesNotThrow(() -> TypeChecker.check(p), head);
        }
    }

    @Test
    void explicitAnnotationRejectsWrongTypesAndNonvoidFallthrough() {
        for (String head : new String[] {"-> <int> \"foo\"",
                "-> <int> do if true then return; fi",
                "-> (int) do if true then return; fi"}) {
            var p = Parser.parseVersionedAtto(source("val v = " + head), 2);
            assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(p), head);
        }
        for (String head : new String[] {"-> <int 42", "-> <int>"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> Parser.parseVersionedAtto(source("val v = " + head), 2), head);
        }
    }

    @Test
    void allFiveExplicitAnnotationStylesExecuteTheSameGuestResult() throws Exception {
        for (String head : new String[] {"|int x| : int -> x + 1",
                "|int x| => int -> x + 1", "|int x| -> <int> x + 1",
                "|int x| -> (int) x + 1", "|int x| -> int { return x + 1; }"}) {
            String guest = "pub fnc main(): int { const v = " + head + "; return v(41); }";
            for (int edition : new int[] {1, 2}) {
                var program = Parser.parseVersionedAtto(guest, edition);
                var lambda = assertInstanceOf(Ast.LambdaExpr.class, binding(program).initializer());
                assertEquals("int", lambda.declaredReturnType().name(), head);
                assertEquals(1, lambda.parameters().size(), head);
                assertDoesNotThrow(() -> TypeChecker.check(program), head);
            }
            try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build()) {
                var entry = context.parse(Source.newBuilder(OresLanguage.ID, guest, "typed-lambda.atto")
                        .mimeType(OresLanguage.MIME_TYPE).build());
                assertEquals(42, entry.execute(OresEvalRootNode.INVOKE_PUBLIC_COMMAND, "main").asInt(), head);
            }
        }
    }

    @Test
    void parenthesizedResultSupportsNullaryExpressionsAndBlocks() {
        for (String head : new String[] {"-> (int) 42", "-> (int) { return 42; }",
                "-> (String) \"foo\""}) {
            var program = Parser.parseVersionedAtto(source("const v = " + head), 2);
            var lambda = assertInstanceOf(Ast.LambdaExpr.class, binding(program).initializer());
            assertTrue(lambda.parameters().isEmpty(), head);
            assertNotNull(lambda.declaredReturnType(), head);
            assertDoesNotThrow(() -> TypeChecker.check(program), head);
        }
        var mismatch = Parser.parseVersionedAtto(source("val v = -> (int) \"foo\""), 2);
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(mismatch));
    }

    @Test
    void groupedValuesKeepPostfixInfixAndStatementBoundaries() {
        for (String head : new String[] {"-> (x + y)", "-> (x) + 1",
                "-> (factory)(42)", "-> (items)[0]", "-> (item).value"}) {
            var program = Parser.parseVersionedAtto(source("val v = " + head), 2);
            var lambda = assertInstanceOf(Ast.LambdaExpr.class, binding(program).initializer());
            assertNull(lambda.declaredReturnType(), head);
            assertNotNull(lambda.expressionBody(), head);
        }
        assertThrows(IllegalArgumentException.class, () ->
                Parser.parseVersionedAtto(source("val v = -> (1 + 2) 42"), 2));
    }
}
