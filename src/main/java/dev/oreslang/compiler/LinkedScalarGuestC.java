package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Experimental closed scalar guest lowering. Fresh strict admission precedes
 * emission. No interpreter fallback, dynamic dispatch, heap or actor claims.
 * Output targets GCC/Clang C11 checked-overflow builtins.
 */
public final class LinkedScalarGuestC {
    private LinkedScalarGuestC() {}
    private record Key(String unit, String name) {}
    private record Function(int id, Ast.FunctionDecl decl) {}
    private record Unit(Map<String,Key> names, Map<String,Function> functions) {}
    private static IllegalArgumentException deny(String detail) {
        return new IllegalArgumentException("E_LINKED_SCALAR_GUEST_C_V1: " + detail);
    }
    private static boolean integer(Ast.TypeRef type) {
        return type != null && type.name().equals("int") &&
                type.arguments().isEmpty() && !type.inferArguments();
    }

    /** Returns complete C only after every source unit and function is admitted. */
    public static String emit(Map<String,String> sources, String entry) {
        return emit(sources, entry, "main", 0, false);
    }

    /**
     * Export a public closed int function as atto_guest(int64_t ...).
     * The caller owns input decoding and output. No C main, Java runtime,
     * parser, or interpreter is needed at guest execution time.
     */
    public static String emitFunction(Map<String,String> sources, String entry,
                                      String function, int arity) {
        if (function == null || arity < 0 || arity > 8) throw deny("entry ABI");
        return emit(sources, entry, function, arity, true);
    }

    private static String emit(Map<String,String> sources, String entry,
                               String function, int arity, boolean library) {
        if (sources == null || sources.isEmpty() || sources.size() > 32 || entry == null)
            throw deny("bounded source inventory required");
        var input = new TreeMap<String,String>();
        for (var e : sources.entrySet()) {
            if (e.getKey() == null || !e.getKey().matches("[A-Za-z_][A-Za-z_0-9/-]{0,127}\\.atto")
                    || e.getKey().contains("//") || e.getValue() == null || e.getValue().length() > 16384)
                throw deny("canonical bounded .atto source required");
            input.put(e.getKey(),e.getValue());
        }
        if (!input.containsKey(entry)) throw deny("missing entry");
        var checked = new IncrementalCompiler().compileStrictAtto(input);
        var units = new LinkedHashMap<String,Unit>();
        int next = 0;
        for (var e : input.entrySet()) {
            // Reject unsupported syntax using the raw production parser too:
            // annotation expansion must not silently discard unsupported intent.
            Ast.Program raw = Parser.parseStrictAtto(e.getValue());
            Ast.Program program = checked.units().get(e.getKey()).program();
            if (raw.namespace() != null || !raw.exports().isEmpty() || raw.modules().size()!=1
                    || !raw.modules().getFirst().name().equals(Parser.ROOT_MODULE)
                    || !raw.equals(program)) throw deny("file-root scalar declarations only");
            var root = raw.modules().getFirst();
            if (!root.annotations().isEmpty() || !root.contracts().isEmpty())
                throw deny("module metadata");
            var functions = new LinkedHashMap<String,Function>();
            var names = new HashMap<String,Key>();
            for (Ast.Decl declaration : root.declarations()) {
                if (!(declaration instanceof Ast.FunctionDecl f)
                        || f.kind()!=Ast.CallableKind.FNC || f.actorKind()!=Ast.ActorKind.NONE
                        || f.async() || f.suspends() || f.generator() || f.structural()
                        || f.nonLexical() || f.trapped() || !f.annotations().isEmpty()
                        || !f.genericParameters().isEmpty() || !f.genericSpecs().isEmpty()
                        || !f.effects().isEmpty() || !integer(f.returnType())
                        || f.parameters().size()>8 || f.body().size()!=1
                        || !(f.body().getFirst() instanceof Ast.ReturnStmt ret) || ret.value()==null)
                    throw deny("unsupported function shape");
                var parameters = new HashSet<String>();
                for (var p : f.parameters()) {
                    if (!integer(p.type()) || p.structural() || p.mutable() || p.consuming()
                            || !parameters.add(p.name())) throw deny("unsupported parameter");
                }
                if (next>=64 || functions.putIfAbsent(f.name(),new Function(next++,f))!=null)
                    throw deny("duplicate or excessive function inventory");
                names.put(f.name(),new Key(e.getKey(),f.name()));
            }
            units.put(e.getKey(),new Unit(names,functions));
        }
        for (var e : input.entrySet()) {
            Unit unit=units.get(e.getKey());
            var program=checked.units().get(e.getKey()).program();
            Set<String> targets=new HashSet<>();
            for (Ast.ImportDecl imported : program.imports()) {
                if (imported.kind()!=Ast.ImportKind.FUNCTION || imported.wildcard()
                        || imported.namespace()!=null || imported.names().isEmpty()
                        || !imported.path().startsWith("./") || !imported.path().endsWith(".atto"))
                    throw deny("explicit relative named function imports only");
                String target=ImportGraph.resolveImportUnitId(e.getKey(),imported,units.keySet());
                if (target==null || !units.containsKey(target)) throw deny("unresolved import");
                targets.add(target);
                for (String name : imported.names()) {
                    Function f=units.get(target).functions.get(name);
                    if (f==null || f.decl.visibility()!=Ast.Visibility.PUBLIC
                            || unit.names.putIfAbsent(name,new Key(target,name))!=null)
                        throw deny("ambiguous or nonpublic import");
                }
            }
            if (!targets.equals(checked.units().get(e.getKey()).dependencies()))
                throw deny("resolved dependency mismatch");
        }
        Function start=units.get(entry).functions.get(function);
        if (start==null || start.decl.visibility()!=Ast.Visibility.PUBLIC || start.decl.parameters().size()!=arity)
            throw deny("public int entry with exact arity required");
        var bodies = new TreeMap<Integer,String>();
        var edges = new HashMap<Integer,Set<Integer>>();
        for (Unit unit : units.values()) {
            for (Function f : unit.functions.values()) {
                var out=new StringBuilder(signature(f)).append(" {\n");
                var env=new HashMap<String,String>();
                for (int i=0;i<f.decl.parameters().size();i++)
                    { env.put(f.decl.parameters().get(i).name(),"p"+i); out.append("  (void)p").append(i).append(";\n"); }
                var lower=new Lower(units,unit,env,out);
                String result=lower.expr(((Ast.ReturnStmt)f.decl.body().getFirst()).value(),0);
                out.append("  return ").append(result).append(";\n}\n");
                bodies.put(f.id,out.toString());edges.put(f.id,lower.calls);
            }
        }
        // Acyclic calls give this v1 a finite stack bound; no recursive fallback.
        for (int id : bodies.keySet()) acyclic(id,edges,new HashSet<>(),new HashSet<>());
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
        for (Unit unit:units.values()) for (Function f:unit.functions.values())
            out.append(signature(f)).append(";\n");
        bodies.values().forEach(out::append);
        if (library) {
            var args=new ArrayList<String>();
            var values=new ArrayList<String>();
            for(int i=0;i<arity;i++) { args.add("int64_t a"+i); values.add("a"+i); }
            out.append("int64_t atto_guest(")
                    .append(args.isEmpty()?"void":String.join(", ",args))
                    .append(") { return atto_f").append(start.id).append("(")
                    .append(String.join(", ",values)).append("); }\n");
        } else {
            out.append("int main(void) {\n  int64_t result = atto_f").append(start.id)
                    .append("();\n  printf(\"%\" PRId64 \"\\n\", result);\n  return 0;\n}\n");
        }
        return out.toString();
    }

