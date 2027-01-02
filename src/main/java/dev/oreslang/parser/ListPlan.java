package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import dev.oreslang.types.TypeChecker;
import java.util.*;

/**
 * Typed, bounded loop plan. Only checked Atto programs can produce one.
 * Each slot is assigned by one static site. Dependent sites run inside the
 * enclosing loop. A list's live prefix is distinct from its capacity.
 */
public final class ListPlan {
    public enum Kind { INT, BOOL, LIST, BOOL_LIST, MOVED }
    public enum Access { READ, BORROW, TAKE }
    public record Value(Kind kind, int id, long lo, long hi, int capacity) {}
    public sealed interface Op permits Constant, Binary, Reserve, Append, Loop, Guard, Finish {}
    public record Constant(Value target, long value) implements Op {}
    public record Binary(Value target, Value left, String operator, Value right) implements Op {}
    public record Reserve(Value list) implements Op {}
    public record Append(Value list, Value item) implements Op {}
    public record Loop(Value source, Value binder, Access access, List<Op> body) implements Op {
        public Loop { body = List.copyOf(body); }
    }
    public record Guard(Value predicate, List<Op> body) implements Op {
        public Guard { body = List.copyOf(body); }
    }
    public record Finish(Value condition, int yes, int no) implements Op {}

    private final List<Op> steps;
    private final int slots;
    private ListPlan(Builder builder) {
        steps = List.copyOf(builder.code);
        slots = builder.serial;
    }
    public List<Op> steps() { return steps; }
    public int slots() { return slots; }

    public static ListPlan check(String source) {
        Ast.Program p = Parser.parseListProgram(source);
        Builder builder = new Builder();
        // Validate the bounded subset before the general passes. Preserve
        // its specific diagnostics, including checks in unreachable clauses.
        builder.collect(p);
        Ast.Program checked = TypeChecker.check(p);
        if (checked != p) {
            // Lower the checker's program if normalization rebuilt the AST.
            // The earlier bounds and slots cannot be reused for a new tree.
            builder = new Builder();
            builder.collect(checked);
        }
        return new ListPlan(builder);
    }

    private static void require(boolean ok, String code) {
        if (!ok) throw new IllegalArgumentException(code);
    }
    private static final class Builder {
        private final Map<String, Value> scope = new HashMap<>();
        private List<Op> code = new ArrayList<>();
        private int serial, slots, work, comprehensions;
        private int activationBound = 1;
        private int fresh() { return serial++; }
        private static Value checkedInt(int id, long lo, long hi) {
            require(lo >= Integer.MIN_VALUE && hi <= Integer.MAX_VALUE, "E_LIST_RANGE");
            return new Value(Kind.INT, id, lo, hi, 0);
        }
        private static Value bool(int id) { return new Value(Kind.BOOL, id, 0, 1, 0); }

        private Value allocate(int id, int cap, long lo, long hi, Kind kind) {
            require(cap >= 0 && cap <= 8192 - slots, "E_LIST_STORAGE");
            slots += cap;
            Value result = new Value(kind, id, lo, hi, cap);
            code.add(new Reserve(result));
            return result;
        }

        private Value expr(Ast.Expr e) { return expr(e, false); }

        private Value expr(Ast.Expr e, boolean directInitializer) {
            if (e instanceof Ast.ComprehensionExpr c) {
                require(c.form() == Ast.ComprehensionForm.LIST_BANG || !scope.containsKey("std"), "E_LIST_STD_SHADOW");
                require(++comprehensions <= 32, "E_LIST_COUNT");
                return comprehension(c.body(), directInitializer);
            }
            if (e instanceof Ast.NameExpr n) {
                Value v = scope.get(n.name());
                require(v != null, "E_LIST_SCOPE");
                require(v.kind != Kind.MOVED, "E_LIST_USE_AFTER_MOVE");
                return v;
            }
            int id = fresh();
            if (e instanceof Ast.LiteralExpr lit && lit.value() instanceof Long n) {
                Value v = checkedInt(id, n, n);
                code.add(new Constant(v, n));
                return v;
            }
            if (e instanceof Ast.LiteralExpr lit && lit.value() instanceof Boolean b) {
                code.add(new Constant(bool(id), b ? 1 : 0));
                return bool(id);
            }
            if (e instanceof Ast.UnaryExpr u && u.operator().equals("-"))
                return expr(new Ast.BinaryExpr("-", new Ast.LiteralExpr(0L), u.operand()));
            if (e instanceof Ast.ListExpr list && !list.explicitArrayConstructor()) {
                List<Value> items = list.elements().stream().map(this::expr).toList();
                long lo = 0, hi = 0;
                boolean flags = !items.isEmpty() && items.getFirst().kind == Kind.BOOL;
                for (var item : items) {
                    require(item.kind == (flags ? Kind.BOOL : Kind.INT), "E_LIST_ELEMENT");
                    lo = Math.min(lo, item.lo);
                    hi = Math.max(hi, item.hi);
                }
                Value v = allocate(fresh(), items.size(), lo, hi, flags ? Kind.BOOL_LIST : Kind.LIST);
                for (var item : items) code.add(new Append(v, item));
                return v;
            }
            if (!(e instanceof Ast.BinaryExpr b)) throw new IllegalArgumentException("E_LIST_EXPRESSION");
            Value l = expr(b.left()), r = expr(b.right());
            if ((l.kind == Kind.LIST || l.kind == Kind.BOOL_LIST) && r.kind == l.kind && b.operator().equals("eq")) {
                code.add(new Binary(bool(id), l, "eq", r));
                return bool(id);
            }
            require(l.kind == Kind.INT && r.kind == Kind.INT, "E_LIST_OPERAND");
            String token = b.operator();
            Value out = operation(id, l, token, r);
            code.add(new Binary(out, l, token, r));
            return out;
        }

