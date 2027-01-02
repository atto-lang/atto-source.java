package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ImplicitFixedLocalLoanProfileTest {
    private static final String CLASS = "define class Cell as pub let int number = 21; end\n";
    private static String program(String body) {
        return CLASS + "pub fnc main(): int { " + body + " }";
    }
    private static int execute(String source) throws Exception {
        var checked = OresCompiler.parseAndTypeCheckImplicitLocalLoansV1(source);
        String unit = "implicit-loan-profile.atto";
        Source input = Source.newBuilder(OresLanguage.ID, source, unit)
            .mimeType(OresLanguage.MIME_TYPE).cached(false).build();
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build();
             var lease = OresLanguage.openPrecheckedProgram(unit, source, checked)) {
            return context.eval(input).asInt();
        }
    }
    @Test void scalarCopyAndMutationStayIndependent() throws Exception {
        assertEquals(42, execute(program("let mut int v = 21; const int y = v; set v <- 20; return v+y+1;")));
    }
    @Test void typedAndInferredReborrowsExecute() throws Exception {
        assertEquals(63, execute(program("const Cell v = new Cell(); const Cell y = v; const z = y; return v.number+y.number+z.number;")));
    }
    @Test void scopeReleaseAllowsOwnerMove() throws Exception {
        assertEquals(42, execute(program("const Cell v = new Cell(); let int n = 0; block { const Cell y = v; set n <- y.number; } const Cell w = take! v; return n+w.number;")));
    }
    @Test void scopeReleaseAllowsOwnerWrite() throws Exception {
        assertEquals(42, execute(program("const mut Cell v = new Cell(); let int n = 0; block { const Cell y = v; set n <- y.number; } v.number = 20; return n+v.number+1;")));
    }
    @Test void legacyModeDoesNotSilentlyMigrate() {
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
            program("const Cell v = new Cell(); const Cell y = v; return v.number+y.number;")));
    }
    @Test void liveLoanCannotWriteOrTransfer() {
        for(String body: new String[]{
            "const Cell v = new Cell(); const Cell y = v; y.number = 42; return y.number;",
            "const mut Cell v = new Cell(); const mut Cell y = v; y.number = 42; return y.number;",
            "const mut Cell v = new Cell(); const Cell y = v; v.number = 42; return y.number;",
            "const Cell v = new Cell(); const Cell y = v; const Cell w = take! v; return y.number+w.number;",
            "const Cell v = new Cell(); const Cell y = v; const Cell w = take! y; return w.number;",
            "const mut Cell v = new Cell(); const Cell y = v; const z = y; v.number = 42; return z.number;"
        }) {
            var failure = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckImplicitLocalLoansV1(program(body)),body);
            assertTrue(failure.getMessage().contains("E_BORROW") || failure.getMessage().contains("E_MUTABILITY"),failure::getMessage);
        }
    }
    @Test void ownedReturnCannotAcquireLoanAuthority() {
        var failure = assertThrows(IllegalArgumentException.class, () ->
            OresCompiler.parseAndTypeCheckImplicitLocalLoansV1(CLASS+
                "fnc bad(): Cell { const Cell v = new Cell(); const Cell y = v; return y; } pub fnc main(): int { return 0; }"));
        assertTrue(failure.getMessage().contains("E_LIFETIME") && failure.getMessage().contains("escape"),failure::getMessage);
    }
    @Test void borrowedReturnCannotOutliveLocalOwner() {
        var failure = assertThrows(IllegalArgumentException.class, () ->
            OresCompiler.parseAndTypeCheckImplicitLocalLoansV1(CLASS+
                "fnc bad(): Borrow<Cell> { const Cell v = new Cell(); const Cell y = v; return y; } pub fnc main(): int { return 0; }"));
        assertTrue(failure.getMessage().contains("E_LIFETIME") && failure.getMessage().contains("escape"),failure::getMessage);
    }
    @Test void explicitSharedLoanThroughValOrConstMutStaysReadonly() throws Exception {
        for (String spelling : new String[]{"val", "const mut"}) {
            assertEquals(42, execute(program("const mut Cell v = new Cell(); " + spelling +
                " Cell y = borrow! v; return v.number+y.number;")));
            var failure = assertThrows(IllegalArgumentException.class, () ->
                OresCompiler.parseAndTypeCheckImplicitLocalLoansV1(program(
                    "const mut Cell v = new Cell(); " + spelling +
                    " Cell y = borrow! v; y.number = 42; return y.number;")));
            assertTrue(failure.getMessage().contains("E_MUTABILITY") &&
                failure.getMessage().contains("immutable borrow"),failure::getMessage);
        }
    }
    @Test void ownerReturnWithLiveLoanRejected() {
        var failure = assertThrows(IllegalArgumentException.class, () ->
            OresCompiler.parseAndTypeCheckImplicitLocalLoansV1(CLASS+
                "fnc bad(): Cell { const Cell v = new Cell(); const Cell y = v; return v; } pub fnc main(): int { return 0; }"));
        assertTrue(failure.getMessage().contains("E_BORROW") &&
            failure.getMessage().contains("borrowed"),failure::getMessage);
    }
    @Test void ownerReturnAfterLexicalLoanEndsAccepted() {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckImplicitLocalLoansV1(CLASS+
            "fnc good(): Cell { const Cell v = new Cell(); block { const Cell y = v; } return v; } pub fnc main(): int { return 0; }"));
    }
    @Test void unrelatedLoanDoesNotFenceAnotherOwner() {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckImplicitLocalLoansV1(CLASS+
            "fnc good(): Cell { const Cell a = new Cell(); const Cell b = new Cell(); const Cell y = a; return b; } pub fnc main(): int { return 0; }"));
    }
    @Test void unsupportedControlFlowAndCallsFailClosed() {
        for(String body: new String[]{
            "const Cell v = new Cell(); const Cell y = v; if true then return y.number; fi return 0;",
            "const Cell v = new Cell(); const Cell y = v; return f(y);",
            "const Cell v = new Cell(); block { const Cell v = new Cell(); } return v.number;"
        }) {
            var failure = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckImplicitLocalLoansV1(program(body)));
            assertTrue(failure.getMessage().contains("E_LOCAL_LOAN_PROFILE"),failure::getMessage);
        }
    }
}
