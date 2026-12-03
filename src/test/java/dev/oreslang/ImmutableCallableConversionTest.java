package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ImmutableCallableConversionTest {
    private static String program(String body) {
        return "pub fnc main(): void { " + body + " return; }";
    }
    private static void check(String body) {
        OwnershipChecker.check(TypeChecker.check(Parser.parse(program(body))));
    }

    @Test void provenInferredConstBindingsCheck() {
        check("const f = |int x| -> x * 2; const g = <(int) => int> (f);");
        check("const f = || -> 42; const g = <() => int> (f);");
        check("const f = |bool x| -> x; const g = <(bool) => bool> (f);");
        check("const f = |string x| -> x; const g = <(string) => string> (f);");
    }

    @Test void erasedAndUnprovenContractsReject() {
        for (String body : new String[]{
                "const f = |i8 x| -> x; const g = <(int) => int> (f);",
                "const f = <i8> |int x| -> x; const g = <(int) => int> (f);",
                "const f = |int x| -> x; const g = <(bool) => int> (f);",
                "const f = |int x| -> x; const g = <(int) => string> (f);",
                "let f = |int x| -> x; const g = <(int) => int> (f);",
                "const n = 42; const f = |int x| -> n; const g = <(int) => int> (f);",
                "const f = |int x| -> x; const alias = f; const g = <(int) => int> (alias);",
                "const f = 42; const g = <(int) => int> (f);"
        }) {
            var failure = assertThrows(IllegalArgumentException.class, () -> check(body), body);
            assertTrue(failure.getMessage().contains("E_PREFIX_CONVERSION"), failure.getMessage());
        }
    }

    @Test void outerBindingDoesNotAuthorizeAnotherScope() {
        String body = "const f = |int x| -> x; if true then const f = 42; const g = <(int) => int> (f); fi";
        var shadowed = assertThrows(IllegalArgumentException.class, () -> check(body));
        assertTrue(shadowed.getMessage().contains("E_PREFIX_CONVERSION"), shadowed.getMessage());
        String nested = "const f = |int x| -> x; if true then const g = <(int) => int> (f); fi";
        var failure = assertThrows(IllegalArgumentException.class, () -> check(nested));
        assertTrue(failure.getMessage().contains("E_PREFIX_CONVERSION"), failure.getMessage());
    }

    @Test void conversionDoesNotGrantImplicitCopyOfOwnedCallable() {
        String body = "const f = |int x| -> x * 2; const g = <(int) => int> (f); stdio.println(f(21));";
        var failure = assertThrows(IllegalArgumentException.class, () -> check(body));
        assertTrue(failure.getMessage().contains("E_MOVED"), failure.getMessage());
    }

    @Test void actualGuestCallsOriginalBeforeTransferAndConvertedAfterTransfer() throws Exception {
        String source = program("""
                const f = |int x| -> x * 2;
                stdio.println(f(21));
                const g = <(int) => int> (f);
                stdio.println(g(21));
                const n = || -> 42;
                const m = <() => int> (n);
                stdio.println(m());
                """);
        var out = new java.io.ByteArrayOutputStream();
        var guest = org.graalvm.polyglot.Source.newBuilder(OresLanguage.ID, source, "immutable-callable.ores")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (var ctx = org.graalvm.polyglot.Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(out).build()) { ctx.eval(guest); }
        assertEquals("42\n42\n42", out.toString(java.nio.charset.StandardCharsets.UTF_8).trim().replace("\r", ""));
    }
}
