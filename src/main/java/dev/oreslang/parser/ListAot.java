package dev.oreslang.parser;

import dev.oreslang.parser.ListPlan.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Pure backend emission. No parser, ownership operation or guest AST reaches an executable. */
public final class ListAot {
    private ListAot() {}
    record Output(String javaSource, String llvm) {}
    private final StringBuilder java = new StringBuilder(), storage = new StringBuilder(), ir = new StringBuilder();
    private int serial;
    private String fresh() { return "t" + serial++; }
    private static String id(Value v) { return "v" + v.id(); }
    private static String ref(Value v) { return "%" + id(v); }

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

    private void block(List<Op> steps) {
        for (Op step : steps) {
            switch (step) {
                case Constant c -> {
                    Value v = c.target();
                    if (v.kind() == Kind.BOOL) {
                        boolean flag = c.value() != 0;
                        emit("boolean " + id(v) + " = " + flag + ";", ref(v) + " = or i1 false, " + flag);
                    } else {
                        emit("long " + id(v) + " = " + c.value() + "L;", ref(v) + " = add i64 0, " + c.value());
                    }
                }
                case Binary b -> binary(b);
                case Reserve r -> reserve(id(r.list()), r.list().capacity());
                case Append a -> append(a.list(), a.item());
                case Loop loop -> loop(loop);
                case Guard guard -> {
                    String enter = fresh(), exit = fresh();
                    emit("if (" + id(guard.predicate()) + ") {",
                            "br i1 " + ref(guard.predicate()) + ", label %" + enter + ", label %" + exit);
                    label(enter);
                    block(guard.body());
                    jump(exit);
                    label(exit);
                    java.append("    }\n");
                }
                case Finish f -> {
                    if (f.condition() == null) {
                        emit("System.exit(" + f.yes() + ");", "ret i32 " + f.yes());
                    } else {
                        String code = op("select i1 " + ref(f.condition()) + ", i32 " + f.yes() + ", i32 " + f.no());
                        emit("System.exit(" + id(f.condition()) + " ? " + f.yes() + " : " + f.no() + ");", "ret i32 " + code);
                    }
                }
            }
        }
    }

    private void binary(Binary b) {
        Value l = b.left(), r = b.right();
        String id = id(b.target());
        if (l.kind() == Kind.LIST || l.kind() == Kind.BOOL_LIST) {
            String n = length(l), m = length(r);
            String size = op("mul i64 " + n + ", 8");
            // Compare only the initialized prefix common to both operands.
            String same = op("icmp eq i64 " + n + ", " + m);
            String bytes = op("select i1 " + same + ", i64 " + size + ", i64 0");
            String cmp = op("call i32 @memcmp(ptr " + ref(l) + ", ptr " + ref(r) + ", i64 " + bytes + ")");
            String equal = op("icmp eq i32 " + cmp + ", 0");
            emit("boolean " + id + " = java.util.Arrays.equals(" + id(l) + ", 0, " + id(l)
                    + "n, " + id(r) + ", 0, " + id(r) + "n);", "%" + id + " = and i1 " + same + ", " + equal);
            return;
        }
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
        emit((comparison ? "boolean " : "long ") + id + " = " + id(l) + " " + jop + " " + id(r) + ";",
                "%" + id + " = " + code + " i64 " + ref(l) + ", " + ref(r));
    }

    private void reserve(String a, int cap) {
        storage.append("  %").append(a).append(" = alloca i64, i64 ").append(Math.max(1, cap))
                .append("\n  %").append(a).append("n = alloca i64\n");
        emit("long[] " + a + " = new long[" + cap + "]; int " + a + "n = 0;", "store i64 0, ptr %" + a + "n");
    }
    private String length(Value a) { return op("load i64, ptr " + ref(a) + "n"); }
    private String address(Value a, String index) {
        return op("getelementptr i64, ptr " + ref(a) + ", i64 " + index);
    }
    private void append(Value a, Value element) {
        String n = length(a), ptr = address(a, n);
        // Storage slots are canonical 0/1 for booleans. Predicates stay i1.
        boolean flag = element.kind() == Kind.BOOL;
        String value = flag ? op("zext i1 " + ref(element) + " to i64") : ref(element);
        emit(id(a) + "[" + id(a) + "n++] = " + id(element) + (flag ? " ? 1L : 0L;" : ";"),
                "store i64 " + value + ", ptr " + ptr);
        String next = op("add i64 " + n + ", 1");
        ir.append("  store i64 ").append(next).append(", ptr ").append(ref(a)).append("n\n");
    }

    private void loop(Loop loop) {
        Value source = loop.source();
        String enter = fresh(), exit = fresh();
        String idx = fresh(), test = fresh(), name = id(loop.binder());
        storage.append("  %").append(idx).append(" = alloca i64\n");
        emit("for (int " + idx + " = 0; " + idx + " < " + id(source) + "n; ++" + idx + ") {",
                "store i64 0, ptr %" + idx);
        jump(test);
        label(test);
        String i = op("load i64, ptr %" + idx);
        String more = op("icmp ult i64 " + i + ", " + length(source));
        ir.append("  br i1 ").append(more).append(", label %").append(enter).append(", label %").append(exit).append('\n');
        label(enter);
        boolean flags = source.kind() == Kind.BOOL_LIST;
        String load = "load i64, ptr " + address(source, i);
        emit((flags ? "boolean " : "long ") + name + " = " + id(source) + "[" + idx + "]" + (flags ? " != 0;" : ";"),
                "%" + name + " = " + (flags ? "icmp ne i64 " + op(load) + ", 0" : load));
        block(loop.body());
        String next = op("add i64 " + i + ", 1");
        emit("}", "store i64 " + next + ", ptr %" + idx);
        jump(test);
        label(exit);
    }

    static Output compileSource(String source) {
        ListPlan plan = ListPlan.check(source);
        return new ListAot().render(plan);
    }

    private Output render(ListPlan plan) {
        block(plan.steps());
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