    private static String signature(Function f) {
        var args=new ArrayList<String>();
        for(int i=0;i<f.decl.parameters().size();i++)args.add("int64_t p"+i);
        return "int64_t atto_f"+f.id+"("+(args.isEmpty()?"void":String.join(", ",args))+")";
    }
    private static void acyclic(int id,Map<Integer,Set<Integer>> edges,Set<Integer> active,Set<Integer> done) {
        if(done.contains(id))return;
        if(!active.add(id))throw deny("recursive calls");
        for(int dep:edges.get(id))acyclic(dep,edges,active,done);
        active.remove(id);done.add(id);
    }
    private static final class Lower {
        final Map<String,Unit> units;
        final Unit unit;
        final Map<String,String> env;
        final StringBuilder out;
        final Set<Integer> calls=new HashSet<>();
        int count;
        Lower(Map<String,Unit> units,Unit unit,Map<String,String> env,StringBuilder out) {
            this.units=units;this.unit=unit;this.env=env;this.out=out;
        }
        String expr(Ast.Expr e,int depth) {
            if(depth>32 || ++count>256)throw deny("expression budget");
            if(e instanceof Ast.LiteralExpr l && l.value() instanceof Long n) {
                if(n==Long.MIN_VALUE)return "INT64_MIN";
                return n<0?"(-INT64_C("+(-n)+"))":"INT64_C("+n+")";
            }
            if(e instanceof Ast.NameExpr n && env.containsKey(n.name()))return env.get(n.name());
            if(e instanceof Ast.BinaryExpr b) {
                String op=switch(b.operator()) {
                    case "+" -> "add";case "-" -> "sub";case "*" -> "mul";
                    default -> throw deny("unsupported binary operation");
                };
                String left=expr(b.left(),depth+1),right=expr(b.right(),depth+1);
                return checked(op,left,right);
            }
            if(e instanceof Ast.UnaryExpr u && u.operator().equals("-"))
                return checked("sub","INT64_C(0)",expr(u.operand(),depth+1));
            if(e instanceof Ast.CallExpr call && call.origin()==Ast.CallOrigin.DIRECT
                    && !call.typeArgumentsPresent() && call.callee() instanceof Ast.NameExpr n
                    && !env.containsKey(n.name())) {
                Key key=unit.names.get(n.name());
                if(key==null)throw deny("unbound direct call");
                Function f=units.get(key.unit).functions.get(key.name);
                if(f.decl.parameters().size()!=call.arguments().size())throw deny("call arity");
                var args=new ArrayList<String>();
                for(Ast.Expr arg:call.arguments())args.add(expr(arg,depth+1));
                String tmp="t"+count++;
                out.append("  int64_t ").append(tmp).append(" = atto_f").append(f.id)
                        .append("(").append(String.join(", ",args)).append(");\n");
                calls.add(f.id);return tmp;
            }
            throw deny("unsupported scalar expression");
        }
        String checked(String op,String left,String right) {
            String tmp="t"+count++;
            out.append("  int64_t ").append(tmp).append(";\n")
                    .append("  if (__builtin_").append(op).append("_overflow(")
                    .append(left).append(", ").append(right).append(", &").append(tmp)
                    .append(")) atto_overflow();\n");
            return tmp;
        }
    }
}
