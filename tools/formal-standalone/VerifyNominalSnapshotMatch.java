package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import static dev.oreslang.compiler.NominalHandlerMatchV1.*;
import static dev.oreslang.compiler.NominalSnapshotMatchV1.*;

/** Compare actual snapshot matcher against independent reachability and pin oracle. */
public final class VerifyNominalSnapshotMatch {
    private static void check(boolean ok) { if (!ok) throw new AssertionError("nominal snapshot mismatch"); }
    private static final String SCOPE = "a".repeat(64), FOREIGN = "b".repeat(64);
    public static void main(String[] args) {
        int graphs = 0, comparisons = 0, stale = 0;
        for (int mask=0; mask<1024; mask++) {
            List<Type> types = new ArrayList<>(), reversed = new ArrayList<>();
            boolean[][] reach = new boolean[5][5];
            int bit=0;
            for (int i=0;i<5;i++) {
                List<Integer> parents = new ArrayList<>(); reach[i][i]=true;
                for (int j=0;j<i;j++,bit++) if ((mask & (1<<bit))!=0) {
                    parents.add(j); reach[i][j]=true;
                }
                types.add(new Type(i,parents));
                Collections.reverse(parents); reversed.add(new Type(i,parents));
            }
            for (int k=0;k<5;k++) for (int i=0;i<5;i++) for (int j=0;j<5;j++)
                reach[i][j] |= reach[i][k] && reach[k][j];
            boolean rooted=true;
            for (int i=0;i<5;i++) rooted &= reach[i][0];
            var partial=validate(SCOPE,types,false);
            check(partial.digest().equals(validate(SCOPE,reversed,false).digest()));
            var foreign=validate(FOREIGN,types,false);
            check(!partial.digest().equals(foreign.digest()));
            if (!rooted) continue;
            graphs++;
            var local=validate(SCOPE,types,true);
            var other=validate(FOREIGN,types,true);
            check(!local.digest().equals(partial.digest()));
            check(local.digest().equals(validate(SCOPE,reversed,true).digest()));
            for (int p=0;p<5;p++) for (int h=0;h<5;h++) for (Payload mode:Payload.values()) {
                boolean any=false,all=true;
                for (int t=0;t<5;t++) if (mode==Payload.EXACT ? t==p : reach[t][p]) {
                    any |= reach[t][h]; all &= reach[t][h];
                }
                Evidence want=all ? Evidence.YES : (!any && mode!=Payload.UPPER_BOUND_OPEN ? Evidence.NO : Evidence.UNKNOWN);
                check(local.match(local.digest(),local.key(p),mode,local.key(h))==want); comparisons++;
                check(partial.match(partial.digest(),partial.key(p),mode,partial.key(h))==Evidence.UNKNOWN); stale++;
                check(local.match(other.digest(),local.key(p),mode,local.key(h))==Evidence.UNKNOWN); stale++;
                check(local.match(local.digest(),other.key(p),mode,local.key(h))==Evidence.UNKNOWN); stale++;
                check(local.match(local.digest(),local.key(p),mode,other.key(h))==Evidence.UNKNOWN); stale++;
                check(local.match(local.digest(),partial.key(p),mode,local.key(h))==Evidence.UNKNOWN); stale++;
                check(local.match(local.digest(),local.key(p),mode,new Key(local.digest(),5))==Evidence.UNKNOWN); stale++;
            }
        }
        // Same scope and ordinals, different ancestry: never reuse old keys.
        var a=validate(SCOPE,List.of(new Type(0,List.of()),new Type(1,List.of(0)),new Type(2,List.of(0))),true);
        var b=validate(SCOPE,List.of(new Type(0,List.of()),new Type(1,List.of(0)),new Type(2,List.of(1))),true);
        check(!a.digest().equals(b.digest()));
        check(b.match(b.digest(),a.key(2),Payload.EXACT,b.key(1))==Evidence.UNKNOWN);
        check(b.match(b.digest(),b.key(2),Payload.EXACT,b.key(1))==Evidence.YES);
        check(a.match(a.digest(),a.key(2),Payload.EXACT,a.key(1))==Evidence.NO);
        check(b.match(null,b.key(2),Payload.EXACT,b.key(1))==Evidence.UNKNOWN);
        check(b.match(b.digest(),null,Payload.EXACT,b.key(1))==Evidence.UNKNOWN);
        check(b.match(b.digest(),b.key(2),null,b.key(1))==Evidence.UNKNOWN);
        System.out.printf("PASS %d rooted hierarchies, %d nominal decisions, %d unknown pin/partial checks, 7 controls; STRUCTURAL_ONLY%n",graphs,comparisons,stale);
    }
}
