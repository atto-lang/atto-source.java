package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Opt-in conservative checked i32 primitive admission. No guest exception
 * lowering yet: reject unless every admitted arithmetic intermediate is
 * representable. Existing experimental modular primitive API is unchanged.
 */
public final class CheckedI32PrimitiveCompiler {
    private CheckedI32PrimitiveCompiler() {}
    private record Signature(String name, int arity) {}
    private record Context(Signature signature, List<Range> arguments) {
        Context { arguments=List.copyOf(arguments); }
    }
    private static final int MAX_CONTEXTS=512;
    private static final int MAX_CALL_HEIGHT=32;
    private record Summary(Range range, int height) {}
    private final Map<Signature,Ast.FunctionDecl> functions = new LinkedHashMap<>();
    private final Map<Context,Summary> summaries = new HashMap<>();
    private final ArrayDeque<Integer> heights = new ArrayDeque<>();
    private final Set<Signature> active = new HashSet<>();
    private final Map<Ast.ForStmt,CheckedI32UnitLoop.Plan> loops=new IdentityHashMap<>();
    private final Set<Ast.AssignExpr> writes=Collections.newSetFromMap(new IdentityHashMap<>());
    private final CheckedI32RewriteLedger<Ast.BinaryExpr> rewrites=new CheckedI32RewriteLedger<>();
    private final CheckedI32ScaleLedger<Ast.BinaryExpr> scales=new CheckedI32ScaleLedger<>();
    private int analyzedStatements;

    private record Range(long lo, long hi) {
        static final Range FULL = new Range(Integer.MIN_VALUE, Integer.MAX_VALUE);
        static final Range BOOL = new Range(0, 1);
        static Range checked(long lo, long hi) {
            if (lo < Integer.MIN_VALUE || hi > Integer.MAX_VALUE || lo > hi)
                throw deny("arithmetic result may exceed signed i32");
            return new Range(lo, hi);
        }
        Range union(Range other) {
            var bounds = CheckedI32IntervalMeet.hull(
                    new CheckedI32IntervalMeet.Bounds(lo, hi),
                    new CheckedI32IntervalMeet.Bounds(other.lo, other.hi));
            return new Range(bounds.lo(), bounds.hi());
        }
    }

    public static RealtimePrimitiveCompiler.Artifact compile(
            String source, String entry, int arity, RealtimePrimitiveCompiler.Budget budget,
            Path output) throws IOException {
        return compileProfile(source,entry,arity,budget,output,false);
    }

    /** Experimental uncached checked shift profile; not an AOT certificate. */
    public static RealtimePrimitiveCompiler.Artifact compileScale(
            String source,String entry,int arity,RealtimePrimitiveCompiler.Budget budget,
            Path output) throws IOException {
        return compileProfile(source,entry,arity,budget,output,true);
    }

    private static RealtimePrimitiveCompiler.Artifact compileProfile(
            String source,String entry,int arity,RealtimePrimitiveCompiler.Budget budget,
            Path output,boolean optimizeScale) throws IOException {
        Ast.Program checked = OresCompiler.parseAndTypeCheckCheckedI32PrimitiveAtto(source);
        CheckedI32PrimitiveCompiler analyzer = new CheckedI32PrimitiveCompiler();
        // One module only: name/arity must denote the same declaration as
        // the primitive emitter, never a different namespace or overload.
        if (checked.modules().size()!=1) throw deny("one closed module required");
        for (Ast.Decl declaration:checked.modules().getFirst().declarations()) {
            if (!(declaration instanceof Ast.FunctionDecl fn))
                throw deny("non-function declaration");
            Signature sig=new Signature(fn.name(),fn.parameters().size());
            if (analyzer.functions.putIfAbsent(sig,fn)!=null)
                throw deny("ambiguous function signature");
            if (analyzer.functions.size()>128) throw deny("function limit exceeded");
        }
        // All functions, even unreachable ones, checked at full-domain inputs.
        for (Signature sig:analyzer.functions.keySet()) analyzer.summary(sig);
        if (optimizeScale)
            return RealtimePrimitiveCompiler.compileScale(checked,entry,arity,budget,output,
                    analyzer.loops,analyzer.writes,analyzer.rewrites.snapshot(),analyzer.scales.snapshot());
        return RealtimePrimitiveCompiler.compile(checked, entry, arity, budget, output, analyzer.loops, analyzer.writes,
                analyzer.rewrites.snapshot());
    }

