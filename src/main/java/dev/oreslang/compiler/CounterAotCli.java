package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.runtime.CounterStorage;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

/** Compile a checked counter program and its two Atto library units to a standalone JVM jar. */
public final class CounterAotCli {
    private static final String STD = "@atto.std/sharded_counter.atto";
    private static final String CORE = "@atto.core/counter_math.atto";
    private static final String MAIN = "CounterProgram";
    private static final String PRELUDE = """
            import java.util.concurrent.*;
            import java.util.concurrent.atomic.AtomicInteger;
            public final class CounterProgram {
                static final int WIDTH = Math.min(4096, Runtime.getRuntime().availableProcessors());
                static final ThreadLocal<Integer> SLOT = new ThreadLocal<>();
                static final class Cell extends dev.oreslang.runtime.CounterStorage {
                    Cell(boolean fp) { super(fp, WIDTH, true); }
                    Cell(boolean fp, long width) { super(fp, width, false); }
                    protected int workerCount() { return WIDTH; }
                    protected int workerSlot() { return SLOT.get() == null ? 0 : SLOT.get(); }
                }
                public static void main(String[] args) throws Exception {
                    var next = new AtomicInteger(1);
                    try (var workers = Executors.newFixedThreadPool(WIDTH, work -> {
                        int slot = Math.floorMod(next.getAndIncrement(), WIDTH);
                        return Thread.ofPlatform().unstarted(() -> {
                            SLOT.set(slot);
                            work.run();
                        });
                    })) {
                        run(workers);
                    }
                }
            """;

    public static void main(String[] args) throws IOException {
        if (args.length != 2) throw new IllegalArgumentException("usage: CounterAotCli ENTRY.atto OUTPUT.jar");
        compile(Path.of(args[0]), Path.of(args[1]));
    }

