package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.BorrowMirAuditV1;
import dev.oreslang.types.BorrowMirShadowReplayV1;
import dev.oreslang.types.BorrowMirShadowReplayV1Smoke;
import dev.oreslang.types.BorrowMirAffineReturnReplayV2;
import dev.oreslang.types.BorrowMirAffineReturnReplayV2Smoke;
import dev.oreslang.types.BorrowMirLoanReplayV3;
import dev.oreslang.types.BorrowMirLoanReplayV3Smoke;
import dev.oreslang.types.BorrowMirLoanReadV3Smoke;
import dev.oreslang.types.BorrowMirLoanWriteV3Smoke;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the actual Parser -> TypeChecker -> OwnershipChecker path.
 * No Rust differential execution or compiled .atto guest is implied.
 */
final class BorrowMirCompilerAdmissionV1Test {
    @Test
    void straightLineTypedGuestSourceGeneratesModelOnlyMIRFromSameOwnershipPass() {
        String source = "fnc echo(int x): int { return x; }";
        assertDoesNotThrow(() -> Parser.parse(source));
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        var report = OresCompiler.analyzeBorrowMirV1(source);
        assertEquals(BorrowMirAuditV1.CONTRACT_VERSION, report.version());
        assertFalse(report.completeSourceInventory());
        assertFalse(report.verifiedEmittedCode());
        assertEquals(1, report.functions().size());
        assertEquals(BorrowMirAuditV1.MODEL_ONLY, report.functions().getFirst().status());
        assertEquals(3, report.functions().getFirst().instructions().size());
        assertEquals(new BorrowMirShadowReplayV1.Result(1, 0, 3), BorrowMirShadowReplayV1.replay(report));
        assertEquals(report, OresCompiler.analyzeBorrowMirV1(source));
    }

    @Test
    void binaryExpressionCannotMasqueradeAsCompleteBorrowMIR() {
        String source = "fnc echo(int x): int { return x + 1; }";
        assertDoesNotThrow(() -> Parser.parse(source));
        var report = OresCompiler.analyzeBorrowMirV1(source);
        assertEquals(BorrowMirAuditV1.UNSUPPORTED, report.functions().getFirst().status());
        assertTrue(report.functions().getFirst().instructions().isEmpty());
        assertEquals(new BorrowMirShadowReplayV1.Result(0, 1, 0), BorrowMirShadowReplayV1.replay(report));
    }

    @Test
    void independentReplayExhaustsCopyParameterInventory() {
        BorrowMirShadowReplayV1Smoke.main(new String[0]);
    }

    @Test
    void affineReturnProfileReplaysCopyAndMoveWithoutPromotingV1() {
        String copy = "fnc echo(int x): int { return x; }";
        var copyReport = OresCompiler.analyzeAffineReturnMirV2(copy);
        assertEquals(new BorrowMirAffineReturnReplayV2.Result(1, 0, 1, 0),
                BorrowMirAffineReturnReplayV2.replay(copyReport));
        String affine = """
                define class Resource as
                  pub val int id = 7;
                end
                fnc echo(take! Resource x): Resource { return x; }
                """;
        var affineReport = OresCompiler.analyzeAffineReturnMirV2(affine);
        assertEquals(new BorrowMirAffineReturnReplayV2.Result(1, 0, 0, 1),
                BorrowMirAffineReturnReplayV2.replay(affineReport));
        assertEquals(affineReport, OresCompiler.analyzeAffineReturnMirV2(affine));
        assertEquals(BorrowMirAuditV1.UNSUPPORTED,
                OresCompiler.analyzeBorrowMirV1(affine).functions().getFirst().status());
        assertThrows(IllegalArgumentException.class, () -> BorrowMirShadowReplayV1.replay(affineReport));
        var unavailable = OresCompiler.analyzeAffineReturnMirV2("fnc echo(int x): int { return x + 1; }");
        assertEquals(new BorrowMirAffineReturnReplayV2.Result(0, 1, 0, 0),
                BorrowMirAffineReturnReplayV2.replay(unavailable));
    }

    @Test
    void affineReturnModelExhaustsMixedParameterKinds() {
        BorrowMirAffineReturnReplayV2Smoke.main(new String[0]);
    }

    @Test
    void lexicalParameterLoansUseProductionCheckerAndExactBinderIds() {
        String source = """
                define class Resource as
                  pub val int id = 7;
                end
                fnc observe(take! Resource x, int result): int {
                  val a = rt borrow x;
                  val b = rt borrow x;
                  return result;
                }
                """;
        var report = OresCompiler.analyzeParameterLoanMirV3(source);
        assertEquals(new BorrowMirLoanReplayV3.Result(1, 0, 2), BorrowMirLoanReplayV3.replay(report));
        assertEquals(report, OresCompiler.analyzeParameterLoanMirV3(source));
        // An ordinary non-Copy formal can be inferred borrowed, not owned.
        // Do not manufacture ownership authority for such a parameter.
        String implicit = source.replace("take! Resource x", "Resource x");
        assertEquals(new BorrowMirLoanReplayV3.Result(0, 1, 0),
                BorrowMirLoanReplayV3.replay(OresCompiler.analyzeParameterLoanMirV3(implicit)));
        var unsupported = OresCompiler.analyzeParameterLoanMirV3("fnc echo(int x): int { return x; }");
        assertEquals(new BorrowMirLoanReplayV3.Result(0, 1, 0), BorrowMirLoanReplayV3.replay(unsupported));
    }

