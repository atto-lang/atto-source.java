package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Opt-in conservative checked i32 primitive admission. No guest exception
 * lowering yet: reject unless every admitted arithmetic intermediate is
 * representable. Existing experimental modular primitive API is unchanged.
 */
public final class CheckedI32PrimitiveCompiler {
    private CheckedI32PrimitiveCompiler() {}
    private record Signature(String name, int arity) {}
    private final Map<Signature,Ast.FunctionDecl> functions = new HashMap<>();
    private record Summary(Range range, int height) {}
    private static final int MAX_CALL_HEIGHT = 32;
    private final Map<Signature,Summary> summaries = new HashMap<>();
    private final ArrayDeque<Integer> heights = new ArrayDeque<>();
    private final Set<Signature> active = new HashSet<>();

    private record Range(long lo, long hi) {
        static final Range FULL = new Range(Integer.MIN_VALUE, Integer.MAX_VALUE);
        static final Range BOOL = new Range(0, 1);
        static Range checked(long lo, long hi) {
            if (lo < Integer.MIN_VALUE || hi > Integer.MAX_VALUE || lo > hi)
                throw deny("arithmetic result may exceed signed i32");
            return new Range(lo, hi);
        }
        Range union(Range other) {
            return new Range(Math.min(lo, other.lo), Math.max(hi, other.hi));
        }
    }

    public static RealtimePrimitiveCompiler.Artifact compile(
            String source, String entry, int arity, RealtimePrimitiveCompiler.Budget budget,
            Path output) throws IOException {
        Ast.Program checked = OresCompiler.parseAndTypeCheckStrictAtto(source);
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
        return RealtimePrimitiveCompiler.compile(checked, entry, arity, budget, output);
    }

    private Summary summary(Signature sig) {
        Summary cached=summaries.get(sig);
        if (cached!=null) {
            if (active.size()+cached.height()>MAX_CALL_HEIGHT)
                throw deny("recursive or deep call graph");
            return cached;
        }
        Ast.FunctionDecl fn=functions.get(sig);
        if (fn==null) throw deny("unknown static function: "+sig.name());
        if (active.size()>=MAX_CALL_HEIGHT || !active.add(sig)) throw deny("recursive or deep call graph");
        heights.push(1);
        try {
            Map<String,Range> locals=new HashMap<>();
            for (Ast.Param p:fn.parameters()) {
                if (locals.putIfAbsent(p.name(),p.type().name().equals("bool")?Range.BOOL:Range.FULL)!=null)
                    throw deny("duplicate parameter");
            }
            Range result=statements(fn.body(),locals,0);
            if (result==null) throw deny("missing return summary");
            // Publish only after all syntactic returns have been checked.
            Summary completed=new Summary(result,heights.peek());
            summaries.put(sig,completed);
            return completed;
        } finally {
            heights.pop();
            active.remove(sig);
        }
    }

    private static Range joinReturns(Range a,Range b) {
        return a==null?b:b==null?a:a.union(b);
    }

    private Range statements(List<Ast.Stmt> body, Map<String,Range> locals, int depth) {
        if (depth > 64) throw deny("control flow too deep");
        Range returns=null;
        for (Ast.Stmt s : body) {
            if (s instanceof Ast.ReturnStmt r) {
                returns=joinReturns(returns,expression(r.value(), locals, depth + 1));
            } else if (s instanceof Ast.BindingStmt b) {
                Range range = expression(b.initializer(), locals, depth + 1);
                if (locals.putIfAbsent(b.name(), range) != null)
                    throw deny("shadowing is not supported");
            } else if (s instanceof Ast.IfStmt branch) {
                Map<String,Range> remaining = new HashMap<>(locals);
                for (Ast.IfBranch arm : branch.branches()) {
                    expression(arm.condition(), remaining, depth + 1);
                    returns=joinReturns(returns,statements(arm.body(), refine(arm.condition(), remaining, true), depth + 1));
                    remaining = refine(arm.condition(), remaining, false);
                }
                returns=joinReturns(returns,statements(branch.elseBody(), remaining, depth + 1));
            } else {
                throw deny("unverified statement: " + s.getClass().getSimpleName());
            }
        }
        return returns;
    }

    /**
     * Refine one immutable local against an exact singleton operand. Facts are
     * confined to the selected branch; no fact is exported at a join.
     * Unrecognized predicates and empty intersections retain the old interval:
     * even syntactically unreachable bodies are still checked conservatively.
     */
    private static Map<String,Range> refine(Ast.Expr predicate, Map<String,Range> input,
                                             boolean truth) {
        return refine(predicate, input, truth, 0);
    }

