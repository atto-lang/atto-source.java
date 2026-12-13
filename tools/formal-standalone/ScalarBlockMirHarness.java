package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.compiler.ScalarBlockMir.*;

final class ScalarBlockMirHarness {
    static final Value X = new Ref(0), ZERO = new Literal(0), ONE = new Literal(1);
    static Edge e(int target) { return new Edge(target, List.of(X)); }
    static Block b(Term t) { return new Block(1,List.of(),t); }
    static void reject(List<Block> blocks, String reason) {
        try { verify(blocks,1); throw new AssertionError("accepted " + reason); }
        catch (IllegalArgumentException ex) { if (!ex.getMessage().contains(reason)) throw ex; }
    }
    static List<Term> options(int id) {
        var choices = new ArrayList<Term>();
        choices.add(new Return(X));
        for(int a=id+1;a<4;a++) {
            choices.add(new Jump(e(a)));
            for(int z=id+1;z<4;z++) choices.add(new Branch(Compare.EQ,X,ZERO,e(a),e(z)));
        }
        return choices;
    }
    static int walk(List<Block> blocks,int id,boolean[] seen) {
        seen[id]=true;
        Block b=blocks.get(id);
        int tail=switch(b.terminal()) {
            case Return r -> 0;
            case Jump j -> walk(blocks,j.edge().target(),seen);
            case Branch br -> Math.max(walk(blocks,br.yes().target(),seen),walk(blocks,br.no().target(),seen));
        };
        return b.instructions().size()+1+tail;
    }
    public static void main(String[] args) {
        var diamond=List.of(b(new Branch(Compare.LT,X,ZERO,e(1),e(2))),
                new Block(1,List.of(new Arithmetic(Op.SUB,ZERO,X)),new Jump(new Edge(3,List.of(new Ref(1))))),
                b(new Jump(e(3))),b(new Return(X)));
        if(!verify(diamond,1).equals(new Report(4,5,5)))throw new AssertionError("diamond");
        reject(List.of(b(new Jump(e(0)))),"forward edge");
        reject(List.of(b(new Jump(e(2))),b(new Return(X))),"forward edge");
        reject(List.of(b(new Jump(new Edge(1,List.of()))),b(new Return(X))),"edge arity");
        reject(List.of(b(new Jump(new Edge(1,List.of(new Ref(1))))),b(new Return(X))),"undefined local value");
        reject(List.of(b(new Return(X)),b(new Return(X))),"unreachable block");
        reject(List.of(new Block(1,List.of(new Arithmetic(Op.ADD,new Ref(1),ONE)),new Return(X))),"undefined local value");
        reject(List.of(new Block(1,List.of(new Arithmetic(null,X,ONE)),new Return(X))),"arithmetic opcode");
        reject(List.of(b(new Branch(null,X,ZERO,e(1),e(1))),b(new Return(X))),"comparison opcode");
        reject(List.of(b(null)),"missing terminator");
        reject(List.of(new Block(1,List.of(new Arithmetic(Op.ADD,X,ONE)),new Jump(e(1))),b(new Return(new Ref(1)))),"undefined local value");
        int accepted=0,rejected=0;
        for(Term a:options(0))for(Term c:options(1))for(Term d:options(2))for(Term f:options(3)) {
            var terms=List.of(a,c,d,f);
            for(int mask=0;mask<16;mask++) {
                var blocks=new ArrayList<Block>();
                for(int i=0;i<4;i++)blocks.add(new Block(1,(mask&(1<<i))==0?List.of():List.of(new Arithmetic(Op.ADD,X,ONE)),terms.get(i)));
                boolean[] seen=new boolean[4];int work=1+walk(blocks,0,seen);
                boolean all=true;for(boolean s:seen)all&=s;
                if(all) {
                    Report got=verify(blocks,1);
                    if(!got.equals(new Report(4,4+Integer.bitCount(mask),work)))throw new AssertionError(got);
                    accepted++;
                } else { reject(blocks,"unreachable block");rejected++; }
            }
        }
        System.out.printf("SCALAR_BLOCK_MIR_PASS accepted=%d rejected=%d total=%d negative=10 diamond=1%n",accepted,rejected,accepted+rejected);
    }
}