    @Test
    void exclusiveParameterLoanAndConflictingLoanAreCheckedByProductionChecker() {
        String types = """
                define class Resource as
                  pub val int id = 7;
                end
                """;
        String exclusive = types + """
                fnc observe(Resource mut x, int result): int {
                  val borrow mut Resource a = rt mut borrow x;
                  return result;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(exclusive));
        var report = OresCompiler.analyzeParameterLoanMirV3(exclusive);
        assertEquals(new BorrowMirLoanReplayV3.Result(1, 0, 1), BorrowMirLoanReplayV3.replay(report));
        assertEquals(java.util.List.of("INIT", "INIT", "BORROW_MUT", "READ_RETURN", "END_BORROW", "RETURN"),
                report.traces().getFirst().events().stream().map(BorrowMirLoanReplayV3.Event::op).toList());
        assertEquals(report, OresCompiler.analyzeParameterLoanMirV3(exclusive));
        String conflict = types + """
                fnc observe(Resource mut x, int result): int {
                  val borrow Resource a = rt borrow x;
                  val borrow mut Resource b = rt mut borrow x;
                  return result;
                }
                """;
        var plain = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(conflict));
        var observed = assertThrows(IllegalArgumentException.class, () -> OresCompiler.analyzeParameterLoanMirV3(conflict));
        assertEquals(plain.getMessage(), observed.getMessage());
        assertTrue(observed.getMessage().toLowerCase().contains("borrow"));
    }

    @Test
    void directFieldReturnRecordsExactOwnerOrLoanReadIdentity() {
        String types = """
                define class Resource as
                  pub val int id = 7;
                end
                """;
        for (String selected : java.util.List.of("x", "a")) {
            String source = types + "fnc observe(take! Resource x): int { val borrow Resource a = rt borrow x; return "
                    + selected + ".id; }";
            var report = OresCompiler.analyzeParameterLoanMirV3(source);
            assertEquals(new BorrowMirLoanReplayV3.Result(1, 0, 1), BorrowMirLoanReplayV3.replay(report));
            var event = report.traces().getFirst().events().get(2);
            assertEquals(selected.equals("x") ? "READ_OWNER_RETURN" : "READ_LOAN_RETURN", event.op());
            assertEquals(1, event.owner());
            assertEquals(selected.equals("x") ? 0 : 1, event.loan());
        }
        String exclusive = types + """
                fnc observe(Resource mut x): int {
                  val borrow mut Resource a = rt mut borrow x;
                  return a.id;
                }
                """;
        var report = OresCompiler.analyzeParameterLoanMirV3(exclusive);
        assertEquals(new BorrowMirLoanReplayV3.Result(1, 0, 1), BorrowMirLoanReplayV3.replay(report));
        String conflict = exclusive.replace("return a.id", "return x.id");
        var plain = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(conflict));
        var observed = assertThrows(IllegalArgumentException.class, () -> OresCompiler.analyzeParameterLoanMirV3(conflict));
        assertEquals(plain.getMessage(), observed.getMessage());
    }

    @Test
    void directLiteralWriteUsesExactExclusiveLoanIdentity() {
        String source = """
                define class Resource as
                  pub let int id = 7;
                end
                fnc observe(Resource mut x): int {
                  val borrow mut Resource a = rt mut borrow x;
                  a.id = 9;
                  return a.id;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        var report = OresCompiler.analyzeParameterLoanMirV3(source);
        assertEquals(new BorrowMirLoanReplayV3.Result(1, 0, 1), BorrowMirLoanReplayV3.replay(report));
        assertEquals(java.util.List.of("INIT", "BORROW_MUT", "WRITE_LOAN", "READ_LOAN_RETURN", "END_BORROW", "RETURN"),
                report.traces().getFirst().events().stream().map(BorrowMirLoanReplayV3.Event::op).toList());
        assertEquals(report, OresCompiler.analyzeParameterLoanMirV3(source));
        for (String invalid : java.util.List.of(source.replace("borrow mut Resource a = rt mut borrow", "borrow Resource a = rt borrow"),
                source.replace("a.id = 9", "x.id = 9"))) {
            var plain = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(invalid));
            var observed = assertThrows(IllegalArgumentException.class, () -> OresCompiler.analyzeParameterLoanMirV3(invalid));
            assertEquals(plain.getMessage(), observed.getMessage());
        }
    }

    @Test
    void loanWriteModelExhaustsExclusiveAuthorization() {
        BorrowMirLoanWriteV3Smoke.main(new String[0]);
    }

    @Test
    void loanReadModelExhaustsOwnerAndLoanIdentities() {
        BorrowMirLoanReadV3Smoke.main(new String[0]);
    }

    @Test
    void lexicalLoanReplayExhaustsAcquisitionConflicts() {
        BorrowMirLoanReplayV3Smoke.main(new String[0]);
    }

    @Test
    void ownershipSemanticRejectionStillWinsOverShadowObservation() {
        String source = """
                define class Resource as
                  pub val int id = 7;
                end
                fnc bad(take! Resource resource): int {
                  let Resource moved = rt take resource;
                  return resource.id;
                }
                """;
        assertDoesNotThrow(() -> Parser.parse(source));
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.analyzeBorrowMirV1(source));
        assertTrue(error.getMessage().toLowerCase().contains("moved"),
                "expected genuine ownership diagnostic: " + error.getMessage());
    }
}
