package dev.oreslang.compiler;

import java.util.ArrayDeque;
import java.util.List;
import static dev.oreslang.compiler.ScalarBlockMir.*;

/** Experimental verified scalar block C emitter. No guest heap or suspension. */
final class ScalarBlockStackC {
    private ScalarBlockStackC() {}
    private static String value(Value v,ScalarBlockStackPlan.BlockPlan p) {
        return switch(v) {
            case Ref r -> "cells["+p.valueSlots().get(r.index())+"]";
            case Literal l -> l.value()==Long.MIN_VALUE?"INT64_MIN":
                    l.value()<0?"(-INT64_C("+(-l.value())+"))":"INT64_C("+l.value()+")";
        };
    }
    private static void edge(StringBuilder c,Edge e,ScalarBlockStackPlan.BlockPlan p) {
        for(int i=0;i<e.arguments().size();i++)
            c.append("  scratch[").append(i).append("] = ").append(value(e.arguments().get(i),p)).append(";\n");
        for(int i=0;i<e.arguments().size();i++)
            c.append("  cells[").append(i).append("] = scratch[").append(i).append("];\n");
        c.append("  goto b").append(e.target()).append(";\n");
    }
    /** Compile-time dependency scheduling: one saved i64, linear metadata and work. */
    private static void parallelEdge(StringBuilder c,Edge e,ScalarBlockStackPlan.BlockPlan p) {
        int n=e.arguments().size(), remaining=0, cursor=0;
        int[] source=new int[n], users=new int[n], userXor=new int[n];
        boolean[] pending=new boolean[n];
        var ready=new ArrayDeque<Integer>();
        for(int d=0;d<n;d++) {
            Value v=e.arguments().get(d);
            int s=v instanceof Ref r?p.valueSlots().get(r.index()):-1;
            source[d]=s;
            if(s==d)continue;
            pending[d]=true;remaining++;
            if(s>=0&&s<n){users[s]++;userXor[s]^=d;}
        }
        for(int d=0;d<n;d++)if(pending[d]&&users[d]==0)ready.addLast(d);
        boolean tempLive=false;
        while(remaining>0) {
            if(ready.isEmpty()) {
                while(cursor<n&&!pending[cursor])cursor++;
                if(cursor==n||tempLive||users[cursor]!=1)
                    throw new IllegalStateException("parallel-copy dependency invariant");
                int consumer=userXor[cursor];
                if(!pending[consumer]||source[consumer]!=cursor)
                    throw new IllegalStateException("parallel-copy source invariant");
                c.append("  scratch[0] = cells[").append(cursor).append("];\n");
                tempLive=true;source[consumer]=-2;users[cursor]=0;userXor[cursor]=0;
                ready.addLast(cursor);
            }
            int d=ready.removeFirst(),s=source[d];
            if(!pending[d]||users[d]!=0)throw new IllegalStateException("parallel-copy ready invariant");
            String operand=s==-2?"scratch[0]":value(e.arguments().get(d),p);
            c.append("  cells[").append(d).append("] = ").append(operand).append(";\n");
            pending[d]=false;remaining--;
            if(s==-2){if(!tempLive)throw new IllegalStateException("missing parallel-copy temporary");tempLive=false;}
            else if(s>=0&&s<n) {
                userXor[s]^=d;
                if(--users[s]==0&&pending[s])ready.addLast(s);
            }
        }
        if(tempLive)throw new IllegalStateException("unconsumed parallel-copy temporary");
        c.append("  goto b").append(e.target()).append(";\n");
    }
    /** Returns status 0 or checked overflow 70; output is untouched on failure. */
    static String emit(List<Block> input,int arity) { return emit(input,arity,false); }
    /** Opt-in optimized experimental emitter; the staged baseline remains available. */
    static String emitParallel(List<Block> input,int arity) { return emit(input,arity,true); }
    private static String emit(List<Block> input,int arity,boolean parallel) {
        List<Block> blocks=List.copyOf(input);
        var plan=ScalarBlockStackPlan.plan(blocks,arity);
        var c=new StringBuilder("#include <stdint.h>\nint atto_block_guest(int64_t *out");
        for(int i=0;i<arity;i++)c.append(", int64_t p").append(i);
        c.append(") {\n");
        if(plan.payloadCells()>0)c.append("  int64_t cells[").append(plan.payloadCells()).append("];\n");
        if(plan.edgeScratchCells()>0) {
            c.append("  int64_t scratch[").append(parallel?1:plan.edgeScratchCells()).append("];\n");
            if(parallel)c.append("  (void)scratch;\n");
        }
        for(int i=0;i<arity;i++)c.append("  cells[").append(i).append("] = p").append(i).append(";\n");
        if(plan.payloadCells()>0)c.append("  (void)cells;\n");
        c.append("  goto b0;\n");
        for(int id=0;id<blocks.size();id++) {
            Block b=blocks.get(id);var p=plan.blocks().get(id);
            c.append("b").append(id).append(":\n");
            for(int i=0;i<b.instructions().size();i++) {
                Arithmetic a=b.instructions().get(i);
                String op=switch(a.op()){case ADD -> "add";case SUB -> "sub";case MUL -> "mul";};
                c.append("  if (__builtin_").append(op).append("_overflow(")
                    .append(value(a.left(),p)).append(", ").append(value(a.right(),p))
                    .append(", &cells[").append(p.valueSlots().get(b.arity()+i)).append("])) return 70;\n");
            }
            switch(b.terminal()) {
                case Return r -> c.append("  *out = ").append(value(r.value(),p)).append(";\n  return 0;\n");
                case Jump j -> { if(parallel)parallelEdge(c,j.edge(),p);else edge(c,j.edge(),p); }
                case Branch br -> {
                    String op=switch(br.compare()){case EQ->"==";case NE->"!=";case LT->"<";case LE->"<=";case GT->">";case GE->">=";};
                    c.append("  if (").append(value(br.left(),p)).append(" ").append(op).append(" ")
                        .append(value(br.right(),p)).append(") {\n");
                    if(parallel)parallelEdge(c,br.yes(),p);else edge(c,br.yes(),p);
                    c.append("  } else {\n");
                    if(parallel)parallelEdge(c,br.no(),p);else edge(c,br.no(),p);c.append("  }\n");
                }
            }
        }
        return c.append("}\n").toString();
    }
}