    private Ast.FunctionDecl function(Signature sig) {
        Ast.FunctionDecl fn=functions.get(sig);
        if (fn==null) throw deny("unknown static function: "+sig.name());
        return fn;
    }

    private static Range domain(Ast.Param p) {
        return p.type().name().equals("bool")?Range.BOOL:Range.FULL;
    }

    private Summary summary(Signature sig) {
        return summary(sig,function(sig).parameters().stream()
                .map(CheckedI32PrimitiveCompiler::domain).toList());
    }

    private Summary summary(Signature sig,List<Range> arguments) {
        Ast.FunctionDecl fn=function(sig);
        if (arguments.size()!=fn.parameters().size()) throw deny("argument arity mismatch");
        if (active.contains(sig)) throw deny("recursive or deep call graph");
        Context context=new Context(sig,arguments);
        Summary cached=summaries.get(context);
        if (cached!=null) {
            if (active.size()+cached.height()>MAX_CALL_HEIGHT)
                throw deny("recursive or deep call graph");
            return cached;
        }
        if (active.size()>=MAX_CALL_HEIGHT) throw deny("recursive or deep call graph");
        if (summaries.size()+active.size()>=MAX_CONTEXTS)
            throw deny("interval context limit exceeded");
        active.add(sig);
        heights.push(1);
        try {
            Map<String,Range> locals=new HashMap<>();
            for (int i=0;i<arguments.size();i++) {
                Ast.Param p=fn.parameters().get(i);
                Range actual=arguments.get(i), allowed=domain(p);
                // A conservative bool expression can have a wider abstract
                // interval; intersect it with its checked declared domain.
                long lo=Math.max(actual.lo,allowed.lo), hi=Math.min(actual.hi,allowed.hi);
                if (lo>hi) throw deny("argument outside declared domain");
                if (locals.putIfAbsent(p.name(),Range.checked(lo,hi))!=null)
                    throw deny("duplicate parameter");
            }
            Flow flow=statements(fn.body(),locals,0);
            Range result=flow.returns();
            if (result==null || flow.fallsThrough()) throw deny("missing return summary");
            Summary completed=new Summary(result,heights.peek());
            summaries.put(context,completed);
            return completed;
        } finally {
            heights.pop();
            active.remove(sig);
        }
    }

    private static Range joinReturns(Range a,Range b) {
        return a==null?b:b==null?a:a.union(b);
    }

    private record Flow(Range returns, boolean fallsThrough) {}

    // Only names visible before the conditional may survive its lexical join.
    private static Map<String,Range> joinLive(Map<String,Range> accumulated,
            Map<String,Range> incoming, Set<String> visible) {
        Map<String,Range> joined=new HashMap<>();
        for (String name:visible) {
            Range range=incoming.get(name);
            joined.put(name,accumulated==null?range:accumulated.get(name).union(range));
        }
        return joined;
    }

    private Flow statements(List<Ast.Stmt> body, Map<String,Range> locals, int depth) {
        return statements(body,locals,depth,new HashSet<>(),Set.of());
    }