    private static Map<String,Range> refine(Ast.Expr predicate, Map<String,Range> input,
                                             boolean truth, int depth) {
        if (depth > 64) throw deny("predicate nesting too deep");
        Map<String,Range> result = new HashMap<>(input);
        if (predicate instanceof Ast.UnaryExpr u && u.operator().equals("!"))
            return refine(u.operand(), input, !truth, depth + 1);
        if (!(predicate instanceof Ast.BinaryExpr b)) return result;
        // Both conditions hold in true AND and false OR. For alternative
        // paths, use independently sound refinements and their hull. This
        // deliberately avoids exponential expansion into disjunctive paths.
        if (b.operator().equals("&&") || b.operator().equals("||")) {
            Map<String,Range> left = refine(b.left(), input, truth, depth + 1);
            if (b.operator().equals("&&") == truth)
                return refine(b.right(), left, truth, depth + 1);
            Map<String,Range> right = refine(b.right(), input, truth, depth + 1);
            for (String name : input.keySet())
                result.put(name, left.get(name).union(right.get(name)));
            return result;
        }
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
        if (!(left instanceof Ast.NameExpr name)) return result;
        Range current = input.get(name.name());
        if (current == null) return result;
        Range bound;
        if (right instanceof Ast.NameExpr n) bound = input.get(n.name());
        else if (right instanceof Ast.LiteralExpr lit
                && (lit.value() instanceof Byte || lit.value() instanceof Short
                    || lit.value() instanceof Integer || lit.value() instanceof Long)) {
            long v = ((Number)lit.value()).longValue();
            bound = Range.checked(v,v);
        } else return result;
        if (bound == null || bound.lo != bound.hi) return result;
        if (!truth) op = switch(op) {
            case "<" -> ">="; case "<=" -> ">";
            case ">" -> "<="; case ">=" -> "<";
            case "eq","==" -> "neq"; case "neq","!=" -> "eq";
            default -> "";
        };
        long k = bound.lo, lo = current.lo, hi = current.hi;
        switch(op) {
            case "<" -> hi = Math.min(hi,k-1);
            case "<=" -> hi = Math.min(hi,k);
            case ">" -> lo = Math.max(lo,k+1);
            case ">=" -> lo = Math.max(lo,k);
            case "eq","==" -> { lo = Math.max(lo,k); hi = Math.min(hi,k); }
            case "neq","!=" -> {
                if (lo == k) lo++;
                if (hi == k) hi--;
            }
            default -> { return result; }
        }
        if (lo <= hi) result.put(name.name(),Range.checked(lo,hi));
        return result;
    }

    private Range expression(Ast.Expr e, Map<String,Range> locals, int depth) {
        if (depth > 64 || e == null) throw deny("expression missing or too deep");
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
            Map<String,Range> rightLocals = switch (b.operator()) {
                case "&&" -> refine(b.left(), locals, true);
                case "||" -> refine(b.left(), locals, false);
                default -> locals;
            };
            Range r = expression(b.right(),rightLocals,depth+1);
            return switch (b.operator()) {
                case "+" -> Range.checked(l.lo+r.lo,l.hi+r.hi);
                case "-" -> Range.checked(l.lo-r.hi,l.hi-r.lo);
                case "*" -> product(l,r);
                case "eq","neq","==","!=","<","<=",">",">=","&&","||" -> Range.BOOL;
                case "&","|","^" -> Range.FULL;
                default -> throw deny("unverified operator: "+b.operator());
            };
        }
        if (e instanceof Ast.UnaryExpr u) {
            // The strict frontend admits the signed minimum as unary minus
            // over its positive literal magnitude, not as a positive i32 value.
            if (u.operator().equals("-") && u.operand() instanceof Ast.LiteralExpr lit
                    && lit.value() instanceof Long magnitude && magnitude == 2147483648L)
                return Range.checked(Integer.MIN_VALUE,Integer.MIN_VALUE);
            Range r=expression(u.operand(),locals,depth+1);
            return switch(u.operator()) {
                case "-" -> Range.checked(-r.hi,-r.lo);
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
            for (Ast.Expr arg:c.arguments()) expression(arg,locals,depth+1);
            if (c.typeArgumentsPresent() || !c.typeArguments().isEmpty())
                throw deny("generic call is not admitted");
            Ast.NameExpr name=(Ast.NameExpr)c.callee();
            Summary callee=summary(new Signature(name.name(),c.arguments().size()));
            heights.push(Math.max(heights.pop(),1+callee.height()));
            return callee.range();
        }
        throw deny("unverified expression: "+e.getClass().getSimpleName());
    }

    private static Range product(Range a,Range b) {
        // Products of signed i32 endpoints fit signed long; no host overflow.
        long p=a.lo*b.lo,q=a.lo*b.hi,r=a.hi*b.lo,s=a.hi*b.hi;
        return Range.checked(Math.min(Math.min(p,q),Math.min(r,s)),
                Math.max(Math.max(p,q),Math.max(r,s)));
    }

    private static IllegalArgumentException deny(String reason) {
        return new IllegalArgumentException("RT-CHECKED-I32: "+reason);
    }
}
