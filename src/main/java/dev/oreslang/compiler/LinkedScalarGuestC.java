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
        return emit(sources, entry, "main", 0, false, 0);
    }

    /**
     * Export a public closed int function as atto_guest(int64_t ...).
     * The caller owns input decoding and output. No C main, Java runtime,
     * parser, or interpreter is needed at guest execution time.
     */
    public static String emitFunction(Map<String,String> sources, String entry,
                                      String function, int arity) {
        if (function == null || arity < 0 || arity > 8) throw deny("entry ABI");
        return emit(sources, entry, function, arity, true, 0);
    }

    /**
     * Experimental opt-in call-free single-function source-to-block C ABI.
     * Returns a status and writes the result through the caller-owned output.
     * The existing linked emitter remains the default, with no fallback.
     */
    public static String emitStackFunction(Map<String,String> sources, String entry,
                                           String function, int arity) {
        if (function == null || arity < 0 || arity > 8) throw deny("entry ABI");
        return emit(sources, entry, function, arity, true, 1);
    }

    /** Opt-in linked stack profile: bounded inline expansion of straight-line callees. */
    public static String emitLinkedStackFunction(Map<String,String> sources,String entry,
                                                 String function,int arity) {
        if (function == null || arity < 0 || arity > 8) throw deny("entry ABI");
        return emit(sources,entry,function,arity,true,2);
    }

    /** Opt-in scalar wrapper retargeting; all actual producer instructions remain eager.
     * Closed executable only; not a general Java/Graal call optimizer.
     */
    public static String emitProjectedWrapperFunction(Map<String,String> sources,String entry,
                                                      String function,int arity) {
        if(function==null || arity<0 || arity>8) throw deny("entry ABI");
        return emit(sources,entry,function,arity,true,3);
    }

    private static String emit(Map<String,String> sources, String entry,
                               String function, int arity, boolean library, int stack) {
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
            if (raw.imports().stream().anyMatch(i -> i.names().stream()
                    .anyMatch(dev.oreslang.ast.ExtensionMethods::isExtension))
                    || raw.modules().stream().flatMap(m -> m.declarations().stream())
                    .anyMatch(d -> d instanceof Ast.FunctionDecl f
                            && dev.oreslang.ast.ExtensionMethods.isExtension(f.name())))
                throw deny("E_UNSUPPORTED: extension methods have no scalar C lowering");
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
                        || f.parameters().size()>8 || f.body().isEmpty() || f.body().size()>65
                        || !(f.body().getLast() instanceof Ast.ReturnStmt || f.body().getLast() instanceof Ast.IfStmt))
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
        var bodies = new TreeMap<Integer,LinkedScalarMir.Body>();
        for(Unit unit:units.values()) {
            for(Function f:unit.functions.values()) {
                var env=new HashMap<String,LinkedScalarMir.Value>();
                for(int j=0;j<f.decl.parameters().size();j++)
                    env.put(f.decl.parameters().get(j).name(),new LinkedScalarMir.Parameter(j));
                var lower=new Lower(units,unit,env);
                // Locals are immutable SSA aliases, not new mutable storage.
                // Lower each initializer in source order even if its binding is unused:
                // checked arithmetic and calls can trap.
                var statements=f.decl.body();
                for(int j=0;j<statements.size()-1;j++) {
                    if(!(statements.get(j) instanceof Ast.BindingStmt b)
                            || b.kind()!=Ast.BindingKind.CONST || b.mutableReferent()
                            || b.inferredTypeName()!=null || !integer(b.declaredType())
                            || b.initializer()==null || env.containsKey(b.name())
                            || unit.names.containsKey(b.name()))
                        throw deny("explicit immutable int local without shadowing required");
                    var value=lower.expr(b.initializer(),0);
                    env.put(b.name(),value);
                }
                Ast.Stmt terminal=statements.getLast();
                if(terminal instanceof Ast.ReturnStmt ret && ret.value()!=null) {
                    var result=lower.expr(ret.value(),0);
                    bodies.put(f.id,new LinkedScalarMir.Body(f.decl.parameters().size(),lower.instructions,result));
                } else if(terminal instanceof Ast.IfStmt conditional && conditional.branches().size()==1) {
                    var arm=conditional.branches().getFirst();
                    if(!(arm.condition() instanceof Ast.BinaryExpr test))throw deny("signed comparison required");
                    var compare=switch(test.valueOperator()) {
                        case "eq" -> LinkedScalarMir.Compare.EQ;
                        case "neq" -> LinkedScalarMir.Compare.NE;
                        case "<" -> LinkedScalarMir.Compare.LT;
                        case "<=" -> LinkedScalarMir.Compare.LE;
                        case ">" -> LinkedScalarMir.Compare.GT;
                        case ">=" -> LinkedScalarMir.Compare.GE;
                        default -> throw deny("unsupported branch comparison");
                    };
                    var left=lower.expr(test.left(),0);
                    var right=lower.expr(test.right(),0);
                    var yes=lower.arm(arm.body());
                    var no=lower.arm(conditional.elseBody());
                    bodies.put(f.id,new LinkedScalarMir.Body(f.decl.parameters().size(),lower.instructions,null,
                            new LinkedScalarMir.Branch(compare,left,right,yes,no)));
                } else throw deny("terminal return or two-way returning branch required");
            }
        }
        if (stack == 3) {
            var privateSingleReturn=new HashSet<Integer>();
            for(Unit unit:units.values()) for(Function f:unit.functions.values())
                if(f.decl.visibility()==Ast.Visibility.PRIVATE && f.decl.body().size()==1 &&
                        f.decl.body().getFirst() instanceof Ast.ReturnStmt) privateSingleReturn.add(f.id);
            var optimized=ScalarProjectedWrapperElision.elide(bodies,start.id,arity,privateSingleReturn);
            return LinkedScalarMir.emitVerified(optimized.bodies(),start.id,arity,library);
        }
        if (stack != 0) {
            LinkedScalarMir.verify(bodies,start.id,arity);
            if (stack==2) return ScalarBlockSourceBridge.emit(ScalarLinkedStackInline.expand(bodies,start.id,arity));
            if (bodies.size()!=1) throw deny("stack profile requires a single function");
            return ScalarBlockSourceBridge.emit(bodies.get(start.id));
        }
        return LinkedScalarMir.emitVerified(bodies,start.id,arity,library);
    }

    private static final class Lower {
        final Map<String,Unit> units;
        final Unit unit;
        final Map<String,LinkedScalarMir.Value> env;
        final List<LinkedScalarMir.Instruction> instructions=new ArrayList<>();
        int count;
        Lower(Map<String,Unit> units,Unit unit,Map<String,LinkedScalarMir.Value> env) {
            this.units=units;this.unit=unit;this.env=env;
        }
        LinkedScalarMir.Region arm(List<Ast.Stmt> statements) {
            if(statements.size()!=1 || !(statements.getFirst() instanceof Ast.ReturnStmt ret) || ret.value()==null)
                throw deny("each terminal branch arm must contain exactly one return");
            var arm=new Lower(units,unit,new HashMap<>(env));
            arm.instructions.addAll(instructions);
            arm.count=count;
            var result=arm.expr(ret.value(),0);
            int prefix=instructions.size();
            return new LinkedScalarMir.Region(arm.instructions.subList(prefix,arm.instructions.size()),result);
        }
        LinkedScalarMir.Value append(LinkedScalarMir.Instruction ins) {
            var result=new LinkedScalarMir.Temporary(instructions.size());
            instructions.add(ins);
            return result;
        }
        LinkedScalarMir.Value expr(Ast.Expr e,int depth) {
            if(depth>32 || ++count>256)throw deny("expression budget");
            if(e instanceof Ast.LiteralExpr l && l.value() instanceof Long n)
                return new LinkedScalarMir.Constant(n);
            if(e instanceof Ast.NameExpr n && env.containsKey(n.name()))return env.get(n.name());
            if(e instanceof Ast.BinaryExpr b) {
                LinkedScalarMir.Op op=switch(b.operator()) {
                    case "+" -> LinkedScalarMir.Op.ADD;
                    case "-" -> LinkedScalarMir.Op.SUB;
                    case "*" -> LinkedScalarMir.Op.MUL;
                    default -> throw deny("unsupported binary operation");
                };
                var left=expr(b.left(),depth+1);
                var right=expr(b.right(),depth+1);
                return append(new LinkedScalarMir.Arithmetic(op,left,right));
            }
            if(e instanceof Ast.UnaryExpr u && u.operator().equals("-"))
                return append(new LinkedScalarMir.Arithmetic(LinkedScalarMir.Op.SUB,
                        new LinkedScalarMir.Constant(0),expr(u.operand(),depth+1)));
            if(e instanceof Ast.CallExpr call && call.origin()==Ast.CallOrigin.DIRECT
                    && !call.typeArgumentsPresent() && call.callee() instanceof Ast.NameExpr n
                    && !env.containsKey(n.name())) {
                Key key=unit.names.get(n.name());
                if(key==null)throw deny("unbound direct call");
                Function f=units.get(key.unit).functions.get(key.name);
                if(f.decl.parameters().size()!=call.arguments().size())throw deny("call arity");
                var args=new ArrayList<LinkedScalarMir.Value>();
                for(Ast.Expr arg:call.arguments())args.add(expr(arg,depth+1));
                return append(new LinkedScalarMir.Call(f.id,args));
            }
            throw deny("unsupported scalar expression");
        }
    }
}
