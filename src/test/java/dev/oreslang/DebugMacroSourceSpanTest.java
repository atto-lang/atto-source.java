package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.MacroExpansionPlanner;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class DebugMacroSourceSpanTest {
    private static Ast.Expr returned(Ast.Program p) {
        Ast.FunctionDecl fn = p.modules().stream()
                .flatMap(m -> m.declarations().stream())
                .filter(Ast.FunctionDecl.class::isInstance)
                .map(Ast.FunctionDecl.class::cast)
                .filter(f -> f.name().equals("main")).findFirst().orElseThrow();
        return assertInstanceOf(Ast.ReturnStmt.class, fn.body().getFirst()).value();
    }

    private static Ast.MacroInvocationExpr invocation(Ast.Expr e) {
        return assertInstanceOf(Ast.MacroInvocationExpr.class, e);
    }

    private static Ast.MacroSyntaxExprArgument operand(Ast.MacroInvocationExpr e) {
        return assertInstanceOf(Ast.MacroSyntaxExprArgument.class, e.arguments().getFirst());
    }

    private static void exact(String source, Ast.SourceTextSpan span, String expected) {
        assertNotNull(span);
        assertEquals(expected, source.substring(span.startOffset(), span.endOffset()));
        int lineStart = source.lastIndexOf('\n', span.startOffset() - 1) + 1;
        assertEquals(source.codePointCount(lineStart, span.startOffset()) + 1, span.column());
        assertEquals(1 + source.substring(0, span.startOffset()).chars().filter(c -> c == '\n').count(), span.line());
    }

    @Test void nestedInvocationsHaveIndependentExactRanges() {
        String source = "pub fnc main() -> int {\r\n  return expand! dbg(syntax expr expand! dbg(syntax expr 20 + 1) * 2);\r\n}";
        Ast.MacroInvocationExpr outer = invocation(returned(Parser.parse(source)));
        Ast.MacroSyntaxExprArgument outerArg = operand(outer);
        Ast.BinaryExpr product = assertInstanceOf(Ast.BinaryExpr.class, outerArg.expression());
        Ast.MacroInvocationExpr inner = invocation(product.left());
        exact(source, outer.sourceSpan(), "expand! dbg(syntax expr expand! dbg(syntax expr 20 + 1) * 2)");
        exact(source, outerArg.sourceSpan(), "expand! dbg(syntax expr 20 + 1) * 2");
        exact(source, inner.sourceSpan(), "expand! dbg(syntax expr 20 + 1)");
        exact(source, operand(inner).sourceSpan(), "20 + 1");
        assertEquals(10, outer.sourceSpan().column());
        assertEquals(34, inner.sourceSpan().column());
    }

    @Test void unicodeColumnsAndCommentsRetainOriginalSource() {
        String source = "pub fnc main() -> int { /*😀*/ return expand! dbg(syntax expr 20 /* keep */ + 22); }";
        Ast.MacroInvocationExpr e = invocation(returned(Parser.parse(source)));
        exact(source, e.sourceSpan(), "expand! dbg(syntax expr 20 /* keep */ + 22)");
        exact(source, operand(e).sourceSpan(), "20 /* keep */ + 22");
        assertEquals(source.indexOf("expand!") - 1, e.sourceSpan().column() - 1);
    }

    @Test void stringOperandRangeUsesRawSpellingNotDecodedValue() {
        String source = "pub fnc main() -> string { return expand! dbg(syntax expr \"a\\n😀\"); }";
        Ast.MacroInvocationExpr e = invocation(returned(Parser.parse(source)));
        exact(source, operand(e).sourceSpan(), "\"a\\n😀\"");
        assertEquals("a\n😀", assertInstanceOf(Ast.LiteralExpr.class, operand(e).expression()).value());
    }

    @Test void zeroArgumentAndQualifiedFormsRetainInvocationRange() {
        String source = "pub fnc main() -> int { return expand! dbg(); }";
        Ast.MacroInvocationExpr marker = invocation(returned(Parser.parse(source)));
        assertTrue(marker.arguments().isEmpty());
        exact(source, marker.sourceSpan(), "expand! dbg()");
        String qualified = "pub fnc main() -> int { return expand! core.dbg(syntax expr 42); }";
        Ast.MacroInvocationExpr e = invocation(returned(Parser.parse(qualified)));
        assertEquals("core.dbg", e.name());
        exact(qualified, operand(e).sourceSpan(), "42");
    }

    @Test void unrelatedMacrosOrdinaryCallsAndLegacyFormsDoNotGainRanges() {
        String ordinary = "pub fnc main() -> int { return dbg(42); }";
        assertInstanceOf(Ast.CallExpr.class, returned(Parser.parse(ordinary)));
        Ast.MacroInvocationExpr other = invocation(returned(Parser.parse(
                "pub fnc main() -> int { /*dbg*/ return expand! other(syntax expr 42); }")));
        assertNull(other.sourceSpan());
        assertNull(operand(other).sourceSpan());
        Ast.MacroInvocationExpr legacy = invocation(returned(Parser.parse(
                "pub fnc main() -> int { return dbg!(syntax expr 42); }")));
        assertNull(legacy.sourceSpan());
        assertNull(operand(legacy).sourceSpan());
    }

    @Test void sourceEntryPointsCaptureButExternalTokensCannotInventProvenance() {
        String source = "pub fnc main() -> int { return expand! dbg(syntax expr 42); }";
        exact(source, invocation(returned(Parser.parseStrictAtto(source))).sourceSpan(), "expand! dbg(syntax expr 42)");
        exact(source, operand(invocation(returned(Parser.parseWithWarnings(source).program()))).sourceSpan(), "42");
        Ast.MacroInvocationExpr synthetic = invocation(returned(new Parser(new Lexer(source).scan()).parseProgram()));
        assertNull(synthetic.sourceSpan());
        assertNull(operand(synthetic).sourceSpan());
    }

    @Test void malformedOperandAndInvalidRangesReject() {
        assertThrows(IllegalArgumentException.class, () ->
                Parser.parse("pub fnc main() -> int { return expand! dbg(syntax expr ); }"));
        assertThrows(IllegalArgumentException.class, () -> new Ast.SourceTextSpan(-1, 2, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Ast.SourceTextSpan(2, 2, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Ast.SourceTextSpan(0, 2, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new Ast.SourceTextSpan(0, 2, 1, 0));
    }

    @Test void candidateBuiltinFailsClosedBeforeExecutableLowering() {
        for (String expression : new String[] {
                "expand! dbg()", "expand! dbg(syntax expr 42)",
                "expand! core.dbg(syntax expr 42)"}) {
            String source = "pub fnc main() -> int { return " + expression + "; }";
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(source));
            assertTrue(failure.getMessage().contains("DBG_LOWERING_UNAVAILABLE"), failure::toString);
        }
    }

    @Test void invalidBuiltinArgumentKindsAndArityHaveSpecificDiagnostics() {
        String[] operands = {"expand! dbg(const 42)", "expand! dbg(syntax expr 21, syntax expr 2)"};
        String[] codes = {"DBG_MACRO_ARGUMENT_KIND", "DBG_MACRO_ARITY"};
        for (int i = 0; i < operands.length; i++) {
            String source = "pub fnc main() -> int { return " + operands[i] + "; }";
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> MacroExpansionPlanner.plan(Parser.parse(source)));
            assertTrue(failure.getMessage().contains(codes[i]), failure::toString);
        }
    }

    @Test void existingUserMacroAndOrdinaryFunctionAreNotReclassifiedAsBuiltin() {
        String userMacro = """
                define macro dbg(Syntax<Expr> value) -> Syntax<Expr> { return value; }
                pub fnc main() -> int { return expand! dbg(syntax expr 42); }
                """;
        assertEquals(1, MacroExpansionPlanner.plan(Parser.parse(userMacro)).workItems().size());
        String ordinaryFunction = """
                fnc dbg(int value) -> int { return value; }
                pub fnc main() -> int { return dbg(42); }
                """;
        assertFalse(MacroExpansionPlanner.plan(Parser.parse(ordinaryFunction)).hasInvocations());
    }
}
