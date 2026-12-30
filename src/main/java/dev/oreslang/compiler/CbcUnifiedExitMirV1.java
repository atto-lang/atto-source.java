package dev.oreslang.compiler;

import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;
import static dev.oreslang.compiler.CbcNominalExitMirV1.*;

/** Restricted nominal error + LIFO disposition profile on one immutable graph.
 * Does not establish source completeness or execute resource destructors. */
public final class CbcUnifiedExitMirV1 {
    private CbcUnifiedExitMirV1() {}
    public static final class Checked {
        private final CbcNominalExitMirV1.Checked nominal;
        private Checked(CbcNominalExitMirV1.Checked nominal){this.nominal=nominal;}
        public CbcNominalExitMirV1.Checked nominal(){return nominal;}
    }
    public static Checked validate(List<Symbol> symbols,List<TypedNode> nodes,String entry,Set<String> declared){
        var nominal=CbcNominalExitMirV1.validate(symbols,nodes,entry,declared);
        CbcOrderedExitMirV1.validateOrder(nominal.graph().ownership());
        return new Checked(nominal);
    }
}
