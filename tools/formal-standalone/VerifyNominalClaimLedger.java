package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.compiler.NominalHandlerMatchV1.*;
import static dev.oreslang.compiler.NominalSnapshotMatchV1.*;
import static dev.oreslang.compiler.NominalClaimLedgerV1.*;

/** Independent closure oracle and transition assertions on actual Java reference. */
public final class VerifyNominalClaimLedger {
    static void check(boolean b) { if (!b) throw new AssertionError("claim ledger mismatch"); }
    static final String SCOPE="a".repeat(64), PATH="b".repeat(64), STALE="c".repeat(64);
    public static void main(String[] args) {
        int cases=0, claimed=0, rejected=0;
        for (int mask=0;mask<1024;mask++) {
            List<Type> types=new ArrayList<>();
            boolean[][] reach=new boolean[5][5];
            int bit=0;
            for(int i=0;i<5;i++) {
                List<Integer> parents=new ArrayList<>(); reach[i][i]=true;
                for(int j=0;j<i;j++,bit++) if((mask&(1<<bit))!=0) { parents.add(j); reach[i][j]=true; }
                types.add(new Type(i,parents));
            }
            for(int k=0;k<5;k++)for(int i=0;i<5;i++)for(int j=0;j<5;j++)reach[i][j]|=reach[i][k]&&reach[k][j];
            boolean rooted=true;for(int i=0;i<5;i++)rooted&=reach[i][0];
            if(!rooted)continue;
            var s=validate(SCOPE,types,true);
            var foreign=validate(STALE,types,true);
            var partial=validate(SCOPE,types,false);
            for(int p=0;p<5;p++)for(int h=0;h<5;h++)for(Payload mode:Payload.values())for(Channel ch:Channel.values()) {
                boolean compatible=true;
                for(int t=0;t<5;t++)if(mode==Payload.EXACT?t==p:reach[t][p])compatible&=reach[t][h];
                var origin=new Origin(ch,s.key(p),mode);
                var l=new NominalClaimLedgerV1(s,PATH,List.of(origin,origin));
                cases++;
                check(!l.claim(PATH,0,ch,s.key(h),4));
                check(!l.issue(STALE,0));
                check(l.issue(PATH,0));check(l.issue(PATH,1));check(!l.issue(PATH,0));
                check(!l.discharge(PATH,0,s.key(h),4,Disposition.RECOVERED));
                check(!l.claim(STALE,0,ch,s.key(h),4));
                check(!l.claim(PATH,0,ch,foreign.key(h),4));
                check(!l.claim(PATH,0,ch,s.key(h),4096));
                check(!l.claim(PATH,0,Channel.values()[(ch.ordinal()+1)%3],s.key(h),4));
                check(l.outstanding()==2&&l.state(0)==State.PENDING&&l.state(1)==State.PENDING);
                check(l.claim(PATH,0,ch,s.key(h),4)==compatible);
                check(l.outstanding()==2&&l.state(1)==State.PENDING&&l.disposition(0)==null);
                if(compatible) {
                    claimed++;
                    check(l.state(0)==State.CLAIMED);
                    check(!l.claim(PATH,0,ch,s.key(h),4));
                    check(!l.discharge(STALE,0,s.key(h),4,Disposition.RECOVERED));
                    check(!l.discharge(PATH,0,s.key(h),5,Disposition.RECOVERED));
                    check(!l.discharge(PATH,0,s.key((h+1)%5),4,Disposition.RECOVERED));
                    check(!l.discharge(PATH,1,s.key(h),4,Disposition.RECOVERED));
                    check(!l.discharge(PATH,0,foreign.key(h),4,Disposition.RECOVERED));
                    check(!l.discharge(PATH,0,s.key(h),4,null));
                    check(l.discharge(PATH,0,s.key(h),4,Disposition.RECOVERED));
                    check(!l.discharge(PATH,0,s.key(h),4,Disposition.RECOVERED));
                    check(!l.issue(PATH,0));
                    check(l.state(0)==State.DISCHARGED&&l.disposition(0)==Disposition.RECOVERED&&l.outstanding()==1);
                } else { rejected++;check(l.state(0)==State.PENDING&&l.outstanding()==2); }
                var incomplete=new NominalClaimLedgerV1(partial,PATH,List.of(new Origin(ch,partial.key(p),mode)));
                check(incomplete.issue(PATH,0));check(!incomplete.claim(PATH,0,ch,partial.key(h),4));
                check(incomplete.state(0)==State.PENDING&&incomplete.outstanding()==1);
            }
        }
        check(cases==70875&&claimed+rejected==cases&&claimed>0&&rejected>0);
        System.out.printf("PASS %d claim cases, %d admitted, %d denied; sibling, stale, partial and explicit discharge checks; STRUCTURAL_ONLY%n",cases,claimed,rejected);
    }
}
