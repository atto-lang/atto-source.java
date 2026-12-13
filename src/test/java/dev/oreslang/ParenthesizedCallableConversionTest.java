package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ParenthesizedCallableConversionTest {
    private static String binding(String expression) {
        return "fnc f(): void { const g = " + expression + "; return; }";
    }

    private static Ast.Expr initializer(String expression) {
        var parsed = Parser.parse(binding(expression));
        var fn = (Ast.FunctionDecl) parsed.modules().getFirst().declarations().getFirst();
        return ((Ast.BindingStmt) fn.body().getFirst()).initializer();
    }

    @Test void syntaxClassifiesByDelimiterNotTargetType() {
        var leading = assertInstanceOf(Ast.LambdaExpr.class, initializer("<int> |int x| -> x * 2"));
        assertEquals("int", leading.declaredReturnType().name());
        var cast = assertInstanceOf(Ast.CastExpr.class, initializer("<(int) => int> (|int x| -> x * 2)"));
        assertEquals(Ast.CastMode.STATIC_CALLABLE, cast.mode());
        assertNull(assertInstanceOf(Ast.LambdaExpr.class, cast.value()).declaredReturnType());
        var bad = assertInstanceOf(Ast.CastExpr.class, initializer("<int> (|int x| -> x * 2)"));
        assertEquals("int", bad.targetType().name());
        var nested = assertInstanceOf(Ast.CastExpr.class, initializer("<(int) => int> (<int> |int x| -> x * 2)"));
        assertNotNull(assertInstanceOf(Ast.LambdaExpr.class, nested.value()).declaredReturnType());
    }

    @Test void compatibleClosedSignaturesCheck() {
        for (String expression : new String[]{
                "<(int) => int> (|int x| -> x * 2)",
                "<() => int> (|| -> 42)",
                "<(int, int) => int> (|int x, int y| -> x + y)",
                "<(int) => int> (<int> |int x| -> x * 2)"
        }) assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(binding(expression))), expression);
    }

    @Test void incompatibleContractsRejectAfterParsing() {
        for (String expression : new String[]{
                "<int> (|int x| -> x * 2)",
                "<(int, int) => int> (|int x| -> x)",
                "<(int) => string> (|int x| -> x)",
                "<(string) => int> (|int x| -> x)",
                "<(int) => int> (|i8 x| -> x)",
                "<(int) => int> (<i8> |int x| -> x)",
                "<(int) => int> (|mut x| -> x)",
                "<(int) => int> (42)"
        }) {
            var parsed = assertDoesNotThrow(() -> Parser.parse(binding(expression)), expression);
            var failure = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(parsed), expression);
            assertTrue(failure.getMessage().contains("E_PREFIX_CONVERSION"), failure.getMessage());
        }
    }

    @Test void realGuestCallsWholeConvertedValues() throws Exception {
        String program = """
                pub fnc main(): void {
                    const f = <(int) => int> (|int x| -> x * 2);
                    const g = <() => int> (|| -> 42);
                    const h = <(int, int) => int> (|int x, int y| -> x + y);
                    const k = <(int) => int> (<int> |int x| -> x + 1);
                    stdio.println(f(21));
                    stdio.println(g());
                    stdio.println(h(20, 22));
                    stdio.println(k(41));
                    return;
                }
                """;
        var checked = TypeChecker.check(Parser.parse(program));
        OwnershipChecker.check(checked);
        var out = new java.io.ByteArrayOutputStream();
        var guest = org.graalvm.polyglot.Source.newBuilder(OresLanguage.ID, program, "whole-callable.ores")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (var ctx = org.graalvm.polyglot.Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(out).build()) { ctx.eval(guest); }
        assertEquals("42\n42\n42\n42", out.toString(java.nio.charset.StandardCharsets.UTF_8).trim().replace("\r", ""));
    }

    @Test void capabilityAdmissionPreservesOperandPolicy() {
        var policy = dev.oreslang.runtime.IsolatePolicy.untrustedActor();
        var pure = Parser.parse(binding("<(int) => int> (|int x| -> x + 1)"));
        assertDoesNotThrow(() -> dev.oreslang.runtime.CapabilityChecker.check(pure, policy));
        var plain = Parser.parse(binding("|int x| -> { stdio.println(x); return x; }"));
        var wrapped = Parser.parse(binding("<(int) => int> (|int x| -> { stdio.println(x); return x; })"));
        var deniedPlain = assertThrows(SecurityException.class,
                () -> dev.oreslang.runtime.CapabilityChecker.check(plain, policy));
        var deniedWrapped = assertThrows(SecurityException.class,
                () -> dev.oreslang.runtime.CapabilityChecker.check(wrapped, policy));
        assertEquals(deniedPlain.getMessage(), deniedWrapped.getMessage());
    }
}