        private Value operation(int id, Value l, String token, Value r) {
            if (Set.of("eq","neq",">","<",">=","<=").contains(token)) return bool(id);
            require(Set.of("+","-","*").contains(token), "E_LIST_OPERATOR");
            if (token.equals("+")) return checkedInt(id, l.lo + r.lo, l.hi + r.hi);
            if (token.equals("-")) return checkedInt(id, l.lo - r.hi, l.hi - r.lo);
            long[] products = {l.lo*r.lo, l.lo*r.hi, l.hi*r.lo, l.hi*r.hi};
            Arrays.sort(products);
            return checkedInt(id, products[0], products[3]);
        }

        // No aliases or mutation are admitted. A shared read lasts for the loop.
        // A move transfers the existing storage to that loop, including for [].
        private Value generatorSource(Ast.Expr source, boolean once) {
            if (!(source instanceof Ast.RuntimeCallExpr call)
                    || !(call.operation().equals("take") || call.operation().equals("borrow")))
                return expr(source);
            if (call.arguments().size() != 1 || !(call.arguments().getFirst() instanceof Ast.NameExpr name))
                throw new IllegalArgumentException("E_LIST_OWNER");
            Value owner = expr(name);
            require(owner.kind == Kind.LIST || owner.kind == Kind.BOOL_LIST, "E_LIST_ITERABLE");
            if (call.operation().equals("take")) {
                require(once, "E_LIST_MOVE_CONTEXT");
                // The normal binder push/pop restores this marker after shadowing.
                scope.put(name.name(), new Value(Kind.MOVED, owner.id, 0, 0, 0));
            }
            return owner;
        }

        private Value comprehension(Ast.CompBody body, boolean direct) {
            require(body.qualifiers().size() <= 32, "E_LIST_DEPTH");
            List<Op> outer = code;
            code = new ArrayList<>();
            Value result = clauses(body, 0, 1, fresh(), direct);
            List<Op> loops = code;
            code = outer;
            allocate(result.id, result.capacity, result.lo, result.hi, result.kind);
            code.addAll(loops);
            return result;
        }

        private Value clauses(Ast.CompBody body, int depth, int bound, int dest, boolean once) {
            int saved = activationBound;
            activationBound = Math.multiplyExact(saved, bound);
            if (depth == body.qualifiers().size()) {
                Ast.Expr projection = body.projection().value();
                if (projection instanceof Ast.RuntimeCallExpr loan && loan.operation().equals("borrow"))
                    throw new IllegalArgumentException("E_LIST_BORROW_ESCAPE");
                if (projection instanceof Ast.LiteralExpr lit && lit.value() instanceof String)
                    throw new IllegalArgumentException("E_LIST_PROJECTION");
                Value item = expr(projection);
                activationBound = saved;
                require(item.kind == Kind.INT || item.kind == Kind.BOOL, "E_LIST_PROJECTION");
                Value result = new Value(item.kind == Kind.BOOL ? Kind.BOOL_LIST : Kind.LIST,
                        dest, item.lo, item.hi, bound);
                code.add(new Append(result, item));
                return result;
            }
            List<Op> outer = code;
            if (body.qualifiers().get(depth) instanceof Ast.CompWhen guard) {
                Value test = expr(guard.predicate());
                activationBound = saved;
                require(test.kind == Kind.BOOL, "E_LIST_GUARD");
                code = new ArrayList<>();
                Value result = clauses(body, depth + 1, bound, dest, false);
                outer.add(new Guard(test, code));
                code = outer;
                return result;
            }
            Ast.CompFor gen = (Ast.CompFor) body.qualifiers().get(depth);
            if (gen.source() instanceof Ast.ListExpr literal && literal.elements().isEmpty())
                throw new IllegalArgumentException("E_LIST_EMPTY_SOURCE");
            Value source = generatorSource(gen.source(), once);
            activationBound = saved;
            require(source.kind == Kind.LIST || source.kind == Kind.BOOL_LIST, "E_LIST_ITERABLE");
            Access access = gen.source() instanceof Ast.RuntimeCallExpr call
                    ? (call.operation().equals("take") ? Access.TAKE : Access.BORROW) : Access.READ;
            long visits = (long) bound * source.capacity;
            require(visits <= 65536 && visits * activationBound <= 65536 - work, "E_LIST_WORK");
            work += (int) visits * activationBound;
            Value binder = source.kind == Kind.BOOL_LIST ? bool(fresh()) : checkedInt(fresh(), source.lo, source.hi);
            Value old = scope.put(gen.binder(), binder);
            code = new ArrayList<>();
            Value result = clauses(body, depth + 1, (int) visits, dest, false);
            if (old == null) scope.remove(gen.binder()); else scope.put(gen.binder(), old);
            outer.add(new Loop(source, binder, access, code));
            code = outer;
            return result;
        }