    private Flow statements(List<Ast.Stmt> body, Map<String,Range> locals, int depth,
                            Set<String> mutable,Set<String> permittedWrites) {
        if (depth > 64) throw deny("control flow too deep");
        Range returns=null;
        boolean fallsThrough=true;
        for (Ast.Stmt s : body) {
            if (++analyzedStatements>65536) throw deny("expanded analysis statement budget exceeded");
            if (!fallsThrough) throw deny("statement after guaranteed return");
            if (s instanceof Ast.ReturnStmt r) {
                returns=joinReturns(returns,expression(r.value(), locals, depth + 1));
                fallsThrough=false;
            } else if (s instanceof Ast.BindingStmt b) {
                Range range = expression(b.initializer(), locals, depth + 1);
                if (locals.putIfAbsent(b.name(), range) != null)
                    throw deny("shadowing is not supported");
                if (b.kind()==Ast.BindingKind.LET && !b.mutableReferent()
                        && b.declaredType()!=null && b.declaredType().name().equals("i32")
                        && b.declaredType().arguments().isEmpty() && !b.declaredType().inferArguments())
                    mutable.add(b.name());
            } else if (s instanceof Ast.ExprStmt e && e.expression() instanceof Ast.AssignExpr assign) {
                if (!(assign.target() instanceof Ast.NameExpr target)
                        || !permittedWrites.contains(target.name()) || !mutable.contains(target.name()))
                    throw CheckedI32UnitLoop.deny("write to non-accumulator local");
                Range value=expression(assign.value(),locals,depth+1);
                locals.put(target.name(),value);
                writes.add(assign);
            } else if (s instanceof Ast.IfStmt branch) {
                Set<String> visible=Set.copyOf(locals.keySet());
                Map<String,Range> remaining = new HashMap<>(locals);
                Map<String,Range> live=null;
                for (Ast.IfBranch arm : branch.branches()) {
                    expression(arm.condition(), remaining, depth + 1);
                    Map<String,Range> selected=refine(arm.condition(), remaining, true);
                    Flow flow=statements(arm.body(),selected,depth+1,new HashSet<>(mutable),permittedWrites);
                    returns=joinReturns(returns,flow.returns());
                    if (flow.fallsThrough()) live=joinLive(live,selected,visible);
                    remaining = refine(arm.condition(), remaining, false);
                }
                Flow other=statements(branch.elseBody(),remaining,depth+1,new HashSet<>(mutable),permittedWrites);
                returns=joinReturns(returns,other.returns());
                if (other.fallsThrough()) live=joinLive(live,remaining,visible);
                fallsThrough=live!=null;
                if (fallsThrough) {
                    locals.clear();
                    locals.putAll(live);
                }
            } else if (s instanceof Ast.ForStmt loop) {
                CheckedI32UnitLoop.Shape shape=CheckedI32UnitLoop.shape(loop);
                if (locals.containsKey(shape.name())) throw deny("induction binding shadows local");
                Range start=expression(shape.start(),locals,depth+1);
                Range end=expression(shape.end(),locals,depth+1);
                Range stride=expression(shape.stride(),locals,depth+1);
                if (stride.lo!=stride.hi)
                    throw CheckedI32UnitLoop.deny("non-singleton stride");
                if (start.lo!=start.hi || end.lo!=end.hi)
                    throw CheckedI32UnitLoop.deny("non-singleton endpoint");
                CheckedI32UnitLoop.Plan plan=CheckedI32UnitLoop.plan(shape,start.lo,end.lo,stride.lo);
                CheckedI32UnitLoop.Plan prior=loops.putIfAbsent(loop,plan);
                if (prior!=null && !prior.equals(plan))
                    throw CheckedI32UnitLoop.deny("context-dependent loop expansion");
                Set<String> targets=new HashSet<>(mutable);
                targets.remove(shape.name());
                for (Ast.Expr header:List.of(shape.start(),shape.end(),shape.stride()))
                    if (header instanceof Ast.NameExpr name) targets.remove(name.name());
                Set<String> visible=Set.copyOf(locals.keySet());
                // Check even an empty body instance conservatively; never
                // admit effects by hiding them behind a zero trip count.
                for (int k=0;k<Math.max(1,plan.trips());k++) {
                    long value=plan.value(k);
                    Map<String,Range> iteration=new HashMap<>(locals);
                    iteration.put(plan.name(),Range.checked(value,value));
                    Flow flow=statements(loop.body(),iteration,depth+1,new HashSet<>(mutable),targets);
                    if (!flow.fallsThrough())
                        throw CheckedI32UnitLoop.deny("unconditional body return");
                    if (k<plan.trips()) {
                        returns=joinReturns(returns,flow.returns());
                        // All concrete continuing states are covered by the
                        // iteration's live join. Project away loop-local names.
                        for (String name:visible) locals.put(name,iteration.get(name));
                    }
                }
            } else {
                throw deny("unverified statement: " + s.getClass().getSimpleName());
            }
        }
        return new Flow(returns,fallsThrough);
    }

