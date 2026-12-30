package dev.oreslang.compiler;
import java.util.*;
import static dev.oreslang.compiler.LinkedScalarMir.*;
final class MirBudgetHarness {
    static Body body(List<Instruction> ins) { return new Body(0,ins,new Constant(0)); }
    static Map<Integer,Body> chain(int n,int repeats,int extra) {
        var m=new HashMap<Integer,Body>();
        for(int i=0;i<n;i++) {
            var ins=new ArrayList<Instruction>();
            if(i>0)for(int j=0;j<repeats;j++)ins.add(new Call(i-1,List.of()));
            if(i==n-1)for(int j=0;j<extra;j++)ins.add(new Arithmetic(Op.ADD,new Constant(0),new Constant(0)));
            m.put(i,body(ins));
        }
        return m;
    }
    static void equal(Cost got,long work,int depth) {
        if(got.work()!=work||got.depth()!=depth)throw new AssertionError(got+" expected "+work+"/"+depth);
    }
    static void reject(Map<Integer,Body> m,int entry,String reason) {
        try { emitVerified(m,entry,0,true);throw new AssertionError("accepted "+reason); }
        catch(IllegalArgumentException e) { if(!e.getMessage().contains(reason))throw e; }
    }
    // Independent explicit expansion of small DAGs, no memoization.
    static void expand(Map<Integer,Body> m,int id,int depth,long[] counts) {
        counts[0]++; counts[1]=Math.max(counts[1],depth);
        for(Instruction ins:m.get(id).instructions()) {
            counts[0]++;
            if(ins instanceof Call call)expand(m,call.target(),depth+1,counts);
        }
    }
    public static void main(String[] args) {
        equal(verify(chain(16,1,0),15,0),31,16);
        reject(chain(17,1,0),16,"call depth budget");
        equal(verify(chain(15,2,3),14,0),65536,15);
        reject(chain(15,2,4),14,"execution work budget");
        reject(chain(16,2,0),0,"execution work budget");
        int checks=0;
        for(int code=0;code<729;code++) {
            int x=code;var m=new HashMap<Integer,Body>();
            for(int i=0;i<4;i++) {
                var ins=new ArrayList<Instruction>();
                ins.add(new Arithmetic(Op.ADD,new Constant(0),new Constant(0)));
                for(int j=0;j<i;j++) {int multiplicity=x%3;x/=3;for(int k=0;k<multiplicity;k++)ins.add(new Call(j,List.of()));}
                m.put(i,body(ins));
            }
            for(int entry=0;entry<4;entry++) {
                long[] oracle={0,0};expand(m,entry,1,oracle);
                equal(verify(m,entry,0),oracle[0],(int)oracle[1]);checks++;
            }
        }
        System.out.printf("MIR_BUDGET_PASS graphs=729 entry_checks=%d boundaries=5%n",checks);
    }
}
