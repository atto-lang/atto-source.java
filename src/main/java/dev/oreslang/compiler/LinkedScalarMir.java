package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Closed i64-only MIR with one optional terminal two-way branch. No public unverified emission entry. */
final class LinkedScalarMir {
    private LinkedScalarMir() {}
    sealed interface Value permits Constant, Parameter, Temporary {}
    record Constant(long value) implements Value {}
    record Parameter(int index) implements Value {}
    record Temporary(int index) implements Value {}
    enum Op { ADD, SUB, MUL }
    sealed interface Instruction permits Arithmetic, Call {}
    record Arithmetic(Op op, Value left, Value right) implements Instruction {}
    record Call(int target, List<Value> arguments) implements Instruction {
        Call { arguments = List.copyOf(arguments); }
    }
    enum Compare { EQ, NE, LT, LE, GT, GE }
    record Region(List<Instruction> instructions, Value result) {
        Region { instructions = List.copyOf(instructions); }
    }
    record Branch(Compare compare, Value left, Value right, Region yes, Region no) {}
    record Body(int arity, List<Instruction> instructions, Value result, Branch branch) {
        Body { instructions = List.copyOf(instructions); }
        Body(int arity,List<Instruction> instructions,Value result) {
            this(arity,instructions,result,null);
        }
    }
    private static IllegalArgumentException deny(String why) {
        return new IllegalArgumentException("E_LINKED_SCALAR_MIR_V1: " + why);
    }
    private static void value(Value v,int arity,int limit) {
        if (v instanceof Constant) return;
        if (v instanceof Parameter p && p.index>=0 && p.index<arity) return;
        if (v instanceof Temporary t && t.index>=0 && t.index<limit) return;
        throw deny("undefined value");
    }
    // Logical work units: one per invocation plus one per executed MIR
    // instruction, including each call instruction. Not elapsed time or bytes.
    static final long MAX_WORK = 65_536;
    static final int MAX_DEPTH = 16;
    record Cost(long work, int depth) {}

    static Cost verify(Map<Integer,Body> bodies,int entry,int arity) {
        if(bodies.isEmpty() || bodies.size()>64 || !bodies.containsKey(entry)
                || bodies.get(entry).arity!=arity) throw deny("entry inventory");
        for(int id=0;id<bodies.size();id++) {
            Body b=bodies.get(id);
            if(b==null || b.arity<0 || b.arity>8 || b.instructions.size()>256)
                throw deny("function inventory");
            verifyRegion(b.instructions,b.arity,0,bodies);
            int prefix=b.instructions.size();
            if(b.branch==null) {
                value(b.result,b.arity,prefix);
            } else {
                Branch branch=b.branch;
                if(b.result!=null || branch.compare==null || branch.yes==null || branch.no==null)
                    throw deny("terminal branch shape");
                if(prefix+1L+branch.yes.instructions.size()+branch.no.instructions.size()>256)
                    throw deny("function inventory");
                value(branch.left,b.arity,prefix);value(branch.right,b.arity,prefix);
                for(Region arm:List.of(branch.yes,branch.no)) {
                    verifyRegion(arm.instructions,b.arity,prefix,bodies);
                    value(arm.result,b.arity,prefix+arm.instructions.size());
                }
            }
        }
        Set<Integer> active=new HashSet<>(),done=new HashSet<>();
        for(int id:bodies.keySet()) visit(id,bodies,active,done);
        // Every emitted body can be invoked; reject an excessive unreachable
        // body too. Count each call site, not only unique graph edges.
        var costs = new HashMap<Integer,Cost>();
        for(int id=0;id<bodies.size();id++) cost(id,bodies,costs);
        return costs.get(entry);
    }