    /** Compound predicate refinement. Unrecognized tests retain all input facts.
     * Statement and conditional-expression paths retain conservative checking.
     */
    private static Map<String,Range> refine(Ast.Expr predicate, Map<String,Range> input,
                                             boolean truth) {
        return refineReachable(predicate,input,truth,0).orElseGet(() -> new HashMap<>(input));
    }

    private static Optional<Map<String,Range>> refineReachable(
            Ast.Expr predicate, Map<String,Range> input, boolean truth, int depth) {
        if (depth > 64) throw deny("predicate nesting too deep");
        Map<String,Range> result = new HashMap<>(input);
        if (predicate instanceof Ast.UnaryExpr u && u.operator().equals("!"))
            return refineReachable(u.operand(), input, !truth, depth + 1);
        if (!(predicate instanceof Ast.BinaryExpr b)) return Optional.of(result);
        if (b.operator().equals("&&") || b.operator().equals("||"))
            return CheckedI32PredicateFlow.compose(input,b.operator().equals("&&"),truth,
                state -> refineReachable(b.left(),state,truth,depth+1),
                state -> refineReachable(b.right(),state,truth,depth+1),
                (left,right) -> {
                    Map<String,Range> joined = new HashMap<>();
                    for (String name : input.keySet())
                        joined.put(name,left.get(name).union(right.get(name)));
                    return joined;
                });
        String op = b.operator();
        Ast.Expr left = b.left(), right = b.right();
        // Prefer the non-singleton variable when both operands are named.
        // A named constant is still a singleton bound, not the target.
        Range leftRange = left instanceof Ast.NameExpr n ? input.get(n.name()) : null;
        Range rightRange = right instanceof Ast.NameExpr n ? input.get(n.name()) : null;
        if (right instanceof Ast.NameExpr
                && (!(left instanceof Ast.NameExpr)
                    || (leftRange != null && leftRange.lo == leftRange.hi
                        && rightRange != null && rightRange.lo != rightRange.hi))) {
            Ast.Expr tmp = left; left = right; right = tmp;
            op = switch (op) {
                case "<" -> ">"; case "<=" -> ">=";
                case ">" -> "<"; case ">=" -> "<=";
                default -> op;
            };
        }
        if (!(left instanceof Ast.NameExpr name)) return Optional.of(result);
        Range current = input.get(name.name());
        if (current == null) return Optional.of(result);
        Range bound;
        if (right instanceof Ast.NameExpr n) bound = input.get(n.name());
        else if (right instanceof Ast.LiteralExpr lit
                && (lit.value() instanceof Byte || lit.value() instanceof Short
                    || lit.value() instanceof Integer || lit.value() instanceof Long)) {
            long v = ((Number)lit.value()).longValue();
            bound = Range.checked(v,v);
        } else if (right instanceof Ast.UnaryExpr unary && unary.operator().equals("-")
                && unary.operand() instanceof Ast.LiteralExpr literal) {
            Long value = CheckedI32LiteralBounds.negatedMagnitude(literal.value());
            if (value == null) return Optional.of(result);
            bound = Range.checked(value,value);
        } else return Optional.of(result);
        if (bound == null || bound.lo != bound.hi) return Optional.of(result);
        if (!truth) op = switch(op) {
            case "<" -> ">="; case "<=" -> ">";
            case ">" -> "<="; case ">=" -> "<";
            case "eq","==" -> "neq"; case "neq","!=" -> "eq";
            default -> "";
        };
        Optional<CheckedI32IntervalMeet.Bounds> narrowed = CheckedI32IntervalMeet.restrict(
                new CheckedI32IntervalMeet.Bounds(current.lo,current.hi), bound.lo, op);
        if (narrowed.isEmpty()) return Optional.empty();
        var present = narrowed.orElseThrow();
        result.put(name.name(), Range.checked(present.lo(), present.hi()));
        return Optional.of(result);
    }

