package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static dev.oreslang.compiler.AffineDropPlanV1.*;
import static org.junit.jupiter.api.Assertions.*;

final class AffineDropCfgAuditV1Test {
    private static final Finish END = new Finish();
    private static final List<Parameter> OWNERS = List.of(
            new Parameter(1, "a", "int"), new Parameter(2, "b", "int"));

    private static Plan plan(boolean returns, Instruction entry) {
        return new Plan(OWNERS, List.of("flag"), returns ? "int" : null, entry);
    }

    @Test
    void sourceFacadeChecksActualSourceBeforeAudit() {
        var report = OresCompiler.auditAffineDropCfgStrictAtto("""
                fnc compute(Array<int> a, Array<int> b, bool flag): void {
                    return;
                }
                """);
        assertEquals(new AffineDropCfgAuditV1.Report(2, 5, 5), report);
        assertThrows(IllegalArgumentException.class, () ->
                OresCompiler.auditAffineDropCfgStrictAtto("""
                        fnc compute(Array<int> a, Array<int> b, bool flag): void {
                            loop { }
                        }
                        """));
    }

    @Test
    void branchLocalTransferPreservesRootIdentity() {
        var yes = new Transfer(1, 3, new Drop(3, new Drop(2, END)));
        var no = new Drop(2, new Drop(1, END));
        assertEquals(new AffineDropCfgAuditV1.Report(2, 10, 10),
                AffineDropCfgAuditV1.audit(plan(false, new Branch("flag", yes, no))));
    }

    @Test
    void branchReturnsDifferentOriginalOwners() {
        var yes = new Transfer(1, RETURN_SLOT, new Drop(2, END));
        var no = new Transfer(2, 3, new Transfer(3, RETURN_SLOT, new Drop(1, END)));
        assertEquals(new AffineDropCfgAuditV1.Report(2, 10, 10),
                AffineDropCfgAuditV1.audit(plan(true, new Branch("flag", yes, no))));
    }

    @Test
    void validatesSharedSubtreesIndependently() {
        var tail = new Drop(2, new Drop(1, END));
        assertEquals(new AffineDropCfgAuditV1.Report(2, 9, 9),
                AffineDropCfgAuditV1.audit(plan(false, new Branch("flag", tail, tail))));
    }

    @Test
    void zeroAndEightOwnerBoundary() {
        assertEquals(new AffineDropCfgAuditV1.Report(0, 1, 1),
                AffineDropCfgAuditV1.audit(new Plan(List.of(), List.of(), null, END)));
        var owners = new ArrayList<Parameter>();
        Instruction drops = END;
        for (int i = 1; i <= 8; i++) {
            owners.add(new Parameter(i, "a" + i, "int"));
            drops = new Drop(i, drops);
        }
        assertEquals(new AffineDropCfgAuditV1.Report(8, 17, 17),
                AffineDropCfgAuditV1.audit(new Plan(owners, List.of(), null, drops)));
        owners.add(new Parameter(9, "a9", "int"));
        var over = new Plan(owners, List.of(), null, new Drop(9, drops));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> AffineDropCfgAuditV1.audit(over)).getMessage().contains("owner budget"));
    }

    @Test
    void nodeBudgetBoundary() {
        Instruction tail = END;
        for (int i = 0; i < 7; i++) tail = new Branch("flag", tail, tail);
        // Full binary tree of depth seven = 255 nodes; the next full-tree size is 257.
        var exact = new Plan(List.of(), List.of("flag"), null, tail);
        assertEquals(new AffineDropCfgAuditV1.Report(0, 255, 255),
                AffineDropCfgAuditV1.audit(exact));
        var over = new Plan(List.of(), List.of("flag"), null, new Branch("flag", tail, END));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> AffineDropCfgAuditV1.audit(over)).getMessage().contains("node budget"));
    }

    @Test
    void neverRelaxesExistingStructuralChecks() {
        for (Instruction bad : List.of(
                new Drop(1, new Drop(2, END)),
                new Drop(2, END),
                new Transfer(1, 2, END),
                new Branch("flag", new Drop(2, new Drop(1, END)), END))) {
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> AffineDropCfgAuditV1.audit(plan(false, bad)))
                    .getMessage().startsWith("AFFINE_DROP_VERIFY_V1:"));
        }
    }
}
