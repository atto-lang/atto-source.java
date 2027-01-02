package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Closed, pure integer and Boolean list compilation profile. No guest source or AST reaches
 * either executable. Reject unproved arithmetic, memory and iteration bounds.
 */
public final class ListAot {
    private ListAot() {}
    record Output(String javaSource, String llvm) {}
    private enum Kind { INT, BOOL, LIST, BOOL_LIST, MOVED }
    // Bounds describe the element range even when a filter excludes all items.
    private record Value(Kind kind, String id, long lo, long hi, int capacity) {}
    private final Map<String, Value> scope = new HashMap<>();
    private final StringBuilder java = new StringBuilder(), storage = new StringBuilder(), ir = new StringBuilder();
    private int serial, slots, work, comprehensions;
    private int activationBound = 1;
    private String fresh() { return "v" + serial++; }
    private static void require(boolean ok, String code) {
        if (!ok) throw new IllegalArgumentException(code);
    }
    private void emit(String j, String ll) {
        java.append("    ").append(j).append('\n');
        ir.append("  ").append(ll).append('\n');
    }
    private String op(String instruction) {
        String id = "%" + fresh();
        ir.append("  ").append(id).append(" = ").append(instruction).append('\n');
        return id;
    }
    private void label(String l) { ir.append(l).append(":\n"); }
    private void jump(String l) { ir.append("  br label %").append(l).append('\n'); }
    private static String ref(Value v) { return "%" + v.id; }
    private static Value checkedInt(String id, long lo, long hi) {
        require(lo >= Integer.MIN_VALUE && hi <= Integer.MAX_VALUE, "E_LIST_RANGE");
        return new Value(Kind.INT, id, lo, hi, 0);
    }
    private static Value bool(String id) { return new Value(Kind.BOOL, id, 0, 1, 0); }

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
        String id = fresh();
        if (e instanceof Ast.LiteralExpr lit && lit.value() instanceof Long n) {
            Value v = checkedInt(id, n, n);
            emit("long " + id + " = " + n + "L;", ref(v) + " = add i64 0, " + n);
            return v;
        }
        if (e instanceof Ast.LiteralExpr lit && lit.value() instanceof Boolean b) {
            emit("boolean " + id + " = " + b + ";", "%" + id + " = or i1 false, " + b);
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
            for (var item : items) append(v, item);
            return v;
        }
        if (!(e instanceof Ast.BinaryExpr b)) throw new IllegalArgumentException("E_LIST_EXPRESSION");
        Value l = expr(b.left()), r = expr(b.right());
        if ((l.kind == Kind.LIST || l.kind == Kind.BOOL_LIST) && r.kind == l.kind && b.operator().equals("eq")) {
            String n = length(l), m = length(r);
            String size = op("mul i64 " + n + ", 8");
            // Compare only the initialized prefix common to both operands.
            String same = op("icmp eq i64 " + n + ", " + m);
            String bytes = op("select i1 " + same + ", i64 " + size + ", i64 0");
            String cmp = op("call i32 @memcmp(ptr " + ref(l) + ", ptr " + ref(r) + ", i64 " + bytes + ")");
            String equal = op("icmp eq i32 " + cmp + ", 0");
            emit("boolean " + id + " = java.util.Arrays.equals(" + l.id + ", 0, " + l.id
                    + "n, " + r.id + ", 0, " + r.id + "n);", "%" + id + " = and i1 " + same + ", " + equal);
            return bool(id);
        }
        require(l.kind == Kind.INT && r.kind == Kind.INT, "E_LIST_OPERAND");
        String token = b.operator();
        String code = switch (token) {
            case "+" -> "add"; case "-" -> "sub"; case "*" -> "mul";
            case "eq" -> "icmp eq"; case "neq" -> "icmp ne";
            case ">" -> "icmp sgt"; case "<" -> "icmp slt";
            case ">=" -> "icmp sge"; case "<=" -> "icmp sle";
            default -> throw new IllegalArgumentException("E_LIST_OPERATOR");
        };
        boolean comparison = code.startsWith("icmp");
        String jop = token.equals("eq") ? "==" : token.equals("neq") ? "!=" : token;
        emit((comparison ? "boolean " : "long ") + id + " = " + l.id + " " + jop + " " + r.id + ";",
                "%" + id + " = " + code + " i64 " + ref(l) + ", " + ref(r));
        if (comparison) return bool(id);
        if (token.equals("+")) return checkedInt(id, l.lo + r.lo, l.hi + r.hi);
        if (token.equals("-")) return checkedInt(id, l.lo - r.hi, l.hi - r.lo);
        long[] products = {l.lo*r.lo, l.lo*r.hi, l.hi*r.lo, l.hi*r.hi};
        Arrays.sort(products);
        return checkedInt(id, products[0], products[3]);
    }

    private Value allocate(String a, int cap, long lo, long hi, Kind kind) {
        require(cap >= 0 && cap <= 8192 - slots, "E_LIST_STORAGE");
        slots += cap;
        storage.append("  %").append(a).append(" = alloca i64, i64 ").append(Math.max(1, cap))
                .append("\n  %").append(a).append("n = alloca i64\n");
        emit("long[] " + a + " = new long[" + cap + "]; int " + a + "n = 0;", "store i64 0, ptr %" + a + "n");
        return new Value(kind, a, lo, hi, cap);
    }
    private String length(Value a) { return op("load i64, ptr " + ref(a) + "n"); }
    private String address(Value a, String index) {
        return op("getelementptr i64, ptr " + ref(a) + ", i64 " + index);
    }
    private void append(Value a, Value element) {
        String n = length(a), ptr = address(a, n);
        // Storage slots are canonical 0/1 for booleans. Predicates stay i1.
        boolean flag = element.kind == Kind.BOOL;
        String value = flag ? op("zext i1 " + ref(element) + " to i64") : ref(element);
        emit(a.id + "[" + a.id + "n++] = " + element.id + (flag ? " ? 1L : 0L;" : ";"),
                "store i64 " + value + ", ptr " + ptr);
        String next = op("add i64 " + n + ", 1");
        ir.append("  store i64 ").append(next).append(", ptr ").append(ref(a)).append("n\n");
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

    private Value comprehension(Ast.CompBody body, boolean directInitializer) {
        require(body.qualifiers().size() <= 32, "E_LIST_DEPTH");
        int j = java.length(), ll = ir.length();
        String dest = fresh();
        // One append per surviving binding tuple. Compute a static upper
        // bound using each generator's maximum length, including dependent
        // sources. Guards never increase the bound. Hoist the allocation.
        Value result = clauses(body, 0, 1, dest, directInitializer);
        String jbody = java.substring(j), llbody = ir.substring(ll);
        java.setLength(j);
        ir.setLength(ll);
        allocate(dest, result.capacity, result.lo, result.hi, result.kind);
        java.append(jbody);
        ir.append(llbody);
        return result;
    }

    private Value clauses(Ast.CompBody body, int depth, int bound, String dest, boolean once) {
        if (depth == body.qualifiers().size()) {
            Ast.Expr projection = body.projection().value();
            int saved = activationBound;
            activationBound = Math.multiplyExact(saved, bound);
            if (projection instanceof Ast.RuntimeCallExpr loan && loan.operation().equals("borrow"))
                throw new IllegalArgumentException("E_LIST_BORROW_ESCAPE");
            if (projection instanceof Ast.LiteralExpr lit && lit.value() instanceof String)
                throw new IllegalArgumentException("E_LIST_PROJECTION");
            Value item = expr(projection);
            activationBound = saved;
            require(item.kind == Kind.INT || item.kind == Kind.BOOL, "E_LIST_PROJECTION");
            Value result = new Value(item.kind == Kind.BOOL ? Kind.BOOL_LIST : Kind.LIST, dest, item.lo, item.hi, bound);
            append(result, item);
            return result;
        }
        String exit = fresh(), enter = fresh();
        if (body.qualifiers().get(depth) instanceof Ast.CompWhen guard) {
            int saved = activationBound;
            activationBound = Math.multiplyExact(saved, bound);
            Value test = expr(guard.predicate());
            activationBound = saved;
            require(test.kind == Kind.BOOL, "E_LIST_GUARD");
            emit("if (" + test.id + ") {", "br i1 " + ref(test) + ", label %" + enter + ", label %" + exit);
            label(enter);
            Value out = clauses(body, depth + 1, bound, dest, false);
            jump(exit);
            label(exit);
            java.append("    }\n");
            return out;
        }
        Ast.CompFor gen = (Ast.CompFor) body.qualifiers().get(depth);
        int saved = activationBound;
        activationBound = Math.multiplyExact(saved, bound);
        Value source = generatorSource(gen.source(), once);
        activationBound = saved;
        require(source.kind == Kind.LIST || source.kind == Kind.BOOL_LIST, "E_LIST_ITERABLE");
        long visits = (long) bound * source.capacity;
        require(visits <= 65536 && visits * activationBound <= 65536 - work, "E_LIST_WORK");
        work += (int) visits * activationBound;
        String idx = fresh(), test = fresh(), name = fresh();
        storage.append("  %").append(idx).append(" = alloca i64\n");
        emit("for (int " + idx + " = 0; " + idx + " < " + source.id + "n; ++" + idx + ") {",
                "store i64 0, ptr %" + idx);
        jump(test);
        label(test);
        String i = op("load i64, ptr %" + idx);
        String more = op("icmp ult i64 " + i + ", " + length(source));
        ir.append("  br i1 ").append(more).append(", label %").append(enter).append(", label %").append(exit).append('\n');
        label(enter);
        boolean flags = source.kind == Kind.BOOL_LIST;
        String load = "load i64, ptr " + address(source, i);
        emit((flags ? "boolean " : "long ") + name + " = " + source.id + "[" + idx + "]" + (flags ? " != 0;" : ";"),
                "%" + name + " = " + (flags ? "icmp ne i64 " + op(load) + ", 0" : load));
        Value old = scope.put(gen.binder(), flags ? bool(name) : checkedInt(name, source.lo, source.hi));
        Value result = clauses(body, depth + 1, (int) visits, dest, false);
        if (old == null) scope.remove(gen.binder()); else scope.put(gen.binder(), old);
        String next = op("add i64 " + i + ", 1");
        emit("}", "store i64 " + next + ", ptr %" + idx);
        jump(test);
        label(exit);
        return result;
    }

    private static int exitCode(Ast.Expr e) {
        if (e instanceof Ast.LiteralExpr l && l.value() instanceof Long n && n >= 0 && n <= 255)
            return n.intValue();
        throw new IllegalArgumentException("E_LIST_EXIT");
    }

    static Output compileSource(String source) {
        Ast.Program program = Parser.parseListProgram(source);
        // Keep bounded diagnostics stable. No generated text leaves this
        // method until the normal type and ownership passes also succeed.
        Output checked = lower(program);
        dev.oreslang.types.TypeChecker.check(program);
        return checked;
    }

    private static Output lower(Ast.Program p) {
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
        return new ListAot().compile(f.body());
    }

    private Output compile(List<Ast.Stmt> statements) {
        var integer = Ast.TypeRef.simple("int");
        var flags = new Ast.TypeRef("List", List.of(Ast.TypeRef.simple("bool")), false);
        var list = new Ast.TypeRef("List", List.of(integer), false);
        for (int i = 0; i < statements.size()-1; ++i) {
            if (!(statements.get(i) instanceof Ast.BindingStmt b) || b.kind() != Ast.BindingKind.VAL
                    || b.inferredTypeName() != null || scope.containsKey(b.name()) || b.name().equals("std"))
                throw new IllegalArgumentException("E_LIST_BINDING");
            Value v = expr(b.initializer(), true);
            boolean boolDest = flags.equals(b.declaredType());
            if (boolDest && b.initializer() instanceof Ast.ListExpr lit && lit.elements().isEmpty())
                v = new Value(Kind.BOOL_LIST, v.id, 0, 1, 0);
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
            String code = op("select i1 " + ref(condition) + ", i32 " + yes + ", i32 " + no);
            emit("System.exit(" + condition.id + " ? " + yes + " : " + no + ");", "ret i32 " + code);
        } else {
            int code = exitCode(ret.value());
            emit("System.exit(" + code + ");", "ret i32 " + code);
        }
        require(comprehensions > 0, "E_LIST_PROGRAM");
        return new Output("public final class Guest { public static void main(String[] args) {\n"
                + java + "} }\n", "declare i32 @memcmp(ptr, ptr, i64)\ndefine i32 @main() {\nentry:\n"
                + storage + ir + "}\n");
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("usage: ListAot SOURCE.atto NEW_DIRECTORY");
        Output out = compileSource(Files.readString(Path.of(args[0])));
        Path dir = Files.createDirectory(Path.of(args[1]));
        Files.writeString(dir.resolve("Guest.java"), out.javaSource());
        Files.writeString(dir.resolve("guest.ll"), out.llvm());
    }
}