    public static void compile(Path entry, Path output) throws IOException {
        Path root = entry.toAbsolutePath().normalize();
        var graph = LinkedProgramRunner.validateCheckedSourceGraph(root, System.getenv());
        String source = new CounterAotCli(graph).emit(root.toString());
        Path parent = output.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path dir = Files.createTempDirectory(parent, ".atto-counter-");
        try {
            Path classes = dir.resolve("classes");
            StaticJavaAotSupport.compile(MAIN, source, classes);
            Manifest manifest = new Manifest();
            manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
            manifest.getMainAttributes().putValue("Main-Class", MAIN);
            Path jar = dir.resolve("program.jar");
            try (var out = new JarOutputStream(Files.newOutputStream(jar), manifest);
                 var entries = Files.list(classes)) {
                for (Path file : entries.sorted().toList()) {
                    if (!file.toString().endsWith(".class")) continue;
                    out.putNextEntry(new JarEntry(file.getFileName().toString()));
                    Files.copy(file, out);
                    out.closeEntry();
                }
                addClass(out, CounterStorage.class);
                for (var nested : CounterStorage.class.getDeclaredClasses()) addClass(out, nested);
            }
            Files.move(jar, output);
        } finally {
            try (var files = Files.walk(dir)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
    }

    private static void addClass(JarOutputStream out, Class<?> type) throws IOException {
        String name = type.getName().replace('.', '/') + ".class";
        try (var in = type.getResourceAsStream("/" + name)) {
            if (in == null) throw new IOException("Missing runtime class " + name);
            out.putNextEntry(new JarEntry(name));
            in.transferTo(out);
            out.closeEntry();
        }
    }

    private final LinkedProgramRunner.StaticSourceGraph graph;
    private final StringBuilder code = new StringBuilder(PRELUDE);
    private String unit;
    private Ast.ModuleDecl module;
    private Map<String, String> locals;
    private boolean task;
    private int depth;
    private final Set<String> pending = new java.util.HashSet<>();

    private CounterAotCli(LinkedProgramRunner.StaticSourceGraph graph) {
        this.graph = graph;
    }

    private static IllegalArgumentException unsupported(String detail) {
        return new IllegalArgumentException("ATTO_COUNTER_AOT: unsupported " + detail);
    }

    private static String id(String name) {
        if (!name.matches("[a-zA-Z_][a-zA-Z_0-9]*")) throw unsupported("identifier");
        return "v_" + name;
    }

    private static String type(Ast.TypeRef t) {
        if (t.name().equals("ShardedCounter")) return "cell_" + t.arguments().getFirst().name();
        return t.name();
    }

    private static String javaType(String t) {
        return switch (t) {
            case "int", "u64" -> "long";
            case "float" -> "double";
            case "bool" -> "boolean";
            case "void" -> "void";
            case "cell_int", "cell_float", "cell_u64" -> "Cell";
            default -> throw unsupported("type " + t);
        };
    }

    private String emit(String entry) {
        var units = graph.build().units();
        if (!units.keySet().equals(Set.of(entry, STD, CORE))) throw unsupported("counter import graph");
        boolean main = false;
        for (String key : List.of(CORE, STD, entry)) {
            unit = key;
            for (var mod : units.get(key).program().modules()) {
                module = mod;
                for (var decl : mod.declarations()) {
                    // The linker synthesizes Error for throw! in the checked std unit.
                    if (unit.equals(STD) && mod.name().equals("__root__")
                            && decl instanceof Ast.ClassDecl c && c.name().equals("Error")) continue;
                    if (!(decl instanceof Ast.FunctionDecl fn)) throw unsupported("declaration");
                    locals = new HashMap<>();
                    if (key.equals(entry)) {
                        if (main || !mod.name().equals("__root__") || !fn.name().equals("main")
                                || fn.visibility() != Ast.Visibility.PUBLIC || !fn.parameters().isEmpty()
                                || !fn.returnType().name().equals("void") || !fn.genericParameters().isEmpty())
                            throw unsupported("entry point");
                        main = true;
                        line("static void run(ExecutorService workers) throws Exception {");
                    } else {
                        var params = new java.util.StringJoiner(", ");
                        for (var p : fn.parameters()) {
                            String kind = type(p.type());
                            locals.put(p.name(), kind);
                            params.add(javaType(kind) + " " + id(p.name()));
                        }
                        line("static " + javaType(type(fn.returnType())) + " " + id(mod.name()) + "_"
                                + id(fn.name()) + "(" + params + ") {");
                    }
                    block(fn.body());
                    if (!pending.isEmpty()) throw unsupported("unawaited CPU task");
                    line("}");
                }
            }
        }
        if (!main) throw unsupported("missing main");
        return code.append("}\n").toString();
    }

    private void line(String text) { code.append(text).append('\n'); }

    private void block(List<Ast.Stmt> body) {
        var outer = locals;
        locals = new HashMap<>(outer);
        depth++;
        for (var stmt : body) statement(stmt);
        depth--;
        locals = outer;
    }

    private void statement(Ast.Stmt stmt) {
        if (stmt instanceof Ast.BindingStmt b) {
            if (locals.containsKey(b.name())) throw unsupported("shadowing");
            String name = id(b.name());
            if (b.initializer() instanceof Ast.TaskExpr t) {
                if (depth != 1 || task || t.domain() != Ast.ExecutionDomain.CPU || b.kind() != Ast.BindingKind.VAL)
                    throw unsupported("task");
                task = true;
                line("final Future<?> " + name + " = workers.submit(() -> {");
                block(t.body());
                line("});");
                task = false;
                locals.put(b.name(), "future");
                pending.add(b.name());
            } else {
                Value v = expr(b.initializer());
                line((b.kind() == Ast.BindingKind.LET ? "" : "final ") + "var " + name + " = " + v.code + ";");
                locals.put(b.name(), v.type);
            }
        } else if (stmt instanceof Ast.ReturnStmt r) {
            if (!task && !pending.isEmpty()) throw unsupported("return before await");
            line(r.value() == null ? "return;" : "return " + expr(r.value()).code + ";");
        } else if (stmt instanceof Ast.ExprStmt s) {
            if (s.expression() instanceof Ast.AwaitExpr a && !task) {
                if (depth != 1 || !(a.expression() instanceof Ast.NameExpr n) || !pending.remove(n.name()))
                    throw unsupported("await outside a single top-level join");
                line(expr(a.expression()).code + ".get();");
            } else if (s.expression() instanceof Ast.RuntimeCallExpr c && c.operation().equals("throw")
                    && unit.equals(STD) && c.arguments().getFirst() instanceof Ast.NewExpr err) {
                line("throw new IllegalArgumentException(" + expr(err.arguments().getFirst()).code + ");");
            } else {
                line(expr(s.expression()).code + ";");
            }
        } else if (stmt instanceof Ast.IfStmt s) {
            String prefix = "";
            for (var arm : s.branches()) {
                line(prefix + "if (" + expr(arm.condition()).code + ") {");
                block(arm.body());
                line("}");
                prefix = "else ";
            }
            if (!s.elseBody().isEmpty()) {
                line("else {");
                block(s.elseBody());
                line("}");
            }
        } else if (stmt instanceof Ast.ForStmt f) {
            var outer = locals;
            locals = new HashMap<>(outer);
            line("{");
            statement(f.initializer());
            line("while (" + expr(f.condition()).code + ") {");
            block(f.body());
            line(expr(f.update()).code + ";");
            line("}}");
            locals = outer;
        } else throw unsupported("statement " + stmt.getClass().getSimpleName());
    }

    // Keep signed and unsigned words distinct until instruction selection.
    private record Value(String code, String type) { }

    private Value expr(Ast.Expr e) {
        if (e instanceof Ast.NameExpr n && locals.containsKey(n.name()))
            return new Value(id(n.name()), locals.get(n.name()));
        if (e instanceof Ast.LiteralExpr l) {
            return switch (l.value()) {
                case Long n -> new Value(n + "L", "int");
                case Ast.UInt64 n -> new Value(n.bits() + "L", "u64");
                case Double n when Double.isFinite(n) -> new Value(n.toString(), "float");
                case String s -> new Value(StaticJavaAotSupport.quote(s), "string");
                case Boolean b -> new Value(b.toString(), "bool");
                default -> throw unsupported("literal");
            };
        }
        if (e instanceof Ast.AssignExpr a && a.target() instanceof Ast.NameExpr n)
            return new Value(expr(n).code + " = " + expr(a.value()).code, "void");
        if (e instanceof Ast.NewExpr n && unit.equals(STD) && n.type().name().equals("ShardedCounter")) {
            String t = type(n.type());
            String width = n.arguments().isEmpty() ? "" : ", " + expr(n.arguments().getFirst()).code;
            return new Value("new Cell(" + t.equals("cell_float") + width + ")", t);
        }
        if (e instanceof Ast.CallExpr c && c.callee() instanceof Ast.MemberExpr m) return call(m, c.arguments());
        if (e instanceof Ast.UnaryExpr u) {
            Value v = expr(u.operand());
            if (u.operator().equals("!") && v.type.equals("bool")) return new Value("!(" + v.code + ")", "bool");
            if (u.operator().equals("-") && v.type.equals("int"))
                return new Value("Math.negateExact(" + v.code + ")", "int");
            if (u.operator().equals("-") && v.type.equals("float")) return new Value("-(" + v.code + ")", "float");
        }
        if (e instanceof Ast.BinaryExpr b) {
            Value x = expr(b.left()), y = expr(b.right());
            String op = b.operator();
            if (!x.type.equals(y.type()) || x.type.equals("string")) throw unsupported("binary operands");
            if (Set.of("==", "!=", ">", "<", ">=", "<=", "&&", "||").contains(op)) {
                if (x.type.equals("u64"))
                    return new Value("(Long.compareUnsigned(" + x.code + ", " + y.code + ") " + op + " 0)", "bool");
                return new Value("(" + x.code + " " + op + " " + y.code + ")", "bool");
            }
            String method = switch (op) {
                case "+" -> "addExact";
                case "-" -> "subtractExact";
                case "*" -> "multiplyExact";
                default -> throw unsupported("operator " + op);
            };
            if (x.type.equals("int")) return new Value("Math." + method + "(" + x.code + ", " + y.code + ")", "int");
            if (x.type.equals("float")) return new Value("(" + x.code + " " + op + " " + y.code + ")", "float");
        }
        throw unsupported("expression " + e.getClass().getSimpleName());
    }

    private Value call(Ast.MemberExpr m, List<Ast.Expr> arguments) {
        var args = arguments.stream().map(this::expr).toList();
        String params = String.join(", ", args.stream().map(Value::code).toList());
        String op = m.member();
        if (m.receiver() instanceof Ast.MemberExpr receiver && receiver.member().equals("stdout")
                && receiver.receiver() instanceof Ast.NameExpr root && root.name().equals("stdio")
                && !locals.containsKey("stdio") && op.equals("write") && args.size() == 1 && !task) {
            String text = switch (args.getFirst().type) {
                case "u64" -> "Long.toUnsignedString(" + params + ")";
                case "int", "bool", "float", "string" -> params;
                default -> throw unsupported("output type");
            };
            return new Value("System.out.print(" + text + ")", "void");
        }
        if (!(m.receiver() instanceof Ast.NameExpr n)) throw unsupported("call receiver");
        if (!locals.containsKey(n.name())) {
            if (n.name().equals("Integer") && op.equals("div_trunc") && args.size() == 2)
                return new Value("Math.divideExact(" + params + ")", "int");
            var target = StaticJavaAotSupport.importedModule(graph, unit, module, n.name());
            if (target == null) throw unsupported("module " + n.name());
            for (var d : target.module().declarations()) {
                if (!(d instanceof Ast.FunctionDecl fn) || !fn.name().equals(op)
                        || fn.parameters().size() != args.size()) continue;
                for (int i = 0; i < args.size(); ++i) {
                    if (!args.get(i).type.equals(type(fn.parameters().get(i).type()))) throw unsupported("argument");
                }
                if (target.unit().equals(STD) && op.startsWith("new_")
                        && arguments.getFirst() instanceof Ast.LiteralExpr lit && lit.value() instanceof Long w
                        && (w < 1 || w > CounterStorage.MAX_PARALLELISM))
                    throw new IllegalArgumentException("invalid counter parallelism");
                return new Value(id(target.module().name()) + "_" + id(op) + "(" + params + ")", type(fn.returnType()));
            }
            throw unsupported("module function " + op);
        }
        Value receiver = expr(n);
        String obj = receiver.code;
        if (receiver.type.equals("u64") && op.equals("wrapping_add") && args.size() == 1
                && args.getFirst().type.equals("u64")) return new Value("(" + obj + " + " + params + ")", "u64");
        if (!receiver.type.startsWith("cell_")) throw unsupported("counter receiver");
        String number = receiver.type.substring(5);
        boolean fp = number.equals("float");
        if (op.equals("retained_shards") && args.isEmpty()) return new Value("((long)" + obj + ".retainedShards())", "int");
        if (args.size() != 1 || !args.getFirst().type.equals(op.equals("add") ? number : "int"))
            throw unsupported("counter argument");
        return switch (op) {
            case "load_cell", "load_shard" -> new Value(obj + ".loadShard(" + params + ")."
                    + (fp ? "doubleValue()" : "longValue()"), number);
            case "add" -> new Value(obj + (fp ? ".addDouble(" : ".addLong(") + params + ")", "void");
            case "set_parallelism" -> new Value(obj + ".setParallelism(" + params + ")", "void");
            default -> throw unsupported("counter operation " + op);
        };
    }
}
