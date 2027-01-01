package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.ast.CheckedDispatchPlansV1;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.DirectNamedCallV1;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Opt-in, closed source-to-C AOT slice. Strict production parsing, type and
 * ownership admission precede lowering. Not the canonical Graal runtime or
 * a general Atto ABI: only local acyclic fncs, scalar results, finite
 * int/bool Tuple values, direct calls and checked i64 arithmetic.
 * Names and Tuple shapes are compiler metadata only; no guest heap storage.
 */
public final class DirectTupleNativeAotV1 {
    private DirectTupleNativeAotV1() {}
    private static final Ast.TypeRef INT = Ast.TypeRef.simple("int");
    private static final Ast.TypeRef BOOL = Ast.TypeRef.simple("bool");
    private static IllegalArgumentException denied(String why) {
        return new IllegalArgumentException("E_FLAT_TUPLE_AOT_PROFILE: " + why);
    }
    /** Returns complete C11 source only after the entire reachable graph lowers. */
    public static String emitC(String source) {
        return new Lowerer(OresCompiler.parseAndTypeCheckStrictAtto(source)).emit();
    }
    /**
     * Explicit compatibility-profile source-to-C path for the three
     * registered Spin scalar libraries only. Every source unit is parsed,
     * linked, type-checked and ownership-checked by IncrementalCompiler.
     * No project, filesystem, package, transitive or opaque imports.
     */
    public static String emitRegisteredSpinC(String source) {
        if (source == null || source.length() > 32768) throw denied("registered source budget");
        Ast.Program parsed = Parser.parse(source);
        if (parsed.imports().isEmpty() || parsed.imports().size() > 3
                || parsed.namespace()!=null || !parsed.exports().isEmpty())
            throw denied("registered module import boundary");
        String entry="@source/spin-native.atto";
        Map<String,String> sources=new LinkedHashMap<>();
        Map<String,String> resolutions=new LinkedHashMap<>();
        Map<String,String> aliases=new LinkedHashMap<>();
        sources.put(entry,source);
        for (Ast.ImportDecl imported:parsed.imports()) {
            String expected=switch(imported.path()) {
                case "atto.alloc/budget_growth_v2" -> "budget_growth_v2";
                case "atto.core/utf8_width_v1" -> "utf8_width_v1";
                case "atto.std/html_text_width_v1" -> "html_text_width_v1";
                default -> throw denied("unknown registered scalar module");
            };
            if (imported.kind()!=Ast.ImportKind.MODULE || imported.wildcard()
                    || !imported.names().equals(List.of(expected)) || imported.namespace()!=null)
                throw denied("registered module requires exact declared name");
            var library=dev.oreslang.stdlib.CoreLibrarySources.libraryUnit(imported.path());
            String id=library.unitId();
            if (aliases.putIfAbsent(expected,id)!=null || resolutions.putIfAbsent(imported.path(),id)!=null)
                throw denied("duplicate registered module");
            String bytes;
            try { bytes=dev.oreslang.stdlib.CoreLibrarySources.librarySource(library); }
            catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
            if (bytes.length()>16384 || sources.putIfAbsent(id,bytes)!=null)
                throw denied("registered unit budget or identity");
            var unit=Parser.parse(bytes);
            if (!unit.imports().isEmpty() || !unit.exports().isEmpty() || unit.namespace()!=null)
                throw denied("registered module must be closed");
        }
        var build=new IncrementalCompiler().compile(sources,Map.of(entry,resolutions));
        return new Lowerer(build,entry,aliases).emit();
    }
    private record Value(Ast.TypeRef type, List<String> leaves) {
        Value { leaves = List.copyOf(leaves); }
    }
    private static final class Lowerer {
        final Map<Ast.CallExpr, CheckedDispatchPlansV1.Plan> dispatch = new IdentityHashMap<>();
        final Map<String, Ast.FunctionDecl> functions = new LinkedHashMap<>();
        final Map<Ast.FunctionDecl,Map<String,Ast.FunctionDecl>> scopes = new IdentityHashMap<>();
        final Map<String,Map<String,Ast.FunctionDecl>> importedModules = new LinkedHashMap<>();
        final Map<Ast.FunctionDecl, String> symbols = new IdentityHashMap<>();
        final Map<Ast.FunctionDecl, Boolean> active = new IdentityHashMap<>();
        final Map<Ast.FunctionDecl, Boolean> done = new IdentityHashMap<>();
        final StringBuilder code = new StringBuilder("#include <stdint.h>\n#include <stddef.h>\n");
        int nodes;
        Lowerer(Ast.Program program) {
            if (!program.imports().isEmpty() || !program.exports().isEmpty()
                    || program.namespace() != null || program.modules().size() != 1
                    || !Parser.ROOT_MODULE.equals(program.modules().getFirst().name()))
                throw denied("requires one closed root module");
            addUnit(program,Parser.ROOT_MODULE,functions);
        }
        Lowerer(IncrementalCompiler.BuildResult build,String entry,Map<String,String> aliases) {
            var entryProgram=build.units().get(entry).program();
            addUnit(entryProgram,Parser.ROOT_MODULE,functions);
            for(var imported:aliases.entrySet()) {
                var unit=build.units().get(imported.getValue());
                if(unit==null)throw denied("missing checked registered unit");
                Map<String,Ast.FunctionDecl> scope=new LinkedHashMap<>();
                addUnit(unit.program(),imported.getKey(),scope);
                importedModules.put(imported.getKey(),scope);
            }
        }
        void addUnit(Ast.Program program,String moduleName,Map<String,Ast.FunctionDecl> scope) {
            dispatch.putAll(CheckedDispatchPlansV1.forProgram(program));
            boolean found=false;
            for (Ast.ModuleDecl module:program.modules()) {
                if(!module.name().equals(moduleName)) {
                    if(!module.name().equals(Parser.ROOT_MODULE) || !module.declarations().isEmpty())
                        throw denied("unexpected module in closed scalar graph");
                    continue;
                }
                if(found || !module.annotations().isEmpty() || !module.contracts().isEmpty())
                    throw denied("unexpected module metadata");
                found=true;
                for(Ast.Decl d:module.declarations()) {
                    if(!(d instanceof Ast.FunctionDecl f) || symbols.size()>=64
                            || scope.putIfAbsent(f.name(),f)!=null)
                        throw denied("only unique local functions are supported");
                    validate(f);
                    symbols.put(f,"atto_f"+symbols.size());
                    scopes.put(f,scope);
                }
            }
            if(!found)throw denied("missing checked module");
        }
        static void validate(Ast.FunctionDecl f) {
            if (f.kind() != Ast.CallableKind.FNC || f.async() || f.suspends() || f.generator()
                    || f.trapped() || f.nonLexical() || f.structural()
                    || f.actorKind() != Ast.ActorKind.NONE || !f.genericParameters().isEmpty()
                    || !f.annotations().isEmpty() || !f.effects().equals(Ast.EffectSpec.none())
                    || (!INT.equals(f.returnType()) && !BOOL.equals(f.returnType()))
                    || f.parameters().size() > 64 || f.body().isEmpty() || f.body().size() > 128)
                throw denied("only bounded, non-effectful local scalar functions");
            int[] budget = {4096};
            int count = 0;
            for (Ast.Param p : f.parameters()) {
                if (p.mutable() || p.structural() || p.consuming()) throw denied("non-Copy formal");
                count = Math.addExact(count, width(p.type(), 0, budget));
                if (count > 256) throw denied("native scalar slot budget");
            }
        }
        static int width(Ast.TypeRef type, int depth, int[] budget) {
            if (depth > 32 || --budget[0] < 0 || type == null || type.isBorrow() || type.inferArguments())
                throw denied("finite Copy product budget or type");
            if (INT.equals(type) || BOOL.equals(type)) return 1;
            if (!type.isTupleType() || type.arguments().size() > 64) throw denied("non-Copy product");
            int sum = 0;
            for (Ast.TypeRef child : type.arguments()) {
                sum += width(child, depth + 1, budget);
                if (sum > 256) throw denied("native scalar slot budget");
            }
            return sum;
        }
        static int width(Ast.TypeRef t) { return width(t, 0, new int[]{4096}); }
        String emit() {
            Ast.FunctionDecl main = functions.get("main");
            if (main == null || !main.parameters().isEmpty() || !INT.equals(main.returnType()))
                throw denied("entry requires main(): int");
            lower(main);
            code.append("int atto_entry(int64_t *out) { if (out == NULL) return 3; return ")
                .append(symbols.get(main)).append("(out); }\n");
            return code.toString();
        }
        void lower(Ast.FunctionDecl fn) {
            if (done.containsKey(fn)) return;
            if (active.put(fn, Boolean.TRUE) != null || active.size() > 32)
                throw denied("recursive or excessively deep native call graph");
            Frame frame = new Frame(scopes.get(fn));
            List<String> formals = new ArrayList<>();
            int leaf = 0;
            for (Ast.Param p : fn.parameters()) {
                List<String> names = new ArrayList<>();
                for (int j=0; j<width(p.type()); j++) {
                    String name = "p" + leaf++;
                    names.add(name); formals.add("int64_t " + name);
                    frame.line("(void)" + name + ";");
                }
                if (frame.locals.putIfAbsent(p.name(), new Value(p.type(), names)) != null)
                    throw denied("duplicate formal");
            }
            if (!frame.statements(fn.body(), fn.returnType(), 0))
                throw denied("native function can fall through without result");
            formals.add("int64_t *out");
            code.append("static int ").append(symbols.get(fn)).append("(")
                .append(String.join(", ",formals)).append(") {\n").append(frame.body).append("}\n");
            active.remove(fn); done.put(fn, Boolean.TRUE);
        }
        static void require(Ast.TypeRef type, Value value) {
            if (!type.equals(value.type()) || width(type) != value.leaves().size())
                throw denied("lowered type or width differs from checked formal");
        }
        static long integer(Object literal) {
            if (literal instanceof Long l) return l;
            if (literal instanceof Integer i) return i.longValue();
            throw denied("not a canonical i64 literal");
        }
        static String cInt(long n) {
            if (n == Long.MIN_VALUE) return "INT64_MIN";
            return n < 0 ? "(-INT64_C(" + (-n) + "))" : "INT64_C(" + n + ")";
        }
        final class Frame {
            final Map<String,Ast.FunctionDecl> scope;
            Frame(Map<String,Ast.FunctionDecl> scope) { this.scope=scope; }
            final Map<String,Value> locals = new LinkedHashMap<>();
            final StringBuilder body = new StringBuilder();
            int temp;
            void line(String s) { body.append("  ").append(s).append('\n'); }
            String tmp() { String n="v"+temp++; line("int64_t "+n+" = 0;"); return n; }
            Value scalar(Ast.TypeRef t, String v) { return new Value(t,List.of(v)); }
            String intLeaf(Value v) { require(INT,v); return v.leaves().getFirst(); }
            // New names bind compiler-generated temporaries; scopes restore
            // the exact enclosing value map even on a lowering exception.
            boolean scoped(List<Ast.Stmt> statements, Ast.TypeRef result, int depth) {
                Map<String,Value> saved = new LinkedHashMap<>(locals);
                try { return statements(statements, result, depth); }
                finally { locals.clear(); locals.putAll(saved); }
            }
            boolean statements(List<Ast.Stmt> statements, Ast.TypeRef result, int depth) {
                if (depth > 32) throw denied("native statement depth");
                boolean terminal = false;
                for (Ast.Stmt stmt : statements) {
                    if (++nodes > 16384 || terminal) throw denied("native statement budget or unreachable statement");
                    if (stmt instanceof Ast.ReturnStmt returned && returned.value()!=null) {
                        Value value=expr(returned.value(),depth+1); require(result,value);
                        line("*out = "+value.leaves().getFirst()+";");
                        line("return 0;"); terminal=true;
                    } else if (stmt instanceof Ast.BindingStmt binding) {
                        Ast.TypeRef type=binding.declaredType();
                        if (binding.initializer()==null || binding.inferredTypeName()!=null
                                || binding.mutableReferent() || (!INT.equals(type) && !BOOL.equals(type))
                                || locals.containsKey(binding.name()))
                            throw denied("only explicitly typed fresh scalar bindings");
                        Value v=expr(binding.initializer(),depth+1); require(type,v);
                        String n=tmp(); line(n+" = "+v.leaves().getFirst()+";");
                        line("(void)"+n+";");
                        locals.put(binding.name(),scalar(type,n));
                    } else if (stmt instanceof Ast.IfStmt conditional) {
                        if (conditional.branches().size()!=1) throw denied("only one conditional branch per statement");
                        Ast.IfBranch branch=conditional.branches().getFirst();
                        Value cond=expr(branch.condition(),depth+1); require(BOOL,cond);
                        line("if ("+cond.leaves().getFirst()+") {");
                        boolean yes=scoped(branch.body(),result,depth+1);
                        line("}");
                        if (!conditional.elseBody().isEmpty()) {
                            line("else {");
                            boolean no=scoped(conditional.elseBody(),result,depth+1);
                            line("}"); terminal=yes && no;
                        }
                    } else throw denied("unsupported native statement: "+stmt.getClass().getSimpleName());
                }
                return terminal;
            }
            Value expr(Ast.Expr e, int depth) {
                if (++nodes > 16384 || depth > 64) throw denied("native expression budget");
                if (e instanceof Ast.LiteralExpr l) {
                    if (l.value() instanceof Boolean b) return scalar(BOOL,b?"INT64_C(1)":"INT64_C(0)");
                    return scalar(INT,cInt(integer(l.value())));
                }
                if (e instanceof Ast.NameExpr n) {
                    Value v=locals.get(n.name()); if(v==null)throw denied("nonlocal value"); return v;
                }
                if (e instanceof Ast.TupleExpr tuple) {
                    var types=new ArrayList<Ast.TypeRef>(); var leaves=new ArrayList<String>();
                    for(var child:tuple.elements()) {
                        Value v=expr(child,depth+1); types.add(v.type()); leaves.addAll(v.leaves());
                    }
                    var value=new Value(Ast.TypeRef.tupleType(types),leaves); require(value.type(),value);
                    return value;
                }
                if (e instanceof Ast.IndexExpr ix && ix.index() instanceof Ast.LiteralExpr l) {
                    Value v=expr(ix.receiver(),depth+1); long at=integer(l.value());
                    if(!v.type().isTupleType() || at<0 || at>=v.type().arguments().size())
                        throw denied("nonconstant or invalid product projection");
                    int start=0;
                    for(int j=0;j<at;j++)start+=width(v.type().arguments().get(j));
                    var child=v.type().arguments().get((int)at);
                    return new Value(child,v.leaves().subList(start,start+width(child)));
                }
                if (e instanceof Ast.UnaryExpr u && "-".equals(u.operator())) {
                    String a=intLeaf(expr(u.operand(),depth+1)), out=tmp();
                    line("if (__builtin_sub_overflow(INT64_C(0), "+a+", &"+out+")) return 1;");
                    return scalar(INT,out);
                }
                if (e instanceof Ast.UnaryExpr u && "!".equals(u.operator())) {
                    Value value=expr(u.operand(),depth+1); require(BOOL,value);
                    String out=tmp();
                    line(out+" = !"+value.leaves().getFirst()+";");
                    return scalar(BOOL,out);
                }
                if (e instanceof Ast.BinaryExpr b) {
                    // Both spellings mean the same on the scalars admitted here.
                    String operator=switch(b.operator()) {
                        case "eq" -> "=="; case "neq" -> "!="; default -> b.operator();
                    };
                    Value left=expr(b.left(),depth+1);
                    if (operator.equals("&&") || operator.equals("||")) {
                        require(BOOL,left);
                        String out=tmp();
                        line(out+" = "+left.leaves().getFirst()+";");
                        line("if ("+(operator.equals("||")?"!":"")+out+") {");
                        Value right=expr(b.right(),depth+1); require(BOOL,right);
                        line(out+" = "+right.leaves().getFirst()+";");
                        line("}");
                        return scalar(BOOL,out);
                    }
                    Value right=expr(b.right(),depth+1);
                    if (List.of("==","!=","<","<=",">",">=").contains(operator)) {
                        if (!INT.equals(left.type()) && !BOOL.equals(left.type())) throw denied("scalar comparison only");
                        require(left.type(),right);
                        if (BOOL.equals(left.type()) && !operator.equals("==") && !operator.equals("!="))
                            throw denied("ordered bool comparison");
                        String out=tmp();
                        line(out+" = ("+left.leaves().getFirst()+" "+operator+" "+right.leaves().getFirst()+");");
                        return scalar(BOOL,out);
                    }
                    String a=intLeaf(left), z=intLeaf(right), out=tmp();
                    String op=switch(b.operator()) {
                        case "+" -> "add"; case "-" -> "sub"; case "*" -> "mul";
                        case "/" -> throw denied("int / int gives a double; use Integer.div_trunc");
                        default -> throw denied("unsupported arithmetic");
                    };
                    line("if (__builtin_"+op+"_overflow("+a+", "+z+", &"+out+")) return 1;");
                    return scalar(INT,out);
                }
                if (e instanceof Ast.CallExpr call) {
                    var plan=dispatch.get(call);
                    if(call.origin()!=Ast.CallOrigin.DIRECT || call.typeArgumentsPresent())
                        throw denied("unsupported call shape");
                    if(plan==null && call.callee() instanceof Ast.MemberExpr m && m.member().equals("div_trunc")
                            && m.receiver() instanceof Ast.NameExpr n && n.name().equals("Integer")
                            && !locals.containsKey("Integer") && !importedModules.containsKey("Integer")
                            && call.arguments().size()==2 && !DirectNamedCallV1.hasNamed(call)
                            && call.arguments().stream().noneMatch(a->a instanceof Ast.SpreadExpr)) {
                        String a=intLeaf(expr(call.arguments().get(0),depth+1));
                        String z=intLeaf(expr(call.arguments().get(1),depth+1));
                        String out=tmp();
                        line("if ("+z+" == 0) return 2;");
                        line("if ("+a+" == INT64_MIN && "+z+" == -1) return 1;");
                        line(out+" = "+a+" / "+z+";");
                        return scalar(INT,out);
                    }
                    Ast.FunctionDecl fn;
                    dev.oreslang.types.CheckedCallPlan binding=null;
                    if(call.callee() instanceof Ast.NameExpr name) {
                        if(plan==null || plan.kind()!=AotDispatchPlannerV1.CallKind.FREE_FUNCTION
                                || scope.get(name.name())!=plan.function() || locals.containsKey(name.name()))
                            throw denied("missing exact checked local target");
                        plan.requireCallShape(call);
                        fn=plan.function(); binding=plan.argumentBinding();
                    } else if(scope==functions && call.callee() instanceof Ast.MemberExpr member
                            && member.receiver() instanceof Ast.NameExpr module
                            && !locals.containsKey(module.name()) && importedModules.containsKey(module.name())) {
                        // Full graph checker has already resolved this exact
                        // closed module import. Only unique public fixed arity
                        // scalar declarations, no named/spread or dynamic calls.
                        fn=importedModules.get(module.name()).get(member.member());
                        if(fn==null || fn.visibility()!=Ast.Visibility.PUBLIC
                                || DirectNamedCallV1.hasNamed(call)
                                || call.arguments().stream().anyMatch(a->a instanceof Ast.SpreadExpr))
                            throw denied("missing exact registered scalar target");
                    } else throw denied("unsupported native callee");
                    lower(fn);
                    boolean named=DirectNamedCallV1.hasNamed(call);
                    if(named!=(binding!=null) || call.arguments().size()!=fn.parameters().size()
                            || (named && binding.omittedCount()!=0))throw denied("unbound call slots");
                    var source=DirectNamedCallV1.sourceArguments(call);
                    Value[] abi=new Value[fn.parameters().size()];
                    // Each expression is lowered exactly once, in source order.
                    // The resulting scalar leaves are only then placed in ABI order.
                    for(int i=0;i<source.size();i++){
                        int formal=named?binding.parameterForSource(i):i;
                        if(formal<0 || formal>=abi.length || abi[formal]!=null)throw denied("invalid call permutation");
                        Value v=expr(source.get(i),depth+1);require(fn.parameters().get(formal).type(),v);abi[formal]=v;
                    }
                    var args=new ArrayList<String>();
                    for(Value v:abi){if(v==null)throw denied("omitted formal");args.addAll(v.leaves());}
                    String out=tmp(), status="s"+temp++;
                    args.add("&"+out);
                    line("int "+status+" = "+symbols.get(fn)+"("+String.join(", ",args)+");");
                    line("if ("+status+" != 0) return "+status+";");
                    return scalar(fn.returnType(),out);
                }
                throw denied("unsupported expression: "+e.getClass().getSimpleName());
            }
        }
    }
}
