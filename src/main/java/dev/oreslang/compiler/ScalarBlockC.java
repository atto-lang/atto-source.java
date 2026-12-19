package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.compiler.ScalarBlockMir.*;

/** Emits C only from an immutable, verified, acyclic block inventory. */
final class ScalarBlockC {
    private ScalarBlockC() {}

    static String emit(List<Block> input, int arity) {
        List<Block> blocks = List.copyOf(input);
        verify(blocks, arity);
        var out = new StringBuilder("""
                #include <stdint.h>
                #include <inttypes.h>
                #include <stdio.h>
                #include <stdlib.h>
                void atto_overflow(void) {
                    fputs("ORES_I64_OVERFLOW\\n", stderr);
                    exit(70);
                }
                """);
        var args = new ArrayList<String>();
        for (int i=0; i<arity; i++) args.add("int64_t a"+i);
        out.append("int64_t atto_guest(").append(args.isEmpty()?"void":String.join(", ",args)).append(") {\n");
        // Every block has disjoint slots. Only verified forward edges assign
        // destination parameters, so edge copies cannot alias their sources.
        for (int id=0; id<blocks.size(); id++) {
            Block block=blocks.get(id);
            for(int i=0; i<block.arity()+block.instructions().size(); i++)
                out.append("  int64_t ").append(slot(id,i)).append(";\n");
        }
        for(int i=0; i<arity; i++) out.append("  ").append(slot(0,i)).append(" = a").append(i).append(";\n");
        out.append("  goto b0;\n");
        for(int id=0; id<blocks.size(); id++) {
            Block block=blocks.get(id);
            out.append("b").append(id).append(":\n  ;\n");
            for(int i=0; i<block.arity(); i++) out.append("  (void)").append(slot(id,i)).append(";\n");
            for(int i=0; i<block.instructions().size(); i++) {
                Arithmetic a=block.instructions().get(i);
                String op=switch(a.op()) {case ADD -> "add";case SUB -> "sub";case MUL -> "mul";};
                String dst=slot(id,block.arity()+i);
                out.append("  if (__builtin_").append(op).append("_overflow(")
                    .append(value(id,a.left())).append(", ").append(value(id,a.right()))
                    .append(", &").append(dst).append(")) atto_overflow();\n  (void)").append(dst).append(";\n");
            }
            switch(block.terminal()) {
                case Return ret -> out.append("  return ").append(value(id,ret.value())).append(";\n");
                case Jump jump -> edge(out,id,jump.edge());
                case Branch branch -> {
                    String op=switch(branch.compare()) {case EQ -> "==";case NE -> "!=";case LT -> "<";case LE -> "<=";case GT -> ">";case GE -> ">=";};
                    out.append("  if (").append(value(id,branch.left())).append(" ").append(op).append(" ")
                        .append(value(id,branch.right())).append(") {\n");
                    edge(out,id,branch.yes());out.append("  } else {\n");edge(out,id,branch.no());out.append("  }\n");
                }
            }
        }
        return out.append("}\n").toString();
    }
    private static void edge(StringBuilder out,int id,Edge edge) {
        for(int i=0; i<edge.arguments().size(); i++)
            out.append("  ").append(slot(edge.target(),i)).append(" = ").append(value(id,edge.arguments().get(i))).append(";\n");
        out.append("  goto b").append(edge.target()).append(";\n");
    }
    private static String slot(int block,int index) {return "v"+block+"_"+index;}
    private static String value(int block,Value v) {
        return switch(v) {
            case Ref ref -> slot(block,ref.index());
            case Literal literal -> literal.value()==Long.MIN_VALUE?"INT64_MIN":
                literal.value()<0?"(-INT64_C("+(-literal.value())+"))":"INT64_C("+literal.value()+")";
        };
    }
}