    private Range expression(Ast.Expr e, Map<String,Range> locals, int depth) {
        if (depth > 64 || e == null) throw deny("expression missing or too deep");
        // `set a <- b`: a 32-bit value has no owner, so the arrow copies it.
        if (e instanceof Ast.RuntimeCallExpr arrow && arrow.operation().equals("$binding_transfer")
                && arrow.arguments().size() == 1) return expression(arrow.arguments().getFirst(), locals, depth + 1);
        if (e instanceof Ast.LiteralExpr lit) {
            Object value = lit.value();
            if (value instanceof Boolean b) return new Range(b ? 1 : 0, b ? 1 : 0);
            if (value instanceof Byte || value instanceof Short || value instanceof Integer
                    || value instanceof Long) {
                long n = ((Number)value).longValue();
                return Range.checked(n,n);
            }
            throw deny("non-primitive literal");
        }
        if (e instanceof Ast.NameExpr n) {
            Range r = locals.get(n.name());
            if (r == null) throw deny("unknown local");
            return r;
        }
        if (e instanceof Ast.BinaryExpr b) {
            Range l = expression(b.left(),locals,depth+1);
            Optional<Map<String,Range>> rightState = switch (b.operator()) {
                case "&&" -> refineReachable(b.left(), locals, true, 0);
                case "||" -> refineReachable(b.left(), locals, false, 0);
                default -> Optional.of(locals);
            };
            // Only the RHS of a short-circuit operator may omit arithmetic
            // range evaluation, and only for structurally admitted pure nodes.
            // Calls and other nodes still undergo the original full check.
            if (rightState.isEmpty() && deadPureExpression(b.right(),locals,depth+1))
                return b.operator().equals("&&") ? Range.checked(0,0) : Range.checked(1,1);
            Range r = expression(b.right(),rightState.orElse(locals),depth+1);
            Range result = switch (b.operator()) {
                case "+" -> checkedBounds(CheckedI32ArithmeticBounds.add(l.lo,l.hi,r.lo,r.hi));
                case "-" -> checkedBounds(CheckedI32ArithmeticBounds.subtract(l.lo,l.hi,r.lo,r.hi));
                case "*" -> checkedBounds(CheckedI32ArithmeticBounds.multiply(l.lo,l.hi,r.lo,r.hi));
                case "eq","neq","==","!=","<","<=",">",">=","&&","||" -> Range.BOOL;
                case "&","|","^" -> Range.FULL;
                default -> throw deny("unverified operator: "+b.operator());
            };
            observeRewrite(b,locals);
            observeScale(b,locals);
            return result;
        }
        if (e instanceof Ast.UnaryExpr u) {
            // The strict frontend admits the signed minimum as unary minus
            // over its positive literal magnitude, not as a positive i32 value.
            if (u.operator().equals("-") && u.operand() instanceof Ast.LiteralExpr lit
                    && lit.value() instanceof Long magnitude && magnitude == 2147483648L)
                return Range.checked(Integer.MIN_VALUE,Integer.MIN_VALUE);
            Range r=expression(u.operand(),locals,depth+1);
            return switch(u.operator()) {
                case "-" -> checkedBounds(CheckedI32ArithmeticBounds.negate(r.lo,r.hi));
                case "!" -> Range.BOOL;
                case "~" -> Range.FULL;
                default -> throw deny("unverified unary operator");
            };
        }
        if (e instanceof Ast.ConditionalExpr c) {
            expression(c.condition(),locals,depth+1);
            return expression(c.whenTrue(),refine(c.condition(),locals,true),depth+1).union(
                    expression(c.whenFalse(),refine(c.condition(),locals,false),depth+1));
        }
        if (e instanceof Ast.CallExpr c && c.callee() instanceof Ast.NameExpr) {
            if (c.typeArgumentsPresent() || !c.typeArguments().isEmpty())
                throw deny("generic call is not admitted");
            Ast.NameExpr name=(Ast.NameExpr)c.callee();
            Signature sig=new Signature(name.name(),c.arguments().size());
            List<Range> arguments=new ArrayList<>();
            for (Ast.Expr arg:c.arguments()) arguments.add(expression(arg,locals,depth+1));
            // Always retain the full-domain admission requirement. A narrow
            // call cannot authorize a function unsafe at another invocation.
            Summary fullSummary=summary(sig);
            Summary narrowSummary=summary(sig,arguments);
            heights.push(Math.max(heights.pop(),1+Math.max(fullSummary.height(),narrowSummary.height())));
            Range full=fullSummary.range(), narrow=narrowSummary.range();
            long lo=Math.max(full.lo,narrow.lo), hi=Math.min(full.hi,narrow.hi);
            if (lo>hi) throw deny("inconsistent call summary");
            return Range.checked(lo,hi);
        }
        throw deny("unverified expression: "+e.getClass().getSimpleName());
    }

