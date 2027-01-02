package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class DottedCallableTypeAliasTest {
    private static Ast.TypeRef target(String type) {
        var program = Parser.parse("fnc f(): void { const g = <" + type + "> (|| -> 42); return; }");
        var fn = (Ast.FunctionDecl) program.modules().getFirst().declarations().getFirst();
        var binding = (Ast.BindingStmt) fn.body().getFirst();
        return assertInstanceOf(Ast.CastExpr.class, binding.initializer()).targetType();
    }

    @Test void dottedReturnFirstNormalizesToExistingSignature() {
        for (String[] pair : new String[][] {
                {"Fnc<int, (string).>", "(string) => int"},
                {"Fnc<int, ().>", "() => int"},
                {"Fnc<int, (string, bool).>", "(string, bool) => int"},
                {"Fnc<List<int>, (List<string>, bool).>", "(List<string>, bool) => List<int>"},
                {"Fnc<int, ((string) => bool).>", "((string) => bool) => int"},
                {"Function<int, (string).>", "(string) => int"},
                {"Fnc<int, (string value).>", "(string) => int"}
        }) assertEquals(target(pair[1]), target(pair[0]), pair[0]);
    }

    // atto-spec unit-tuple-record-v3: the parenthesized second argument is the parameter list.
    @Test void undottedReturnFirstFormIsTheSameTypeAndSignatureFormsAreUnchanged() {
        assertEquals(target("(string) => int"), target("Fnc<int, (string)>"));
        assertEquals(target("Fnc<int, (string)>"), target("Fnc<int, (string).>"));
        assertEquals(target("(string, bool) => int"), target("Fnc<int, (string, bool)>"));
        assertEquals(target("() => int"), target("Fnc<int, ()>"));
        assertEquals(target("(string) => int"), target("Fnc<int(string)>"));
        assertEquals(target("(int) => ((string) => bool)"), target("Fnc<int, (string). => bool>"));
    }

    @Test void malformedDottedFormsReject() {
        for (String type : new String[]{
                "Fnc<int, (string,).>", "Fnc<int, (string)., bool>", "Fnc<int, (string)..>",
                "Fnc<int, (string.>"
        }) assertThrows(IllegalArgumentException.class, () -> target(type), type);
    }

    @Test void conversionGuestWithDistinctParameterAndResultTypes() throws Exception {
        String program = """
                pub fnc main(): void {
                    const f = <Fnc<int, (bool).>> (|bool x| -> 42);
                    const g = <Fnc<int, ().>> (|| -> 42);
                    const h = <Fnc<int, (int, int).>> (|int x, int y| -> x + y);
                    stdio.println(f(true));
                    stdio.println(g());
                    stdio.println(h(20, 22));
                    return;
                }
                """;
        OwnershipChecker.check(TypeChecker.check(Parser.parse(program)));
        var out = new java.io.ByteArrayOutputStream();
        var guest = org.graalvm.polyglot.Source.newBuilder(OresLanguage.ID, program, "dotted-fnc.ores")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (var ctx = org.graalvm.polyglot.Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(out).build()) { ctx.eval(guest); }
        assertEquals("42\n42\n42", out.toString(java.nio.charset.StandardCharsets.UTF_8).trim().replace("\r", ""));
    }
}
