package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Closed i64-only straight-line MIR. No public unverified emission entry. */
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
    record Body(int arity, List<Instruction> instructions, Value result) {
        Body { instructions = List.copyOf(instructions); }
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
            for(int i=0;i<b.instructions.size();i++) {
                Instruction ins=b.instructions.get(i);
                if(ins instanceof Arithmetic a) {
                    if(a.op==null)throw deny("arithmetic opcode");
                    value(a.left,b.arity,i);value(a.right,b.arity,i);
                } else if(ins instanceof Call c) {
                    Body target=bodies.get(c.target);
                    if(target==null || target.arity!=c.arguments.size())throw deny("call ABI");
                    for(Value arg:c.arguments)value(arg,b.arity,i);
                } else throw deny("instruction");
            }
            value(b.result,b.arity,b.instructions.size());
        }
        Set<Integer> active=new HashSet<>(),done=new HashSet<>();
        for(int id:bodies.keySet()) visit(id,bodies,active,done);
        // Every emitted body can be invoked; reject an excessive unreachable
        // body too. Count each call site, not only unique graph edges.
        var costs = new HashMap<Integer,Cost>();
        for(int id=0;id<bodies.size();id++) cost(id,bodies,costs);
        return costs.get(entry);
    }

    private static Cost cost(int id,Map<Integer,Body> bodies,Map<Integer,Cost> memo) {
        Cost known=memo.get(id);
        if(known!=null)return known;
        Body body=bodies.get(id);
        long work=1L+body.instructions.size();
        int depth=1;
        for(Instruction ins:body.instructions) {
            if(ins instanceof Call call) {
                Cost callee=cost(call.target,bodies,memo);
                // Check before addition. All memoized costs are within bounds.
                if(callee.work>MAX_WORK-work)throw deny("execution work budget");
                work+=callee.work;
                depth=Math.max(depth,1+callee.depth);
                if(depth>MAX_DEPTH)throw deny("call depth budget");
            }
        }
        Cost result=new Cost(work,depth);
        memo.put(id,result);
        return result;
    }
    private static void visit(int id,Map<Integer,Body> bodies,Set<Integer> active,Set<Integer> done) {
        if(done.contains(id))return;
        if(!active.add(id))throw deny("recursive calls");
        for(Instruction ins:bodies.get(id).instructions)
            if(ins instanceof Call c)visit(c.target,bodies,active,done);
        active.remove(id);done.add(id);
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
            for(int i=0;i<b.instructions.size();i++) {
                switch(b.instructions.get(i)) {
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
            out.append("  return ").append(c(b.result)).append(";\n}\n");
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
    private static String signature(int id,int arity) {
        var args=new ArrayList<String>();
        for(int i=0;i<arity;i++)args.add("int64_t p"+i);
        return "int64_t atto_f"+id+"("+(args.isEmpty()?"void":String.join(", ",args))+")";
    }
}