    // Only direct local reads and numeric literals are pure, total leaves here.
    // No call, compound operand, write, or general SSA-effect assertion is trusted.
    private static CheckedI32RewriteLedger.Bounds rewriteLeaf(Ast.Expr e,Map<String,Range> locals) {
        if (e instanceof Ast.NameExpr n) {
            Range r=locals.get(n.name());
            return r==null?null:new CheckedI32RewriteLedger.Bounds(r.lo,r.hi);
        }
        if (e instanceof Ast.LiteralExpr lit && (lit.value() instanceof Byte
                || lit.value() instanceof Short || lit.value() instanceof Integer || lit.value() instanceof Long)) {
            long n=((Number)lit.value()).longValue();
            if (n>=Integer.MIN_VALUE && n<=Integer.MAX_VALUE)
                return new CheckedI32RewriteLedger.Bounds(n,n);
        }
        return null;
    }

    private void observeScale(Ast.BinaryExpr node,Map<String,Range> locals) {
        if (!node.operator().equals("*")) return;
        Ast.Expr leaf=node.left(),factor=node.right();
        if (factor instanceof Ast.NameExpr && leaf instanceof Ast.LiteralExpr) {
            leaf=node.right();factor=node.left();
        }
        int shift=-1;
        if (leaf instanceof Ast.NameExpr && factor instanceof Ast.LiteralExpr) {
            var bounds=rewriteLeaf(leaf,locals);
            var constant=rewriteLeaf(factor,locals);
            if (bounds!=null && constant!=null && constant.lo()==constant.hi())
                shift=CheckedI32ScalarRewrite.shift(bounds.lo(),bounds.hi(),constant.lo());
        }
        scales.observe(node,shift);
    }

    private void observeRewrite(Ast.BinaryExpr outer,Map<String,Range> locals) {
        String op=outer.operator();
        if (!(op.equals("+") || op.equals("*"))
                || !(outer.left() instanceof Ast.BinaryExpr inner) || !op.equals(inner.operator())) return;
        // Identity-based ledger accumulates all visited call contexts and loop iterations.
        // An unsafe or unsupported observation permanently vetoes this exact AST node.
        rewrites.observe(outer,op,rewriteLeaf(inner.left(),locals),
                rewriteLeaf(inner.right(),locals),rewriteLeaf(outer.right(),locals));
    }

    /** Structural whitelist for dead short-circuit RHS; no calls or writes. */
    private static boolean deadPureExpression(Ast.Expr e, Map<String,Range> locals, int depth) {
        if (e == null || depth > 64) return false;
        if (e instanceof Ast.LiteralExpr lit) {
            Object v = lit.value();
            if (v instanceof Boolean) return true;
            if (!(v instanceof Byte || v instanceof Short || v instanceof Integer || v instanceof Long))
                return false;
            long n = ((Number)v).longValue();
            return n >= Integer.MIN_VALUE && n <= Integer.MAX_VALUE;
        }
        if (e instanceof Ast.NameExpr name) return locals.containsKey(name.name());
        if (e instanceof Ast.UnaryExpr u) {
            if (u.operator().equals("-") && u.operand() instanceof Ast.LiteralExpr lit
                    && lit.value() instanceof Long magnitude && magnitude == 2147483648L)
                return true;
            return Set.of("-","!","~").contains(u.operator())
                    && deadPureExpression(u.operand(),locals,depth+1);
        }
        if (e instanceof Ast.BinaryExpr b)
            return Set.of("+","-","*","eq","neq","==","!=","<","<=",">",">=",
                    "&&","||","&","|","^").contains(b.operator())
                    && deadPureExpression(b.left(),locals,depth+1)
                    && deadPureExpression(b.right(),locals,depth+1);
        return false;
    }

    private static Range checkedBounds(CheckedI32ArithmeticBounds bounds) {
        return Range.checked(bounds.lo(),bounds.hi());
    }

    private static IllegalArgumentException deny(String reason) {
        return new IllegalArgumentException("RT-CHECKED-I32: "+reason);
    }
}
