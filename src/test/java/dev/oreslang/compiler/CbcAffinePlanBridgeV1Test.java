package dev.oreslang.compiler;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static dev.oreslang.compiler.AffineDropPlanV1.*;

final class CbcAffinePlanBridgeV1Test {
    private static Plan plan(Instruction entry, String result) {
        return new Plan(List.of(new Parameter(1,"a","int"),new Parameter(2,"b","int")),
                List.of("flag"),result,entry);
    }
    @Test void sourceCheckedCompilerPassesMandatoryGate() {
        var p=OresCompiler.elaborateAffineDropsStrictAtto("""
                fnc compute(Array<int> a, Array<int> b, bool flag): void {
                    return;
                }
                """);
        var v=CbcAffinePlanBridgeV1.validate(p);
        assertEquals(2,v.symbols().size());
        assertEquals(4,v.blocks().size());
    }
    @Test void sourceCheckedOlderOwnerTransferStillAdmitted() {
        var p=OresCompiler.elaborateAffineDropsStrictAtto("""
                fnc compute(Array<int> a, Array<int> b, bool flag): Array<int> {
                    return rt take a;
                }
                """);
        assertTrue(p.returnsOwner());
        assertEquals(2,CbcAffinePlanBridgeV1.validate(p).symbols().size());
    }
    @Test void validBranchTransfersReturnAndDropsOtherOwner() {
        var p=plan(new Branch("flag",
                new Transfer(1,RETURN_SLOT,new Drop(2,new Finish())),
                new Transfer(2,RETURN_SLOT,new Drop(1,new Finish()))),"int");
        assertEquals(8,CbcAffinePlanBridgeV1.validate(p).blocks().size());
    }
    @Test void branchLocalMovesPreserveDistinctRootDispositions() {
        var p=plan(new Branch("flag",
                new Transfer(1,3,new Transfer(3,RETURN_SLOT,new Drop(2,new Finish()))),
                new Transfer(2,4,new Transfer(4,RETURN_SLOT,new Drop(1,new Finish())))),"int");
        var checked=CbcAffinePlanBridgeV1.validate(p);
        assertEquals(4,checked.symbols().size());
        assertEquals(10,checked.blocks().size());
    }
    @Test void invalidPlanNeverBecomesVerifiedCfg() {
        for(var p:List.of(
                plan(new Finish(),null),
                plan(new Drop(1,new Drop(2,new Finish())),null),
                plan(new Transfer(1,2,new Finish()),null),
                plan(new Transfer(1,RETURN_SLOT,new Drop(2,new Finish())),null),
                plan(new Branch("unknown",new Finish(),new Finish()),null),
                plan(new Transfer(1,3,new Drop(3,new Drop(2,new Drop(1,new Finish())))),null))) {
            assertThrows(IllegalArgumentException.class,()->CbcAffinePlanBridgeV1.validate(p));
        }
    }
}
