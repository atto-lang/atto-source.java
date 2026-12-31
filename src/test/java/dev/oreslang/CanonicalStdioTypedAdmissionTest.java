package dev.oreslang;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
final class CanonicalStdioTypedAdmissionTest {
    private static void checkOnly(String source) {
        TypeChecker.checkCanonicalStdoutTypesAndOwnershipOnly(Parser.parse(source));
    }
    @Test void twoCanonicalAliasesAreTypedWithoutSuspensionAnnotations() {
        String source = "fnc output(): void { stdio.out.write(\"a\"); process.stdout.write(\"b\"); return; }";
        assertDoesNotThrow(() -> checkOnly(source));
        var error=assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(source)));
        assertTrue(error.getMessage().contains("STDOUT_RUNTIME_PARK_LOWERING_UNVERIFIED"), error.getMessage());
    }
    @Test void rejectWrongArgumentsAndTransitiveLiveBorrow() {
        for(String expr : new String[]{"stdio.out.write(42)", "process.stdout.write()", "stdio.out.write(\"a\", \"b\")"})
            assertThrows(IllegalArgumentException.class, () -> checkOnly("fnc output(): void { "+expr+"; return; }"));
        String program="fnc bad(borrow int x): void { middle(); return; } "
                +"fnc middle(): void { leaf(); return; } fnc leaf(): void { process.stdout.write(\"x\"); return; }";
        var error=assertThrows(IllegalArgumentException.class, () -> checkOnly(program));
        assertTrue(error.getMessage().contains("borrow"), error.getMessage());
    }
    @Test void canonicalEndpointAndMethodCannotBeReifiedEvenInCheckOnlyLane() {
        for (String expr : new String[]{"stdio.out", "process.stdout", "stdio.out.write", "process.stdout.write"}) {
            var error=assertThrows(IllegalArgumentException.class,
                    () -> checkOnly("fnc f(): void { val endpoint = "+expr+"; return; }"));
            assertTrue(error.getMessage().contains("direct-write-only"), error.getMessage());
        }
    }
    @Test void checkedOrdinaryCallChainRetainsDistinctIdenticalWriteSites() {
        String source = "fnc leaf(): void { stdio.out.write(\"x\"); stdio.out.write(\"x\"); return; } "
                + "fnc middle(): void { leaf(); return; } fnc root(): int { middle(); process.stdout.write(\"y\"); return 42; }";
        assertDoesNotThrow(() -> checkOnly(source));
    }
    @Test void checkOnlyDoesNotLaunderMutuallyRecursiveParkingIntoNonparkingBorrow() {
        String source = "fnc first(): void { second(); return; } "
                + "fnc second(): void { first(); process.stdout.write(\"x\"); return; } "
                + "fnc bad(borrow int x): void { first(); return; }";
        var error = assertThrows(IllegalArgumentException.class, () -> checkOnly(source));
        assertTrue(error.getMessage().contains("borrow"), error.getMessage());
    }

    @Test void literalAndOwnedStringParameterShareTheSameParkingTypeRule() {
        assertDoesNotThrow(() -> checkOnly("fnc f(string message): void { stdio.out.write(message); process.stdout.write(\"x\" + message); return; }"));
        for (String value : new String[]{"true", "42", "1.5"}) {
            var error = assertThrows(IllegalArgumentException.class,
                    () -> checkOnly("fnc f(): void { stdio.out.write(" + value + "); return; }"));
            assertTrue(error.getMessage().contains("requires owned string"), error.getMessage());
        }
    }

    @Test void opaqueCallbackMustNotEraseTransitivePotentialParking() {
        String output = "fnc output(): void { stdio.out.write(\"x\"); return; } ";
        String direct = "fnc bad(borrow int x, Fnc<int, int> callback): int { return callback(1); }";
        String indirect = "fnc helper(Fnc<int, int> callback): int { return callback(1); } "
                + "fnc bad(borrow int x, Fnc<int, int> callback): int { return helper(callback); }";
        for (String source : new String[]{direct, indirect}) {
            var error = assertThrows(IllegalArgumentException.class, () -> checkOnly(output + source));
            assertTrue(error.getMessage().contains("runtime-parking"), error.getMessage());
        }
        // This staging check must not change the existing no-stdout language lane.
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(direct)));
    }

    @Test void opaqueCallbackWithoutLiveLoanRemainsCheckableButNotExecutableStdout() {
        String source = "fnc output(): void { process.stdout.write(\"x\"); return; } "
                + "fnc helper(Fnc<int, int> callback): int { return callback(1); }";
        assertDoesNotThrow(() -> checkOnly(source));
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(source)));
    }


    @Test void ordinaryBufferedLineAndStderrAliasesRemainCheckOnly() {
        for (String endpoint : new String[]{"stdio.out", "process.stdout", "stdio.err", "process.stderr"}) {
            for (String method : new String[]{"write", "write_line"}) {
                String call = endpoint + "." + method;
                String source = "fnc leaf(string msg): void { " + call + "(msg); return; } "
                        + "fnc middle(): void { leaf(\"message\"); return; } fnc root(): int { middle(); return 42; }";
                assertDoesNotThrow(() -> checkOnly(source), call);
                var gated = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(source)), call);
                assertTrue(gated.getMessage().contains("STDOUT_RUNTIME_PARK_LOWERING_UNVERIFIED"), gated.getMessage());
                for (String args : new String[]{"", "42", "\"a\", \"b\""}) {
                    var invalid = assertThrows(IllegalArgumentException.class,
                            () -> checkOnly("fnc f(): void { " + call + "(" + args + "); return; }"), call);
                    assertTrue(invalid.getMessage().contains("canonical buffered stdio"), invalid.getMessage());
                }
                String loan = "fnc bad(borrow int x): void { leaf(); return; } "
                        + "fnc leaf(): void { " + call + "(\"x\"); return; }";
                var unsafe = assertThrows(IllegalArgumentException.class, () -> checkOnly(loan), call);
                assertTrue(unsafe.getMessage().contains("borrow"), unsafe.getMessage());
            }
        }
    }

    @Test void parkingProofBindsExactCheckedProgramAndDistinctCallIdentities() {
        String source = "fnc f(): void { stdio.out.write(\"x\"); stdio.out.write(\"x\"); "
                + "process.stderr.write_line(\"y\"); return; }";
        var proof = TypeChecker.checkCanonicalStdioParkingProof(Parser.parse(source));
        var checked = proof.program();
        var fn = checked.modules().stream().flatMap(m -> m.declarations().stream())
                .filter(d -> d instanceof dev.oreslang.ast.Ast.FunctionDecl)
                .map(d -> (dev.oreslang.ast.Ast.FunctionDecl) d)
                .filter(d -> d.name().equals("f")).findFirst().orElseThrow();
        var calls = fn.body().stream()
                .filter(st -> st instanceof dev.oreslang.ast.Ast.ExprStmt)
                .map(st -> (dev.oreslang.ast.Ast.CallExpr)
                        ((dev.oreslang.ast.Ast.ExprStmt) st).expression()).toList();
        assertEquals(3, proof.size());
        assertEquals(3, calls.size());
        assertEquals(calls.get(0), calls.get(1));
        assertNotSame(calls.get(0), calls.get(1));
        assertEquals(TypeChecker.BufferedStdioSite.STDOUT_WRITE, proof.site(checked, calls.get(0)));
        assertEquals(TypeChecker.BufferedStdioSite.STDOUT_WRITE, proof.site(checked, calls.get(1)));
        assertEquals(TypeChecker.BufferedStdioSite.STDERR_LINE, proof.site(checked, calls.get(2)));
        assertNull(proof.site(Parser.parse(source), calls.get(0)));
        var first = calls.get(0);
        var clone = new dev.oreslang.ast.Ast.CallExpr(first.callee(), first.typeArguments(),
                first.typeArgumentsPresent(), first.arguments(), first.origin());
        assertEquals(first, clone);
        assertNull(proof.site(checked, clone));
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.checkCanonicalStdioParkingProof(
                Parser.parse("fnc bad(borrow int x): void { leaf(); return; } "
                        + "fnc leaf(): void { stdio.err.write_line(\"x\"); return; }")));
        // Metadata remains check-only: no executable gate is removed.
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(source)));
    }
}
