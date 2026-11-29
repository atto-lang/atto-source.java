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
}