        private static int exitCode(Ast.Expr e) {
            if (e instanceof Ast.LiteralExpr l && l.value() instanceof Long n && n >= 0 && n <= 255)
                return n.intValue();
            throw new IllegalArgumentException("E_LIST_EXIT");
        }

        private void collect(Ast.Program p) {
            require(p.namespace() == null && p.imports().isEmpty() && p.exports().isEmpty()
                    && p.modules().size() == 1, "E_LIST_PROGRAM");
            var module = p.modules().getFirst();
            require(module.name().equals(Parser.ROOT_MODULE) && module.declarations().size() == 1
                    && module.annotations().isEmpty() && module.contracts().isEmpty(), "E_LIST_MODULE");
            if (!(module.declarations().getFirst() instanceof Ast.FunctionDecl f))
                throw new IllegalArgumentException("E_LIST_MAIN");
            require(f.name().equals("main") && f.kind() == Ast.CallableKind.FNC && f.visibility() == Ast.Visibility.PUBLIC
                    && !f.async() && !f.generator() && !f.suspends() && !f.trapped() && !f.structural()
                    && !f.nonLexical() && f.actorKind() == Ast.ActorKind.NONE && f.parameters().isEmpty()
                    && f.annotations().isEmpty() && f.genericParameters().isEmpty() && f.genericSpecs().isEmpty()
                    && f.effects().equals(Ast.EffectSpec.none()) && Ast.TypeRef.simple("int").equals(f.returnType())
                    && !f.body().isEmpty() && f.body().size() <= 128, "E_LIST_MAIN");
            compile(f.body());
        }

        private void compile(List<Ast.Stmt> statements) {
            var integer = Ast.TypeRef.simple("int");
            var flags = new Ast.TypeRef("List", List.of(Ast.TypeRef.simple("bool")), false);
            var list = new Ast.TypeRef("List", List.of(integer), false);
            for (int i = 0; i < statements.size()-1; ++i) {
                if (!(statements.get(i) instanceof Ast.BindingStmt b) || b.kind() != Ast.BindingKind.VAL
                        || b.inferredTypeName() != null || scope.containsKey(b.name()) || b.name().equals("std"))
                    throw new IllegalArgumentException("E_LIST_BINDING");
                boolean boolDest = flags.equals(b.declaredType());
                Value v = boolDest && b.initializer() instanceof Ast.ListExpr lit
                        && !lit.explicitArrayConstructor() && lit.elements().isEmpty()
                        ? allocate(fresh(), 0, 0, 1, Kind.BOOL_LIST) : expr(b.initializer(), true);
                boolean compatible = (v.kind == Kind.LIST && list.equals(b.declaredType()))
                        || (v.kind == Kind.BOOL_LIST && boolDest);
                if (b.initializer() instanceof Ast.ComprehensionExpr) {
                    // The projection is checked even for empty sources. Keep its element
                    // type in scope for dependent generators, never infer from length.
                    require(compatible || (b.declaredType() == null
                            && (v.kind == Kind.LIST || v.kind == Kind.BOOL_LIST)), "E_LIST_PROJECTION");
                }
                else require((v.kind == Kind.INT && integer.equals(b.declaredType()))
                        || (compatible && b.initializer() instanceof Ast.ListExpr), "E_LIST_DESTINATION");
                scope.put(b.name(), v);
            }

            if (!(statements.getLast() instanceof Ast.ReturnStmt ret))
                throw new IllegalArgumentException("E_LIST_RETURN");
            if (ret.value() instanceof Ast.ConditionalExpr c) {
                Value condition = expr(c.condition());
                require(condition.kind == Kind.BOOL, "E_LIST_CONDITION");
                int yes = exitCode(c.whenTrue()), no = exitCode(c.whenFalse());
                code.add(new Finish(condition, yes, no));
            } else {
                int exit = exitCode(ret.value());
                code.add(new Finish(null, exit, exit));
            }
            require(comprehensions > 0, "E_LIST_PROGRAM");
        }
    }
}
