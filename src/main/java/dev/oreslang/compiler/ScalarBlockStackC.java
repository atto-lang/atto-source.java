package dev.oreslang.compiler;

import java.util.ArrayList;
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
    /** Returns status 0 or checked overflow 70; output is untouched on failure. */
    static String emit(List<Block> input,int arity) {
        List<Block> blocks=List.copyOf(input);
        var plan=ScalarBlockStackPlan.plan(blocks,arity);
        var c=new StringBuilder("#include <stdint.h>\nint atto_block_guest(int64_t *out");
        for(int i=0;i<arity;i++)c.append(", int64_t p").append(i);
        c.append(") {\n");
        if(plan.payloadCells()>0)c.append("  int64_t cells[").append(plan.payloadCells()).append("];\n");
        if(plan.edgeScratchCells()>0)c.append("  int64_t scratch[").append(plan.edgeScratchCells()).append("];\n");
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
                case Jump j -> edge(c,j.edge(),p);
                case Branch br -> {
                    String op=switch(br.compare()){case EQ->"==";case NE->"!=";case LT->"<";case LE->"<=";case GT->">";case GE->">=";};
                    c.append("  if (").append(value(br.left(),p)).append(" ").append(op).append(" ")
                        .append(value(br.right(),p)).append(") {\n");
                    edge(c,br.yes(),p);c.append("  } else {\n");edge(c,br.no(),p);c.append("  }\n");
                }
            }
        }
        return c.append("}\n").toString();
    }
}