    private static void verifyRegion(List<Instruction> instructions,int arity,int prefix,Map<Integer,Body> bodies) {
        for(int i=0;i<instructions.size();i++) {
            Instruction ins=instructions.get(i);
            int limit=prefix+i;
            if(ins instanceof Arithmetic a) {
                if(a.op==null)throw deny("arithmetic opcode");
                value(a.left,arity,limit);value(a.right,arity,limit);
            } else if(ins instanceof Call c) {
                Body target=bodies.get(c.target);
                if(target==null || target.arity!=c.arguments.size())throw deny("call ABI");
                for(Value arg:c.arguments)value(arg,arity,limit);
            } else throw deny("instruction");
        }
    }
    private static Cost cost(int id,Map<Integer,Body> bodies,Map<Integer,Cost> memo) {
        Cost known=memo.get(id);
        if(known!=null)return known;
        Body body=bodies.get(id);
        Cost prefix=regionCost(body.instructions,bodies,memo);
        long work=boundedAdd(1,prefix.work);
        int depth=prefix.depth;
        if(body.branch!=null) {
            Cost yes=regionCost(body.branch.yes.instructions,bodies,memo);
            Cost no=regionCost(body.branch.no.instructions,bodies,memo);
            work=boundedAdd(boundedAdd(work,1),Math.max(yes.work,no.work));
            depth=Math.max(depth,Math.max(yes.depth,no.depth));
        }
        Cost result=new Cost(work,depth);
        memo.put(id,result);
        return result;
    }
    private static long boundedAdd(long a,long b) {
        if(a>MAX_WORK || b>MAX_WORK-a)throw deny("execution work budget");
        return a+b;
    }
    private static Cost regionCost(List<Instruction> instructions,Map<Integer,Body> bodies,Map<Integer,Cost> memo) {
        long work=instructions.size();
        int depth=1;
        for(Instruction ins:instructions) {
            if(ins instanceof Call call) {
                Cost callee=cost(call.target,bodies,memo);
                // Check before addition. All memoized costs are within bounds.
                work=boundedAdd(work,callee.work);
                depth=Math.max(depth,1+callee.depth);
                if(depth>MAX_DEPTH)throw deny("call depth budget");
            }
        }
        return new Cost(work,depth);
    }
    private static void visit(int id,Map<Integer,Body> bodies,Set<Integer> active,Set<Integer> done) {
        if(done.contains(id))return;
        if(!active.add(id))throw deny("recursive calls");
        Body body=bodies.get(id);
        visitRegion(body.instructions,bodies,active,done);
        if(body.branch!=null) {
            visitRegion(body.branch.yes.instructions,bodies,active,done);
            visitRegion(body.branch.no.instructions,bodies,active,done);
        }
        active.remove(id);done.add(id);
    }
    private static void visitRegion(List<Instruction> instructions,Map<Integer,Body> bodies,Set<Integer> active,Set<Integer> done) {
        for(Instruction ins:instructions)
            if(ins instanceof Call c)visit(c.target,bodies,active,done);
    }
    private static String c(Value v) {
        return switch(v) {
            case Parameter p -> "p"+p.index;
            case Temporary t -> "t"+t.index;
            case Constant k -> k.value==Long.MIN_VALUE ? "INT64_MIN"
                    : k.value<0 ? "(-INT64_C("+(-k.value)+"))" : "INT64_C("+k.value+")";
        };
    }
    static String emitVerified(Map<Integer,Body> input,int entry,int arity,boolean library) {
        Map<Integer,Body> bodies=Map.copyOf(input);
        verify(bodies,entry,arity);
        var out=new StringBuilder("""
                #include <stdint.h>
                #include <inttypes.h>
                #include <stdio.h>
                #include <stdlib.h>
                void atto_overflow(void) {
                  fputs("ORES_I64_OVERFLOW\\n", stderr);
                  exit(70);
                }
                """);
        for(int i=0;i<bodies.size();i++)out.append(signature(i,bodies.get(i).arity)).append(";\n");
        for(int id=0;id<bodies.size();id++) {
            Body b=bodies.get(id);
            out.append(signature(id,b.arity)).append(" {\n");
            for(int i=0;i<b.arity;i++)out.append("  (void)p").append(i).append(";\n");
            emitRegion(out,b.instructions,0);
            if(b.branch==null)out.append("  return ").append(c(b.result)).append(";\n");
            else {
                Branch branch=b.branch;
                String op=switch(branch.compare) {
                    case EQ -> "==";case NE -> "!=";case LT -> "<";
                    case LE -> "<=";case GT -> ">";case GE -> ">=";
                };
                out.append("  if (").append(c(branch.left)).append(" ").append(op)
                        .append(" ").append(c(branch.right)).append(") {\n");
                emitRegion(out,branch.yes.instructions,b.instructions.size());
                out.append("  return ").append(c(branch.yes.result)).append(";\n  } else {\n");
                emitRegion(out,branch.no.instructions,b.instructions.size());
                out.append("  return ").append(c(branch.no.result)).append(";\n  }\n");
            }
            out.append("}\n");
        }
        if(library) {
            var args=new ArrayList<String>();var values=new ArrayList<String>();
            for(int i=0;i<arity;i++){args.add("int64_t a"+i);values.add("a"+i);}
            out.append("int64_t atto_guest(").append(args.isEmpty()?"void":String.join(", ",args))
                    .append(") { return atto_f").append(entry).append("(")
                    .append(String.join(", ",values)).append("); }\n");
        } else {
            if(arity!=0)throw deny("main arity");
            out.append("int main(void) {\n  int64_t result = atto_f").append(entry)
                    .append("();\n  printf(\"%\" PRId64 \"\\n\", result);\n  return 0;\n}\n");
        }
        return out.toString();
    }
    private static void emitRegion(StringBuilder out,List<Instruction> instructions,int prefix) {
            for(int j=0;j<instructions.size();j++) {
                int i=prefix+j;
                switch(instructions.get(j)) {
                    case Arithmetic a -> {
                        String op=switch(a.op){case ADD -> "add";case SUB -> "sub";case MUL -> "mul";};
                        out.append("  int64_t t").append(i).append(";\n  if (__builtin_").append(op)
                                .append("_overflow(").append(c(a.left)).append(", ").append(c(a.right))
                                .append(", &t").append(i).append(")) atto_overflow();\n");
                    }
                    case Call call -> out.append("  int64_t t").append(i).append(" = atto_f")
                            .append(call.target).append("(").append(String.join(", ",call.arguments.stream()
                                    .map(LinkedScalarMir::c).toList())).append(");\n");
                }
                // An unused initializer may still trap; retain the operation
                // and avoid unused-variable diagnostics in strict C builds.
                out.append("  (void)t").append(i).append(";\n");
            }
    }
    private static String signature(int id,int arity) {
        var args=new ArrayList<String>();
        for(int i=0;i<arity;i++)args.add("int64_t p"+i);
        return "int64_t atto_f"+id+"("+(args.isEmpty()?"void":String.join(", ",args))+")";
    }
}
