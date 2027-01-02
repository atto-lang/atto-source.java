package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.ast.SealedActorState;
import dev.oreslang.ast.CallableSelector;
import dev.oreslang.imports.ImportRules;
import dev.oreslang.stdlib.CoreLibrarySources;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.SealedScalarState;

import javax.lang.model.SourceVersion;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Closed nominal/classfile lowering of production-checked source.
 * Fixed nominal layouts, direct call identities, move slots and lexical
 * array borrows become ordinary Java code at build time. Unsupported reachable
 * expressions or effects fail before classfile publication. The generated
 * class needs no Atto parser, expression dispatcher or runtime compiler.
 */
public final class StaticNominalAotCompiler {
    private static final String GENERATED_PACKAGE = "dev.oreslang.generated";
    /** Failures are guest errors, which generated catch blocks see. */
    private static final String ARITHMETIC = "dev.oreslang.runtime.GuestIntegerArithmetic.";
    /** Operators that always evaluate both sides, from left to right. */
    private static final Set<String> STRICT = Set.of("+", "-", "*", "%", "^^", "eq", "neq", "<", "<=", ">", ">=");
    private static final String CLEANUP = "dev.oreslang.runtime.GuestFinally.";
    private static final int MAX_CALLABLES = 128, MAX_CLASSES = 64, MAX_DEPTH = 64, MAX_STATEMENTS = 4096;

    public record ScalarAccessor(String javaName, String kind) { }
    public record NominalAbi(String unit, String module, String name, String javaType,
                             Map<String, ScalarAccessor> accessors) {
        public NominalAbi { accessors = Map.copyOf(accessors); }
    }
    public record Generated(String binaryName, String javaSource, String entrySourceDigest,
                            Map<String, String> sourceDigests, int callableCount, int nominalCount,
                            Map<String, String> returnMethods, String returnKind,
                            List<String> parameterKinds, NominalAbi nominalAbi) {
        public Generated {
            sourceDigests = Map.copyOf(sourceDigests);
            returnMethods = Map.copyOf(returnMethods);
            parameterKinds = List.copyOf(parameterKinds);
        }
    }

    public static Generated generate(Path entry, String callable, Map<String, String> environment) throws IOException {
        String id = entry.toAbsolutePath().normalize().toString().replace('\\', '/');
        var graph = LinkedProgramRunner.validateStaticSourceGraph(entry, environment);
        return new StaticNominalAotCompiler(graph).generate(id, callable);
    }

    static Generated generateLinked(LinkedProgramRunner.StaticSourceGraph graph, String unit, String callable) {
        return new StaticNominalAotCompiler(graph).generate(unit, callable);
    }

    static boolean matchesNominal(LinkedProgramRunner.StaticSourceGraph graph, String unit, Ast.ModuleDecl module,
                                  Ast.TypeRef sourceType, NominalAbi abi) {
        Type type = new StaticNominalAotCompiler(graph).type(new Module(unit, module), sourceType);
        return type.kind == Kind.NOMINAL && type.nominal.module.unit.equals(abi.unit)
                && type.nominal.module.ast.name().equals(abi.module) && type.nominal.ast.name().equals(abi.name);
    }

    public static Generated compile(Path entry, String callable, Map<String, String> environment, Path output) throws IOException {
        Generated generated = generate(entry, callable, environment);
        StaticJavaAotSupport.compile(generated.binaryName(), generated.javaSource(), output);
        return generated;
    }

    /** Build a guest entrypoint with no interpreter or source input at execution. */
    public static Generated compileExecutable(
            Path entry, Map<String, String> environment, Path output) throws IOException {
        Generated generated = generate(entry, "main", environment);
        requireExecutable(generated);
        StaticJavaAotSupport.compile(generated.binaryName(), generated.javaSource(), output);
        return generated;
    }

    private static void requireExecutable(Generated generated) {
        if (!generated.returnKind().equals("INT") || !generated.parameterKinds().isEmpty()) {
            throw unsupported("executable entry must return int and accept no arguments");
        }
    }

    /**
     * The same executable with one compiled counter per coverage site, and its
     * atto-coverage map. {@code unit} is the logical source path in the keys.
     *
     * <p>Every build is checked twice: each site of each compiled function has
     * exactly one probe, and removing the probes gives the ordinary code.
     */
    public static Generated compileExecutableWithCoverage(Path entry, Map<String, String> environment,
                                                          String unit, Path output, Path map) throws IOException {
        if (Files.exists(map, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("ATTO_STATIC_AOT: coverage map already exists");
        String id = entry.toAbsolutePath().normalize().toString().replace('\\', '/');
        var graph = LinkedProgramRunner.validateStaticSourceGraph(entry, environment);
        var ordinary = new StaticNominalAotCompiler(graph);
        requireExecutable(ordinary.generate(id, "main"));
        var source = graph.build().units().get(id);
        var covered = new StaticNominalAotCompiler(graph);
        covered.probes = AttoCoverageV1.plan(source.program(), unit, source.sourceText()).aotProbes();
        covered.coverageBuild = covered.probes.buildDigest();
        Generated generated = covered.generate(id, "main");
        covered.probes.requireComplete();
        if (!withoutProbes(covered.methods).equals(withoutProbes(ordinary.methods)))
            throw AttoCoverageV1.inventory("probes changed the compiled program");
        StaticJavaAotSupport.compile(generated.binaryName(), generated.javaSource(), output);
        Files.writeString(map, covered.probes.map(output), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        return generated;
    }

    private static final Pattern PROBE = Pattern.compile("(?m)^ *(?:else )?\\$cover\\(\\d+\\);\\n|\\$cover\\(\\d+\\), ");
    private static String withoutProbes(CharSequence java) { return PROBE.matcher(java).replaceAll(""); }

    record Module(String unit, Ast.ModuleDecl ast) { }
    private record ClassId(Module module, Ast.ClassDecl ast) { }
    private record Callable(Module module, ClassId owner, Ast.FunctionDecl function,
                            Ast.MethodDecl method, Ast.ConstructorDecl constructor) {
        /** With each parameter that the body gives away marked as consuming: its caller hands it over, as the ownership check has proved. */
        List<Ast.Param> parameters() {
            List<Ast.Param> written = function != null ? function.parameters()
                    : method != null ? method.parameters() : constructor.parameters();
            return written.stream().map(p -> p.consuming() || p.mutable() || p.type() == null || p.type().isBorrow() || !dev.oreslang.types.OwnershipChecker.givesAway(body(), p) ? p
                    : new Ast.Param(p.type(), p.name(), p.structural(), p.mutable(), true, p.receives())).toList();
        }
        boolean instance() { return method != null && !method.isStatic(); }
        String name() {
            return function != null ? function.name() : method != null ? method.name() : "constructor";
        }
        List<Ast.Stmt> body() {
            if (function != null) return function.body();
            if (method != null) return method.body();
            return constructor.body();
        }
    }
    enum Kind { TEXT, INT, BOOL, VOID, NOMINAL, ARRAY, OPTION, RESULT, SHARED, SERVER, HANDLER, EXCHANGE, FUTURE, ERROR, INTERFACE,
        /** An ActorRef, the mail of a receive, and {@code self} in an actor's own methods. */
        ACTOR, MAIL, ACTOR_SELF, OUTPUT_STREAM, OUTPUT_STEP, OUTPUT,
        /** A fresh child returned to an immediately awaiting caller. */
        TASK }
    record Type(Kind kind, ClassId nominal, Type element, Type error, InterfaceId contract) {
        Type(Kind kind, ClassId nominal, Type element) { this(kind, nominal, element, null, null); }
        Type(Kind kind, ClassId nominal, Type element, Type error) { this(kind, nominal, element, error, null); }
        boolean reference() {
            return kind == Kind.NOMINAL || kind == Kind.ARRAY || kind == Kind.INTERFACE
                    || kind == Kind.SERVER || kind == Kind.HANDLER || kind == Kind.EXCHANGE || kind == Kind.FUTURE || kind == Kind.TASK
                    || kind == Kind.OPTION && element.reference()
                    || kind == Kind.RESULT && (element.reference() || error.reference());
        }
    }
    static final Type TEXT = new Type(Kind.TEXT, null, null);
    static final Type INT = new Type(Kind.INT, null, null);
    static final Type BOOL = new Type(Kind.BOOL, null, null);
    static final Type VOID = new Type(Kind.VOID, null, null);
    private static Type nominal(ClassId id) { return new Type(Kind.NOMINAL, id, null); }
    private static Type array(Type element) { return new Type(Kind.ARRAY, null, element); }
    private static Type option(Type element) { return new Type(Kind.OPTION, null, element); }
    private static Type result(Type value, Type error) { return new Type(Kind.RESULT, null, value, error); }
    private static Type shared(Type element) { return new Type(Kind.SHARED, null, element); }
    static final Type SERVER = new Type(Kind.SERVER, null, null);
    static final Type HANDLER = new Type(Kind.HANDLER, null, null);
    static final Type EXCHANGE = new Type(Kind.EXCHANGE, null, null);
    static final Type ERROR = new Type(Kind.ERROR, null, null);
    static Type actor(Type message) { return new Type(Kind.ACTOR, null, message); }
    static Type mail(Type message) { return new Type(Kind.MAIL, null, message); }
    static Type future(Type payload) { return new Type(Kind.FUTURE, null, payload); }
    private record InterfaceId(Module module, Ast.InterfaceDecl ast) { }
    private static Type contract(InterfaceId id) { return new Type(Kind.INTERFACE, null, null, null, id); }
    enum ValueMode { COPY, BORROW, MUT_BORROW, OWNER }
    record Value(Type type, String code, ValueMode mode) { }
    record Local(Type type, String code, boolean slot, boolean writable, boolean rebind) {
        String read() { return slot ? code + ".get()" : code; }
    }
    private record Field(Ast.FieldDecl source, Type type, String name) { }

    private static final class Layout {
        final String name;
        final Map<String, Field> fields = new LinkedHashMap<>();
        final StringBuilder publicMethods = new StringBuilder();
        final List<InterfaceId> contracts = new ArrayList<>();
        boolean interfaceMethodsPrepared;
        boolean complete;
        Layout(String name) { this.name = name; }
    }
    private record Code(String name, Type result, List<Type> params, ValueMode resultMode) { }
    private record InterfaceSlot(String symbol, Ast.InterfaceFunctionDecl source, List<Type> params, Type result) { }
    private static final class InterfaceLayout {
        final String name;
        // The inherited slots retain their declaring interface's generated symbols.
        final List<InterfaceId> ancestors = new ArrayList<>();
        final Map<String, InterfaceSlot> methods = new LinkedHashMap<>();
        boolean resolvingParents = true;
        InterfaceLayout(String name) { this.name = name; }
    }

    @FunctionalInterface
    interface ActorDemand { String register(Module caller, String name); }

    /** An actor class that a compiled program starts: its name in the host, its messages and its start values. */
    record Spawned(String key, Type message, List<Type> arguments) { }
    /** Present in a program with ordinary actors, and in each of its actors. */
    @FunctionalInterface
    interface SpawnDemand { Spawned register(Module caller, String name); }

    private final LinkedProgramRunner.StaticSourceGraph graph;
    private SpawnDemand spawns;
    /** What the compiled code sends to actors. */
    private final Set<Type> sent = new java.util.LinkedHashSet<>();
    /** The actors that the compiled code spawns, not those that it only has references to. */
    private final Set<String> started = new java.util.TreeSet<>();
    private final ActorDemand actorDemand;
    private final Ast.FunctionDecl rootEntry;
    private final Map<ClassId, Layout> classes = new LinkedHashMap<>();
    private final Map<InterfaceId, InterfaceLayout> interfaces = new LinkedHashMap<>();
    private final Map<Callable, Code> callables = new LinkedHashMap<>();
    private final Set<Callable> active = new HashSet<>();
    private final StringBuilder methods = new StringBuilder();
    private final Map<String, String> digests = new LinkedHashMap<>();
    private int statements;
    /** Null in an ordinary build, which then contains no trace of coverage. */
    private AttoCoverageV1.AotProbes probes;
    private String coverageBuild;

    private StaticNominalAotCompiler(LinkedProgramRunner.StaticSourceGraph graph) {
        this(graph, null, null);
    }

    private StaticNominalAotCompiler(LinkedProgramRunner.StaticSourceGraph graph,
                                     ActorDemand actorDemand, Ast.FunctionDecl rootEntry) {
        this.graph = graph;
        this.actorDemand = actorDemand;
        this.rootEntry = rootEntry;
    }

    /** One exact checked nominal compilation world shared by a generated root
     * and all source synchronous helpers it reaches. */
    static final class RootLink {
        private final StaticNominalAotCompiler compiler;
        private final Callable entry;

        RootLink(LinkedProgramRunner.StaticSourceGraph graph, Module module, Ast.FunctionDecl main, ActorDemand actors) {
            compiler = new StaticNominalAotCompiler(graph, Objects.requireNonNull(actors), main);
            entry = new Callable(module, null, main, null, null);
        }

        Type type(Ast.TypeRef ref) { return compiler.type(entry.module, ref); }
        String javaType(Type type) { return compiler.javaType(type); }

        Value expression(Ast.Expr expr, Map<String, Local> locals, Type expected) {
            Frame frame = compiler.new Frame(entry, new Code("root", VOID, List.of(), ValueMode.COPY));
            frame.locals.putAll(locals);
            return frame.expression(expr, false, 0, expected);
        }

        String members() { return VALUE_SUPPORT + compiler.renderLayouts() + compiler.methods; }
    }

    private static final String VALUE_SUPPORT = """
                    /** Hides a constant loop condition, so that Java does not reject the code after the loop. */
                    private static boolean holds(boolean condition) { return condition; }
                    /** A local that owns its value and moves it exactly once, or borrows it with `a <- b`. */
                    private static final class Slot<T> {
                        private T value;
                        private boolean lent;
                        Slot(T value) { this.value = Objects.requireNonNull(value); }
                        T get() {
                            if (value == null) throw new IllegalStateException("moved source owner");
                            return value;
                        }
                        static <T> Slot<T> lent(T value) { Slot<T> slot = new Slot<>(value); slot.lent = true; return slot; }
                        /** The value, to write through it. */
                        T own() {
                            if (lent) throw new IllegalStateException("write or move through a loan");
                            return get();
                        }
                        T take() { T result = own(); value = null; return result; }
                        void set(T replacement) { value = Objects.requireNonNull(replacement); lent = false; }
                        void lend(T loan) { value = Objects.requireNonNull(loan); lent = true; }
                    }
                    private static final class Maybe<T> {
                        private final boolean present;
                        private final T value;
                        private Maybe(boolean present, T value) { this.present = present; this.value = value; }
                        static <T> Maybe<T> none() { return new Maybe<>(false, null); }
                        static <T> Maybe<T> some(T value) { return new Maybe<>(true, Objects.requireNonNull(value)); }
                        boolean isSome() { return present; }
                        boolean isNone() { return !present; }
                        T unwrap() {
                            if (!present) throw dev.oreslang.runtime.GuestOrdinaryThrow.signal(
                                    dev.oreslang.runtime.GuestErrorValue.optionUnwrap());
                            return value;
                        }
                    }
                    private static final class Outcome<T, E> {
                        private final boolean success;
                        private final T value;
                        private final E error;
                        private Outcome(boolean success, T value, E error) {
                            this.success = success; this.value = value; this.error = error;
                        }
                        static <T, E> Outcome<T, E> ok(T value) {
                            return new Outcome<>(true, Objects.requireNonNull(value), null);
                        }
                        static Outcome<Object, dev.oreslang.runtime.GuestErrorValue> settled(dev.oreslang.runtime.GuestErrorValue refused) {
                            return refused == null ? ok(Boolean.TRUE) : err(refused);
                        }
                        static <T, E> Outcome<T, E> err(E error) {
                            return new Outcome<>(false, null, Objects.requireNonNull(error));
                        }
                        boolean isOk() { return success; }
                        boolean isErr() { return !success; }
                        T unwrap() {
                            if (!success) throw dev.oreslang.runtime.GuestOrdinaryThrow.signal(
                                    dev.oreslang.runtime.GuestErrorValue.resultUnwrap(error));
                            return value;
                        }
                    }
                    private static final class SharedRef<T> {
                        private final T frozen;
                        SharedRef(T frozen) { this.frozen = Objects.requireNonNull(frozen); }
                    }
                    private static <T> Maybe<T> pop(List<T> values) {
                        return values.isEmpty() ? Maybe.none() : Maybe.some(values.remove(values.size() - 1));
                    }
                    private static String replaceLiteral(String text, String target, String replacement) {
                        if (target.isEmpty()) throw new IllegalArgumentException("string.replace_literal needle must not be empty");
                        return text.replace(target, replacement);
                    }
                """;

    /** The synchronous code of one actor, or of {@code main} in a program that starts actors. */
    static final class ActorLink {
        private final StaticNominalAotCompiler compiler;
        private final Module module;
        private final ClassId actor;

        ActorLink(LinkedProgramRunner.StaticSourceGraph graph, Module module, Ast.ClassDecl actor, SpawnDemand spawns) {
            compiler = new StaticNominalAotCompiler(graph);
            compiler.spawns = Objects.requireNonNull(spawns);
            this.module = module;
            this.actor = actor == null ? null : new ClassId(module, actor);
        }

        /** The types of all messages that the code compiled so far can send. */
        Set<Type> sent() { return compiler.sent; }

        /** The actors that the code compiled so far can start. */
        Set<String> started() { return compiler.started; }

        Type type(Ast.TypeRef ref) { return compiler.type(module, ref); }

        /** Compiles the function and gives the Java call of it, or a frame if it can wait. */
        String call(Ast.FunctionDecl function) {
            Callable callable = new Callable(module, null, function, null, null);
            if (function.suspends()) return compiler.frameCode(compiler.lowerWaiting(callable), "");
            return compiler.callCode(compiler.lower(callable), true, "");
        }

        /** Compiles a method of the actor and gives the Java call of it. */
        String call(Ast.MethodDecl method, String... arguments) {
            StringJoiner all = new StringJoiner(", ");
            if (!method.isStatic()) all.add("state");
            for (String argument : arguments) all.add(argument);
            Callable callable = new Callable(module, actor, null, method, null);
            if (method.suspends()) return compiler.frameCode(compiler.lowerWaiting(callable), all.toString());
            return compiler.callCode(compiler.lower(callable), true, all.toString());
        }

        String members() {
            return VALUE_SUPPORT + """
                    private static Maybe<ActorRuntime.ActorOutput<Object>> outputValue(
                            GeneratorRuntime.Step<ActorRuntime.ActorOutput<Object>> step) {
                        return step.done() ? Maybe.none() : Maybe.some(step.value());
                    }
                    """ + compiler.renderLayouts() + compiler.methods;
        }
    }

    /** What compiled code reaches its program through, or null if it has no need to. */
    private String hostType() {
        return spawns != null ? "CompiledActorGuest" : actorDemand != null ? "CompiledHttpGuest" : null;
    }

    private static boolean ownsState(ClassId klass) { return klass != null && klass.ast.actorKind() != Ast.ActorKind.NONE; }
    private static Type selfType(ClassId klass) { return ownsState(klass) ? new Type(Kind.ACTOR_SELF, klass, null) : nominal(klass); }

    private Generated generate(String id, String entry) {
        var unit = graph.build().units().get(id);
        if (unit == null) throw unsupported("missing checked entry unit");
        String moduleName = entry.contains(".") ? entry.substring(0, entry.lastIndexOf('.')) : null;
        String functionName = entry.substring(entry.lastIndexOf('.') + 1);
        List<Callable> candidates = new ArrayList<>();
        for (Ast.ModuleDecl module : unit.program().modules()) {
            if (moduleName != null && !module.name().equals(moduleName)) continue;
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.FunctionDecl f && f.name().equals(functionName)
                        && f.visibility() == Ast.Visibility.PUBLIC)
                    candidates.add(new Callable(new Module(id, module), null, f, null, null));
            }
        }
        if (candidates.size() != 1) throw unsupported("missing or ambiguous public entry");
        Callable target = candidates.getFirst();
        if (target.parameters().stream().anyMatch(p -> p.consuming() || p.mutable()))
            throw unsupported("entry requires an explicit host ownership bridge");
        boolean scheduled = target.function.suspends() && functionName.equals("main")
                && target.parameters().isEmpty() && probes == null && hostType() == null;
        if (scheduled) {
            spawns = (caller, name) -> { throw unsupported("actor creation requires an actor program"); };
        }
        Code code = scheduled ? lowerWaiting(target) : lower(target);
        if (scheduled && code.result != INT) throw unsupported("suspending entry must return int");
        // This first public native link surface accepts scalar supplied inputs.
        // Nominal returns may expose source-defined read methods to static callers.
        if (code.params.stream().anyMatch(type -> !scalar(type)))
            throw unsupported("entry argument requires a linked value bridge");
        if (code.resultMode == ValueMode.BORROW) throw unsupported("borrowed entry result requires a linked lifetime");
        Map<String, ScalarAccessor> accessors = new LinkedHashMap<>();
        if (code.result.kind == Kind.NOMINAL) exportResultMethods(code.result.nominal, accessors);
        String layouts = renderLayouts();
        StringJoiner parameters = new StringJoiner(", "), arguments = new StringJoiner(", ");
        for (int i = 0; i < code.params.size(); i++) {
            parameters.add(javaType(code.params.get(i)) + " argument" + i);
            arguments.add("argument" + i);
        }
        String wrapper;
        if (scheduled) {
            wrapper = """
                        public static long run() throws Exception {
                            return CompiledActorGuest.runScalar(host -> %s);
                        }
                    """.formatted(frameCode(code, ""));
        } else {
            String call = callCode(code, true, arguments.toString());
            wrapper = "    public static " + javaType(code.result) + " run(" + parameters + ") {\n"
                    + "        " + (code.result == VOID ? "" : "return ") + call + ";\n    }\n";
        }
        if (probes != null) {
            wrapper += "    private static final dev.oreslang.runtime.AttoCoverageCountersV1 COVERAGE =\n"
                    + "            new dev.oreslang.runtime.AttoCoverageCountersV1(" + probes.size() + ", \"" + coverageBuild + "\");\n"
                    + "    private static void $cover(int site) { COVERAGE.hit(site); }\n"
                    + "    /** Arguments: MAP.json RUN.json TEST_ID. */\n"
                    + "    public static int runCovered(String[] args) throws java.io.IOException {\n"
                    + "        return COVERAGE.run(args, () -> run());\n    }\n"
                    + "    public static void main(String[] args) throws java.io.IOException {\n"
                    + "        System.exit(runCovered(args));\n    }\n";
        } else if (functionName.equals("main") && code.params.isEmpty() && code.result == INT) {
            wrapper += "    public static void main(String[] args)" + (scheduled ? " throws Exception" : "") + " {\n"
                    + "        if (args.length != 0) throw new IllegalArgumentException(\"guest arguments unsupported\");\n"
                    + "        System.exit(Math.toIntExact(run()));\n    }\n";
        }
        String template = """
                package %s;
                import java.util.ArrayList;
                import java.util.List;
                import java.util.Objects;
                """ + (scheduled ? "import dev.oreslang.runtime.*;\n" : "import dev.oreslang.runtime.LogicalStackQuota;\n") + """
                public final class %s {
                    private %s() { }
                %s                %s%s%s
                }
                """;
        var checkedDigests = graph.build().units().values().stream().map(IncrementalCompiler.CompiledUnit::sourceDigest).sorted().toList();
        String identity = NamespaceArtifactIdentity.sourceDigest(entry + checkedDigests + template + layouts + methods + wrapper);
        String name = "Nominal_" + identity;
        String source = template.formatted(GENERATED_PACKAGE, name, name, VALUE_SUPPORT, layouts, methods, wrapper);
        String binaryName = GENERATED_PACKAGE + "." + name;
        Map<String, String> exports = new LinkedHashMap<>();
        accessors.forEach((key, accessor) -> exports.put(key, accessor.javaName));
        NominalAbi abi = null;
        if (code.result.kind == Kind.NOMINAL) {
            ClassId klass = code.result.nominal;
            abi = new NominalAbi(klass.module.unit, klass.module.ast.name(), klass.ast.name(),
                    binaryName + "." + layout(klass).name, accessors);
        }
        return new Generated(binaryName, source, unit.sourceDigest(), digests, callables.size(), classes.size(),
                exports, code.result.kind.name(), code.params.stream().map(t -> t.kind.name()).toList(), abi);
    }

    private String renderLayouts() {
        prepareInterfaceMethods();
        StringBuilder layouts = new StringBuilder();
        interfaces.forEach((id, layout) -> {
            layouts.append("    private interface ").append(layout.name);
            if (!layout.ancestors.isEmpty())
                layouts.append(" extends ").append(String.join(", ", layout.ancestors.stream()
                        .map(parent -> interfaceLayout(parent).name).toList()));
            layouts.append(" {\n");
            for (InterfaceSlot slot : layout.methods.values()) {
                StringJoiner params = new StringJoiner(", ");
                if (hostType() != null) params.add(hostType() + " host");
                for (int index = 0; index < slot.params.size(); index++)
                    params.add(javaType(slot.params.get(index)) + " argument" + index);
                layouts.append("        ").append(javaType(slot.result)).append(' ').append(slot.symbol)
                        .append('(').append(params).append(");\n");
            }
            layouts.append("    }\n");
        });
        classes.forEach((klass, layout) -> {
            layouts.append("    public static final class ").append(layout.name);
            if (!layout.contracts.isEmpty())
                layouts.append(" implements ").append(String.join(", ", layout.contracts.stream()
                        .map(contract -> interfaceLayout(contract).name).toList()));
            layouts.append(" {\n")
                    .append("        private ").append(layout.name).append("() { }\n");
            for (Field field : layout.fields.values()) {
                layouts.append("        private ").append(javaType(field.type)).append(' ')
                        .append(field.name);
                if (field.source.initializer() != null)
                    layouts.append(" = ").append(fieldInitializer(klass.module, field));
                layouts.append(";\n");
            }
            if (klass.ast.constructor() == null) {
                List<Field> positional = layout.fields.values().stream()
                        .filter(field -> field.source.initializer() == null).toList();
                if (!positional.isEmpty()) {
                    StringJoiner formals = new StringJoiner(", ");
                    for (Field field : positional) formals.add(javaType(field.type) + " " + field.name);
                    layouts.append("        private ").append(layout.name).append('(').append(formals).append(") {\n");
                    for (Field field : positional) layouts.append("            this.").append(field.name)
                            .append(" = ").append(field.name).append(";\n");
                    layouts.append("        }\n");
                }
            }
            layouts.append(layout.publicMethods).append("    }\n");
        });
        return layouts.toString();
    }

    private void exportResultMethods(ClassId klass, Map<String, ScalarAccessor> exports) {
        Layout layout = layout(klass);
        for (Ast.MethodDecl method : klass.ast.methods()) {
            // Expose parameterless scalar read members of a returned owner.
            // All other calls remain statically bound inside the guest graph.
            if (method.visibility() != Ast.Visibility.PUBLIC || method.isStatic() || !method.parameters().isEmpty()
                    || mutableSelf(method)) continue;
            Type result = type(klass.module, method.returnType());
            if (!scalar(result)) continue;
            Code code = lower(new Callable(klass.module, klass, null, method, null));
            String methodName = SourceVersion.isIdentifier(method.name()) && !SourceVersion.isKeyword(method.name())
                    ? "atto$" + method.name() : "access$" + code.name;
            if (exports.putIfAbsent(method.name(), new ScalarAccessor(methodName, result.kind.name())) != null) throw unsupported("ambiguous exported method");
            layout.publicMethods.append("        public ").append(javaType(result)).append(' ').append(methodName)
                    .append("() { return ").append(callCode(code, true, "this")).append("; }\n");
        }
    }

    private Layout layout(ClassId klass) {
        Layout existing = classes.get(klass);
        if (existing != null) return existing;
        Ast.ClassDecl c = klass.ast;
        if (classes.size() >= MAX_CLASSES || c.actorKind() != Ast.ActorKind.NONE || c.isAbstract()
                || !c.genericParameters().isEmpty() || !c.parents().isEmpty()
                || !c.sealedStateFields().isEmpty() || !c.annotations().isEmpty())
            throw unsupported("unsupported nominal layout " + c.name());
        Layout layout = new Layout("N" + classes.size());
        classes.put(klass, layout);
        demandModule(klass.module);
        for (Ast.TypeRef implemented : c.interfaces()) {
            Type type = type(klass.module, implemented);
            if (type.kind != Kind.INTERFACE) throw unsupported("unsupported nominal conformance");
            if (!layout.contracts.contains(type.contract)) layout.contracts.add(type.contract);
            for (InterfaceId parent : interfaceLayout(type.contract).ancestors)
                if (!layout.contracts.contains(parent)) layout.contracts.add(parent);
        }
        for (Ast.FieldDecl field : c.fields()) {
            if (!field.annotations().isEmpty()) throw unsupported("annotated nominal field");
            Type type = type(klass.module, field.type());
            Field lowered = new Field(field, type, "f" + layout.fields.size());
            if (type == VOID || layout.fields.putIfAbsent(field.name(), lowered) != null)
                throw unsupported("invalid nominal field");
            if (field.initializer() != null) fieldInitializer(klass.module, lowered);
        }
        layout.complete = true;
        return layout;
    }

    private String fieldInitializer(Module module, Field field) {
        if (field.source.initializer() instanceof Ast.NewExpr fresh && fresh.arguments().isEmpty()
                && type(module, fresh.type()).equals(field.type)) {
            if (field.type.kind == Kind.ARRAY) return "new ArrayList<>()";
            if (field.type.kind == Kind.NOMINAL && field.type.nominal.ast.constructor() == null) {
                Layout layout = layout(field.type.nominal);
                // Otherwise making one object would make another one of the same class, without end.
                if (!layout.complete) throw unsupported("field initializer makes its own class");
                if (layout.fields.values().stream().anyMatch(part -> part.source.initializer() == null))
                    throw unsupported("positional constructor arity");
                return "new " + layout.name + "()";
            }
        }
        if (field.type == INT && field.source.initializer() instanceof Ast.UnaryExpr negative
                && negative.operator().equals("-") && negative.operand() instanceof Ast.LiteralExpr literal
                && literal.value() instanceof Long n && n >= 0) return "-" + n + "L";
        if (field.source.initializer() instanceof Ast.LiteralExpr literal) {
            Object value = literal.value();
            if (field.type == INT && value instanceof Long n) return n + "L";
            if (field.type == BOOL && value instanceof Boolean b) return b.toString();
            if (field.type == TEXT && value instanceof String text) return StaticJavaAotSupport.quote(text);
        }
        throw unsupported("nonliteral field initializer requires lowering");
    }

    private void demandModule(Module module) {
        if (!module.ast.annotations().isEmpty() || !module.ast.contracts().isEmpty())
            throw unsupported("annotated or contractual module requires lowering");
        digests.put(module.unit, graph.build().units().get(module.unit).sourceDigest());
    }

    private Module importedModule(Module caller, String alias) {
        var target = StaticJavaAotSupport.importedModule(graph, caller.unit, caller.ast, alias);
        return target == null ? null : new Module(target.unit(), target.module());
    }

    private ClassId classByName(Module module, String name, boolean external) {
        List<ClassId> found = module.ast.declarations().stream()
                .filter(d -> d instanceof Ast.ClassDecl c && c.name().equals(name)
                        && (!external || c.visibility() == Ast.Visibility.PUBLIC))
                .map(d -> new ClassId(module, (Ast.ClassDecl)d)).toList();
        if (found.size() > 1) throw unsupported("ambiguous nominal " + name);
        return found.isEmpty() ? null : found.getFirst();
    }

    private ClassId namedType(Module module, String name) {
        if (name.contains(".")) {
            int dot = name.indexOf('.');
            Module imported = importedModule(module, name.substring(0, dot));
            return imported == null ? null : classByName(imported, name.substring(dot + 1), true);
        }
        return classByName(module, name, false);
    }

    private InterfaceId namedInterface(Module module, String name) {
        Module owner = module;
        String simple = name;
        boolean external = name.contains(".");
        if (external) {
            int dot = name.indexOf('.');
            owner = importedModule(module, name.substring(0, dot));
            if (owner == null) return null;
            simple = name.substring(dot + 1);
        }
        for (Ast.Decl decl : owner.ast.declarations()) {
            if (decl instanceof Ast.InterfaceDecl iface && iface.name().equals(simple)
                    && (!external || iface.visibility() == Ast.Visibility.PUBLIC))
                return new InterfaceId(owner, iface);
        }
        return null;
    }

    private InterfaceLayout interfaceLayout(InterfaceId id) {
        InterfaceLayout prior = interfaces.get(id);
        if (prior != null) return prior;
        Ast.InterfaceDecl iface = id.ast;
        if (iface.declarationKind() != Ast.InterfaceKind.INTERFACE || !iface.genericParameters().isEmpty()
                || interfaces.size() >= MAX_CLASSES)
            throw unsupported("unsupported nominal interface " + iface.name());
        InterfaceLayout layout = new InterfaceLayout("I" + interfaces.size());
        interfaces.put(id, layout);
        demandModule(id.module);
        for (Ast.TypeRef parent : iface.parents()) {
            Type base = type(id.module, parent);
            if (base.kind != Kind.INTERFACE) throw unsupported("expected an interface parent");
            InterfaceLayout inherited = interfaceLayout(base.contract);
            if (inherited.resolvingParents) throw unsupported("cyclic interface inheritance");
            if (!layout.ancestors.contains(base.contract)) layout.ancestors.add(base.contract);
            for (InterfaceId ancestor : inherited.ancestors)
                if (!layout.ancestors.contains(ancestor)) layout.ancestors.add(ancestor);
        }
        layout.resolvingParents = false;
        for (Ast.InterfaceMember member : iface.members()) {
            if (!(member instanceof Ast.InterfaceFunctionDecl method) || method.structural() || method.suspends()
                    || !method.genericParameters().isEmpty() || !method.effects().isEmpty())
                throw unsupported("unsupported interface member");
            List<Type> params = method.parameters().stream().map(param -> parameterType(id.module, param)).toList();
            if (method.returnType().isBorrow() || method.parameters().stream().anyMatch(Ast.Param::structural))
                throw unsupported("unsupported interface borrow result or structural parameter");
            Type result = type(id.module, method.returnType());
            String key = method.name() + "/" + params.size();
            if (layout.methods.putIfAbsent(key, new InterfaceSlot("member" + layout.name + "_" + layout.methods.size(),
                    method, params, result)) != null) throw unsupported("ambiguous interface method");
        }
        return layout;
    }

    private InterfaceSlot interfaceMethod(InterfaceId id, String key) {
        InterfaceLayout layout = interfaceLayout(id);
        InterfaceSlot declared = layout.methods.get(key);
        if (declared != null) return declared;
        for (InterfaceId parent : layout.ancestors) {
            InterfaceSlot inherited = interfaceLayout(parent).methods.get(key);
            if (inherited != null) return inherited;
        }
        throw unsupported("unknown checked interface method");
    }

    private void prepareInterfaceMethods() {
        // Lowering an implementation may demand another nominal class. Work
        // through the complete discovered layout set before rendering it.
        while (true) {
            Map.Entry<ClassId, Layout> next = classes.entrySet().stream()
                    .filter(entry -> !entry.getValue().interfaceMethodsPrepared).findFirst().orElse(null);
            if (next == null) return;
            ClassId klass = next.getKey(); Layout layout = next.getValue();
            layout.interfaceMethodsPrepared = true;
            for (InterfaceId id : layout.contracts) for (InterfaceSlot slot : interfaceLayout(id).methods.values()) {
                List<Ast.MethodDecl> candidates = klass.ast.methods().stream()
                        .filter(method -> method.name().equals(slot.source.name()) && !method.isStatic()
                                && method.parameters().size() == slot.params.size()
                                && method.visibility() == Ast.Visibility.PUBLIC).toList();
                // The checked graph already validates inferred writers against the slot.
                // A declared writer is valid only behind a writable interface method.
                if (candidates.size() != 1 || mutableSelf(candidates.getFirst()) && !slot.source.mutableReceiver())
                    throw unsupported("unavailable checked interface implementation");
                Code implementation = lower(new Callable(klass.module, klass, null, candidates.getFirst(), null));
                if (!implementation.params.equals(slot.params) || !implementation.result.equals(slot.result))
                    throw unsupported("interface implementation ABI mismatch");
                StringJoiner formals = new StringJoiner(", "), args = new StringJoiner(", ");
                if (hostType() != null) formals.add(hostType() + " host");
                args.add("this");
                for (int index = 0; index < slot.params.size(); index++) {
                    formals.add(javaType(slot.params.get(index)) + " argument" + index);
                    args.add("argument" + index);
                }
                layout.publicMethods.append("        @Override public ").append(javaType(slot.result)).append(' ')
                        .append(slot.symbol).append('(').append(formals).append(") { ")
                        .append(slot.result == VOID ? "" : "return ")
                        .append(callCode(implementation, true, args.toString())).append("; }\n");
            }
        }
    }

    private Type type(Module module, Ast.TypeRef ref) {
        if (ref == null || ref.inferArguments()) throw unsupported("unresolved type");
        if (ref.name().equals("Array") && ref.arguments().size() == 1) {
            if (classByName(module, "Array", false) != null) throw unsupported("shadowed Array prelude");
            Type element = type(module, ref.arguments().getFirst());
            if (element == VOID) throw unsupported("void array element");
            return array(element);
        }
        if (ref.name().equals("Option") && ref.arguments().size() == 1) {
            Type element = type(module, ref.arguments().getFirst());
            if (element == VOID) throw unsupported("void option payload");
            return option(element);
        }
        if (ref.name().equals("Result") && ref.arguments().size() == 2) {
            Type value = type(module, ref.arguments().get(0)), error = type(module, ref.arguments().get(1));
            if (value == VOID || error == VOID) throw unsupported("void result payload");
            return result(value, error);
        }
        if (actorDemand != null && ref.name().equals("Future") && ref.arguments().size() == 1)
            return future(type(module, ref.arguments().getFirst()));
        if (spawns != null && ref.arguments().size() == 1 && Set.of("ActorRef", "ActorMail").contains(ref.name())
                && namedType(module, ref.name()) == null) {
            Ast.TypeRef received = ref.arguments().getFirst();
            ClassId target = ref.name().equals("ActorRef") && received.arguments().isEmpty() ? namedType(module, received.name()) : null;
            // `ActorRef<Counter>` is a reference for what Counter receives.
            if (ownsState(target)) return actor(spawns.register(module, received.name()).message);
            Type message = type(module, received);
            if (!scalar(message)) throw unsupported("actor messages are int, bool or String");
            return ref.name().equals("ActorRef") ? actor(message) : mail(message);
        }
        if (ref.name().equals("Shared") && ref.arguments().size() == 1) {
            Type element = type(module, ref.arguments().getFirst());
            if (!frozenMarker(element)) throw unsupported("only immutable nominal marker sharing");
            return shared(element);
        }
        if (!ref.arguments().isEmpty()) throw unsupported("unsupported generic " + ref.name());
        return switch (ref.name()) {
            case "String", "string" -> TEXT;
            case "int" -> INT;
            case "bool" -> BOOL;
            case "void" -> VOID;
            case "HttpServer" -> hostedType(SERVER);
            case "HttpHandler" -> hostedType(HANDLER);
            case "HttpExchange" -> hostedType(EXCHANGE);
            case "Error" -> hostedType(ERROR);
            default -> {
                InterfaceId iface = namedInterface(module, ref.name());
                if (iface != null) { interfaceLayout(iface); yield contract(iface); }
                ClassId klass = namedType(module, ref.name());
                if (klass == null) throw unsupported("unsupported type " + ref.name());
                layout(klass);
                yield nominal(klass);
            }
        };
    }

    private Type hostedType(Type type) {
        if (actorDemand == null && !(type == ERROR && spawns != null))
            throw unsupported("host resource requires a compiled root");
        return type;
    }

    private static boolean scalar(Type type) {
        return type == INT || type == BOOL || type == TEXT;
    }

    private static boolean frozenMarker(Type type) {
        return type.kind == Kind.NOMINAL && type.nominal.ast.methods().isEmpty()
                && type.nominal.ast.constructor() == null && type.nominal.ast.interfaces().isEmpty()
                && type.nominal.ast.fields().stream().allMatch(field ->
                    field.bindingKind() != Ast.BindingKind.LET
                            && field.type().arguments().isEmpty()
                            && Set.of("int", "bool", "String", "string").contains(field.type().name()));
    }

    private String javaType(Type type) {
        return switch (type.kind) {
            case INT -> "long";
            case TEXT -> "String";
            case BOOL -> "boolean";
            case VOID -> "void";
            case NOMINAL -> layout(type.nominal).name;
            case ARRAY -> "List<" + boxedType(type.element) + ">";
            case OPTION -> "Maybe<" + boxedType(type.element) + ">";
            case RESULT -> "Outcome<" + boxedType(type.element) + ", " + boxedType(type.error) + ">";
            case SHARED -> "SharedRef<" + boxedType(type.element) + ">";
            case SERVER -> "NativeHttp.Server";
            case HANDLER -> "NativeHttp.Handler";
            case EXCHANGE -> "NativeHttp.Exchange";
            case FUTURE -> "OresFuture<Object>";
            case TASK -> "TaskHandle<Object>";
            case ERROR -> "dev.oreslang.runtime.GuestErrorValue";
            case INTERFACE -> interfaceLayout(type.contract).name;
            case ACTOR -> "ActorRuntime.ActorRef<Object>";
            case MAIL -> "ActorRuntime.ActorInboxMail<Object>";
            case OUTPUT_STREAM -> "ActorRuntime.ActorOutputStream<Object>";
            case OUTPUT_STEP -> "GeneratorRuntime.Step<ActorRuntime.ActorOutput<Object>>";
            case OUTPUT -> "ActorRuntime.ActorOutput<Object>";
            case ACTOR_SELF -> "State";
        };
    }
    private String boxedType(Type type) {
        return type == INT ? "Long" : type == BOOL ? "Boolean" : type == VOID ? "Object" : javaType(type);
    }

    private Code lower(Callable callable) {
        Code prior = callables.get(callable);
        if (prior != null) return prior;
        if (callables.size() >= MAX_CALLABLES || active.size() >= MAX_DEPTH) throw unsupported("call graph budget");
        demandModule(callable.module);
        if (callable.function != null) {
            var f = callable.function;
            if (f.async() || f.suspends() || f.generator() || f.structural() || f.nonLexical() || f.trapped()
                    || f.actorKind() != Ast.ActorKind.NONE || !f.genericParameters().isEmpty()
                    || f.kind() != Ast.CallableKind.FNC
                    || !f.annotations().isEmpty() || !f.effects().equals(Ast.EffectSpec.none()))
                throw unsupported("unsupported synchronous function " + f.name());
        } else if (callable.method != null) {
            var m = callable.method;
            if (m.async() || m.suspends() || m.isAbstract() || m.structural() || m.critical()
                    || m.explicitReceiverType() != null && !mutableSelf(m) || !m.genericParameters().isEmpty()
                    || !ownsState(callable.owner) && !m.annotations().isEmpty() || !stateAuthorityOnly(m)
                    || !m.effects().equals(Ast.EffectSpec.none()))
                throw unsupported("unsupported nominal method " + m.name());
        } else if (!callable.constructor.annotations().isEmpty()) throw unsupported("annotated constructor");
        List<Type> params = callable.parameters().stream().map(p -> parameterType(callable.module, p)).toList();
        if (callable.parameters().stream().anyMatch(Ast.Param::structural))
            throw unsupported("structural formal requires lowering");
        Ast.TypeRef resultRef = callable.constructor != null ? null
                : callable.function != null ? callable.function.returnType() : callable.method.returnType();
        boolean borrowedResult = resultRef != null && resultRef.isBorrow();
        boolean namedSelector = callable.function != null && callable.function.namedLifetimes() != null;
        if (borrowedResult && !(namedSelector ? checkedNamedSelector(callable) : checkedFieldProjection(callable)))
            throw unsupported("borrowed result requires a checked returning loan contract");
        if (namedSelector && !borrowedResult) throw unsupported("named lifetime selector must return a loan");
        Type result;
        if (spawns != null && callable.function != null && resultRef != null
                && resultRef.name().equals("Future") && resultRef.arguments().size() == 1
                && namedType(callable.module, "Future") == null) {
            Type payload = type(callable.module, resultRef.arguments().getFirst());
            if (!scalar(payload)) throw unsupported("returned task needs a scalar payload");
            result = new Type(Kind.TASK, null, payload);
        } else result = callable.constructor != null ? nominal(callable.owner)
                : type(callable.module, borrowedResult ? resultRef.borrowedTarget() : resultRef);
        if (callable.owner != null && !ownsState(callable.owner)) layout(callable.owner);
        Code code = new Code("call" + callables.size(), result, params,
                borrowedResult ? ValueMode.BORROW : result.reference() ? ValueMode.OWNER : ValueMode.COPY);
        callables.put(callable, code); active.add(callable);
        Frame frame = new Frame(callable, code);
        StringJoiner declarations = new StringJoiner(", ");
        if (hostType() != null) declarations.add(hostType() + " host");
        declarations.add("boolean charge");
        if (callable.instance()) {
            declarations.add(javaType(selfType(callable.owner)) + " self");
            frame.locals.put("self", new Local(selfType(callable.owner), "self", false,
                    // Without a written mode, the ownership check has proved each write through self and each caller.
                    callable.method.explicitReceiverType() == null || mutableSelf(callable.method), false));
        } else if (callable.constructor != null) {
            frame.locals.put("self", new Local(nominal(callable.owner), "self", false, true, false));
            for (Field field : layout(callable.owner).fields.values()) {
                if (field.source.initializer() != null) frame.initializedFields.add(field.source.name());
            }
            frame.line(javaType(nominal(callable.owner)) + " self = new " + layout(callable.owner).name + "();");
        }
        for (int i = 0; i < params.size(); i++) {
            Ast.Param param = callable.parameters().get(i);
            Type type = params.get(i);
            String name = "argument" + i;
            declarations.add(javaType(type) + " " + name);
            boolean slot = type.reference() && param.consuming();
            if (slot) frame.line("Slot<" + javaType(type) + "> owned" + i + " = new Slot<>(" + name + ");");
            if (frame.locals.putIfAbsent(param.name(), new Local(type, slot ? "owned" + i : name,
                    slot, slot && param.mutable() || param.type().isBorrow() && param.type().mutableBorrow()
                            || param.mutable() && !param.consuming(), false)) != null) throw unsupported("duplicate formal");
        }
        if (probes != null) frame.cover(probes.function(callable.body()));
        boolean fallsOff = frame.block(callable.body(), 0);
        if (callable.constructor != null) {
            if (!frame.initializedFields.equals(layout(callable.owner).fields.keySet()))
                throw unsupported("constructor has uninitialized compiled fields");
            frame.line("return self;");
        }
        methods.append("    private static ").append(javaType(result)).append(' ').append(code.name)
                .append('(').append(declarations).append(") {\n")
                .append("        if (charge) LogicalStackQuota.pushFrame();\n        try {\n");
        if (frame.selfTail) methods.append("            tailLoop: while (true) {\n");
        methods.append(frame.java);
        // Falling off the end of a void body leaves the tail loop.
        if (frame.selfTail) methods.append(fallsOff ? "            return;\n            }\n" : "            }\n");
        methods.append("        } finally { if (charge) LogicalStackQuota.popFrame(); }\n    }\n");
        active.remove(callable);
        return code;
    }

    private String frameCode(Code code, String arguments) {
        return "new " + code.name + "(host" + (arguments.isEmpty() ? "" : ", " + arguments) + ")";
    }

    /** A function that can wait. It becomes a class, and its code a switch over the places where it goes on. */
    private Code lowerWaiting(Callable callable) {
        Code prior = callables.get(callable);
        if (prior != null) return prior;
        if (spawns == null) throw unsupported("unsupported synchronous function " + callable.name());
        if (callables.size() >= MAX_CALLABLES) throw unsupported("call graph budget");
        demandModule(callable.module);
        if (callable.function != null) {
            var f = callable.function;
            // The parser normalizes `async routine` to a suspending routine.
            boolean rootRoutine = f.kind() == Ast.CallableKind.ROUTINE && f.name().equals("main")
                    && f.visibility() == Ast.Visibility.PUBLIC && f.parameters().isEmpty();
            if (f.async() || f.generator() || f.structural() || f.nonLexical() || f.trapped() || f.namedLifetimes() != null
                    || f.actorKind() != Ast.ActorKind.NONE || !f.genericParameters().isEmpty()
                    || f.kind() != Ast.CallableKind.FNC && !rootRoutine
                    || !f.annotations().isEmpty() || !f.effects().equals(Ast.EffectSpec.none()))
                throw unsupported("unsupported function " + f.name());
        } else {
            var m = callable.method;
            if (m == null || m.async() || m.isAbstract() || m.structural() || m.critical()
                    || m.explicitReceiverType() != null && !mutableSelf(m) || !m.genericParameters().isEmpty()
                    || !ownsState(callable.owner) && !m.annotations().isEmpty() || !stateAuthorityOnly(m)
                    || !m.effects().equals(Ast.EffectSpec.none()))
                throw unsupported("unsupported method " + callable.name());
        }
        Ast.TypeRef resultRef = callable.function != null ? callable.function.returnType() : callable.method.returnType();
        if (resultRef == null || resultRef.isBorrow()) throw unsupported("result of " + callable.name());
        List<Type> params = callable.parameters().stream().map(p -> parameterType(callable.module, p)).toList();
        if (callable.parameters().stream().anyMatch(Ast.Param::structural)) throw unsupported("structural formal requires lowering");
        Type result = type(callable.module, resultRef);
        Code code = new Code("Call" + callables.size(), result, params, mode(result));
        callables.put(callable, code);
        Frame frame = new Frame(callable, code);
        frame.fields = new ArrayList<>();
        StringJoiner formals = new StringJoiner(", ").add("CompiledActorGuest host");
        StringBuilder sets = new StringBuilder("            this.host = host;\n");
        if (callable.instance()) {
            Type self = selfType(callable.owner);
            formals.add(javaType(self) + " self");
            frame.fields.add(javaType(self) + " self");
            sets.append("            this.self = self;\n");
            frame.locals.put("self", new Local(self, "self", false,
                    callable.method.explicitReceiverType() == null || mutableSelf(callable.method), false));
        }
        for (int i = 0; i < params.size(); i++) {
            Ast.Param param = callable.parameters().get(i);
            Type type = params.get(i);
            String name = "argument" + i;
            boolean slot = type.reference() && param.consuming();
            formals.add(javaType(type) + " " + name);
            frame.fields.add((slot ? "Slot<" + javaType(type) + ">" : javaType(type)) + " " + name);
            sets.append("            this.").append(name).append(" = ").append(slot ? "new Slot<>(" + name + ")" : name).append(";\n");
            if (frame.locals.putIfAbsent(param.name(), new Local(type, name, slot,
                    slot && param.mutable() || param.type().isBorrow() && param.type().mutableBorrow()
                            || param.mutable() && !param.consuming(), false)) != null) throw unsupported("duplicate formal");
        }
        // The last of these is the code of the function; calls inside it are complete by now.
        boolean ends = frame.waiting(callable.body(), null, 0);
        if (ends) frame.line(result == VOID ? "return null;" : "throw new IllegalStateException(\"a function ended without its result\");");
        methods.append("    private static final class ").append(code.name).append(" extends CompiledFrame {\n")
                .append("        private final CompiledActorGuest host;\n");
        for (String field : frame.fields) methods.append("        private ").append(field).append(";\n");
        boolean guards = !frame.regions.isEmpty();
        methods.append("        ").append(code.name).append('(').append(formals).append(") {\n").append(sets).append("        }\n")
                .append("        @Override protected Object turn(Object in) throws Exception {\n            while (true) ")
                .append(guards ? "try { " : "").append("switch (pc) {\n            case 0:\n")
                .append(frame.java)
                .append("            default: throw new IllegalStateException(\"a finished function was resumed\");\n            }")
                .append(guards ? " } catch (RuntimeException | Error failure) { caught(failure); }" : "").append("\n        }\n")
                .append(guards ? frame.handlers() : "").append("    }\n");
        return code;
    }

    /** `using state.read` and `using state.write`; the checker has compared them with the body. */
    private static boolean stateAuthorityOnly(Ast.MethodDecl method) {
        return method.annotations().stream().allMatch(a -> a.arguments().isEmpty()
                && Set.of(SealedScalarState.READ_AUTHORITY, SealedScalarState.WRITE_AUTHORITY).contains(a.name()));
    }

    private static boolean mutableSelf(Ast.MethodDecl method) {
        Ast.TypeRef receiver = method.explicitReceiverType();
        return receiver != null && receiver.isBorrow() && receiver.mutableBorrow()
                && receiver.borrowedTarget().equals(Ast.TypeRef.simple("self"));
    }

    private Type parameterType(Module module, Ast.Param parameter) {
        Ast.TypeRef ref = parameter.type();
        Type type = type(module, ref.isBorrow() ? ref.borrowedTarget() : ref);
        // Text is immutable, so a read-only loan of it is the text itself.
        if (ref.isBorrow() && type == TEXT && !ref.mutableBorrow() && !parameter.consuming()) return type;
        if (ref.isBorrow() && ((!type.reference() && type.kind != Kind.SHARED) || parameter.consuming()
                || type.kind == Kind.SHARED && ref.mutableBorrow()))
            throw unsupported("unsupported borrowed formal");
        return type;
    }

    /** Same single-origin field contract used by the checker. The generated
     * return is a borrowed reference, never a freshly constructed owner slot. */
    private boolean checkedFieldProjection(Callable callable) {
        Ast.FunctionDecl f = callable.function;
        if (f == null || f.namedLifetimes() != null || f.visibility() == Ast.Visibility.PUBLIC
                || f.returnType().mutableBorrow() || f.parameters().size() != 1
                || f.body().size() != 1 || !(f.body().getFirst() instanceof Ast.ReturnStmt ret)
                || !(ret.value() instanceof Ast.RuntimeCallExpr loan) || !loan.operation().equals("borrow")
                || loan.arguments().size() != 1 || !(loan.arguments().getFirst() instanceof Ast.MemberExpr member)
                || !(member.receiver() instanceof Ast.NameExpr origin)) return false;
        Ast.Param input = f.parameters().getFirst();
        if (!input.name().equals(origin.name()) || !input.type().isBorrow() || input.type().mutableBorrow()
                || input.consuming() || input.mutable()) return false;
        Type owner = parameterType(callable.module, input);
        if (owner.kind != Kind.NOMINAL) return false;
        Field projected = layout(owner.nominal).fields.get(member.member());
        return projected != null && projected.type.reference()
                && projected.type.equals(type(callable.module, f.returnType().borrowedTarget()));
    }

    /** The production NamedLifetimeSelectorProfile validates all declaration
     * and use sites. Lower only its direct readonly formal returns, keeping
     * the result in borrowed mode. Lifetime names have no runtime value. */
    private boolean checkedNamedSelector(Callable callable) {
        Ast.FunctionDecl fn = callable.function;
        Ast.NamedLifetimeContract contract = fn.namedLifetimes();
        if (contract == null || fn.visibility() != Ast.Visibility.PRIVATE || fn.returnType().mutableBorrow())
            return false;
        List<Ast.Stmt> body = fn.body();
        if (body.size() == 1) return namedReturn(body.getFirst(), contract);
        if (body.size() != 2 || !(body.getFirst() instanceof Ast.IfStmt selection)
                || selection.branches().size() != 1 || !selection.elseBody().isEmpty()) return false;
        Ast.IfBranch branch = selection.branches().getFirst();
        return branch.body().size() == 1
                && namedReturn(branch.body().getFirst(), contract)
                && namedReturn(body.getLast(), contract);
    }

    private static boolean namedReturn(Ast.Stmt statement, Ast.NamedLifetimeContract contract) {
        return statement instanceof Ast.ReturnStmt ret && ret.value() instanceof Ast.NameExpr origin
                && contract.resultLifetime().equals(contract.parameterLifetimes().get(origin.name()));
    }

    private String callCode(Code code, boolean charge, String arguments) {
        return code.name + "(" + (hostType() == null ? "" : "host, ") + charge
                + (arguments.isEmpty() ? "" : ", " + arguments) + ")";
    }

    private final class Frame {
        final Callable callable;
        final Code function;
        final Map<String, Local> locals = new LinkedHashMap<>();
        final Set<String> initializedFields = new HashSet<>();
        final StringBuilder java = new StringBuilder();
        int nextLocal;
        int loopDepth;
        /** Whether the innermost open loop has a `break` that can run. */
        boolean leavesLoop;
        boolean selfTail;
        /** Open `try` and `finally` bodies. A call in one returns to it, so it is not a tail call. */
        int guarded;
        /** In a function that can wait: its locals, which are fields of its class. */
        List<String> fields;
        /** Whether a binding now makes such a field. Bindings inside a block that never waits stay Java locals. */
        boolean kept;
        int labels = 1;
        /** The same for the names in a pattern. */
        boolean namesAreFields;
        /** The `try` around the code that is lowered now, and where each place to go on belongs. */
        Region region;
        final List<Region> regions = new ArrayList<>();
        final Map<Integer, Region> places = new LinkedHashMap<>();
        Frame(Callable callable, Code function) { this.callable = callable; this.function = function; }
        void cover(int site) { line("$cover(" + site + ");"); }
        void line(String text) { java.append("            ").append(text).append('\n'); }
        Local local(String name) {
            Local local = locals.get(name);
            if (local == null) throw unsupported("unresolved local " + name);
            return local;
        }
        /**
         * @return whether execution can reach the end of {@code body}. Atto allows
         * statements that can never run and Java does not, so they are lowered,
         * which still checks them, and then left out.
         */
        boolean block(List<Ast.Stmt> body, int depth) {
            if (depth > MAX_DEPTH) throw unsupported("block nesting budget");
            boolean completes = true, tailBeforeDead = false, leftBeforeDead = false;
            int live = -1;
            for (Ast.Stmt stmt : body) {
                if (!completes && live < 0) { live = java.length(); tailBeforeDead = selfTail; leftBeforeDead = leavesLoop; }
                if (++statements > MAX_STATEMENTS) throw unsupported("statement budget");
                // A block is not a site; the statements in it are.
                if (probes != null && !(stmt instanceof Ast.BlockStmt)) cover(probes.statement(stmt));
                if (callable.constructor != null && !(stmt instanceof Ast.BindingStmt)
                        && !(stmt instanceof Ast.ExprStmt))
                    throw unsupported("constructor currently requires unconditional initialization");
                if (callable.constructor != null && stmt instanceof Ast.ExprStmt expression
                        && expression.expression() instanceof Ast.AssignExpr assign
                        && !(assign.target() instanceof Ast.NameExpr)
                        && (!(assign.target() instanceof Ast.MemberExpr member)
                            || !(member.receiver() instanceof Ast.NameExpr receiver) || !receiver.name().equals("self")))
                    throw unsupported("constructor assignment must target a local or own field");
                if (stmt instanceof Ast.BindingStmt binding) {
                    if (binding.initializer() == null || binding.inferredTypeName() != null || locals.containsKey(binding.name()))
                        throw unsupported("unsupported binding");
                    Ast.TypeRef declared = binding.declaredType();
                    Type expected = declared == null ? null : type(callable.module,
                            declared.isBorrow() ? declared.borrowedTarget() : declared);
                    Value value = declared != null && declared.isBorrow()
                            ? expression(binding.initializer(), false, depth + 1, expected)
                            : stored(binding.initializer(), depth + 1, expected);
                    if (declared != null && declared.isBorrow()
                            && (declared.mutableBorrow()
                                    ? value.mode != ValueMode.MUT_BORROW : value.mode != ValueMode.BORROW))
                        throw unsupported("unsupported explicit borrow binding");
                    Type type = declared == null ? value.type : type(callable.module,
                            declared.isBorrow() ? declared.borrowedTarget() : declared);
                    require(type, value.type);
                    if (type == VOID || spawns != null && type.kind == Kind.FUTURE) throw unsupported("void binding");
                    String name = "v" + nextLocal++;
                    // `let a <- b` lends b to a local that may own something else later.
                    boolean lent = type.reference() && binding.kind() == Ast.BindingKind.LET
                            && value.mode == ValueMode.BORROW;
                    boolean slot = type.reference() && value.mode == ValueMode.OWNER || lent;
                    if (type.reference() && binding.kind() == Ast.BindingKind.LET && !slot)
                        throw unsupported("mutable borrowed binding");
                    locals.put(binding.name(), new Local(type, name, slot,
                            value.mode == ValueMode.MUT_BORROW
                                    || slot && (binding.mutableReferent() || binding.kind() == Ast.BindingKind.VAL),
                            binding.kind() == Ast.BindingKind.LET));
                    String java = slot ? "Slot<" + javaType(type) + ">" : javaType(type);
                    if (kept) fields.add(java + " " + name);
                    line((kept ? "" : java + " ") + name + " = " + (lent ? "Slot.lent(" + value.code + ")"
                                    : slot ? "new Slot<>(" + value.code + ")" : value.code) + ";");
                } else if (stmt instanceof Ast.ReturnStmt ret) {
                    if (callable.constructor != null) throw unsupported("constructor control exit");
                    completes = false;
                    if (ret.value() == null) { require(VOID, function.result); line(fields != null ? "return null;" : "return;"); }
                    else returned(ret.value(), depth + 1);
                } else if (stmt instanceof Ast.ExprStmt last && tryValues.get(last) instanceof Type[] result) {
                    give(last.expression(), result, depth + 1);
                    completes = false;
                } else if (stmt instanceof Ast.ExprStmt expr && expr.expression() instanceof Ast.AssignExpr assign) {
                    assignment(assign, depth + 1);
                } else if (stmt instanceof Ast.ExprStmt expr && spawns != null
                        && expr.expression() instanceof Ast.RuntimeCallExpr failing && failing.arguments().size() == 1
                        && Set.of("throw", "panic").contains(failing.operation())) {
                    line("throw CompiledActorGuest." + (failing.operation().equals("throw") ? "thrown(" : "panic(")
                            + error(failing.arguments().getFirst(), depth + 1).code + ");");
                    completes = false;
                } else if (stmt instanceof Ast.ExprStmt expr && spawns != null && discards(expr.expression())) {
                    line(expression(expr.expression(), false, depth + 1).code + ";");
                } else if (stmt instanceof Ast.ExprStmt expr) {
                    Value value = expression(expr.expression(), false, depth + 1);
                    if (expr.expression() instanceof Ast.CallExpr && (value.type == INT || value.type == BOOL)) {
                        // A primitive result has no drop. Evaluate exactly once, even
                        // when the call mutates a receiver or raises a guest error.
                        line(javaType(value.type) + " ignored" + nextLocal++ + " = " + value.code + ";");
                    } else {
                        if (value.type != VOID && !detachedHttpResponse(expr.expression(), value))
                            throw unsupported("discarded value requires drop lowering");
                        line(value.code + ";");
                    }
                } else if (stmt instanceof Ast.IfStmt conditional) {
                    boolean first = true, exits = !conditional.elseBody().isEmpty();
                    for (Ast.IfBranch branch : conditional.branches()) {
                        Value test = expression(branch.condition(), false, depth + 1); require(BOOL, test.type);
                        line((first ? "if (" : "else if (") + test.code + ") {");
                        if (probes != null) cover(probes.arm(branch.body()));
                        exits &= !scoped(branch.body(), depth + 1); line("}"); first = false;
                    }
                    if (!conditional.elseBody().isEmpty()) {
                        line("else {");
                        if (probes != null) cover(probes.arm(conditional.elseBody()));
                        exits &= !scoped(conditional.elseBody(), depth + 1); line("}");
                    } else if (probes != null) line("else $cover(" + probes.implicitElse(conditional) + ");");
                    if (exits) completes = false;
                } else if (stmt instanceof Ast.ForOfStmt loop) {
                    if (loop.asyncIteration() || loop.bindingKind() != Ast.BindingKind.CONST || loop.mutableReferent()
                            || locals.containsKey(loop.bindingName())) throw unsupported("only readonly array iteration");
                    Value collection = expression(loop.iterable(), false, depth + 1);
                    if (collection.type.kind != Kind.ARRAY) throw unsupported("only array iteration");
                    Type element = collection.type.element;
                    String variable = "v" + nextLocal++;
                    line("for (" + javaType(element) + " " + variable + " : " + collection.code + ") {");
                    locals.put(loop.bindingName(), new Local(element, variable, false, false, false));
                    loopBody(loop.body(), depth + 1);
                    locals.remove(loop.bindingName()); line("}");
                } else if (stmt instanceof Ast.ForStmt loop && loop.initializer() == null && loop.update() == null
                        && loop.condition() != null) {
                    if (callable.constructor != null) throw unsupported("constructor control exit");
                    if (!whileLoop(loop.condition(), loop.body(), depth + 1)) completes = false;
                } else if (stmt instanceof Ast.LoopStmt loop) {
                    if (callable.constructor != null) throw unsupported("constructor control exit");
                    if (!whileLoop(new Ast.LiteralExpr(true), loop.body(), depth + 1)) completes = false;
                } else if (stmt instanceof Ast.ForStmt loop) {
                    if (callable.constructor != null || !(loop.initializer() instanceof Ast.BindingStmt)
                            || !(loop.update() instanceof Ast.AssignExpr update) || !(update.target() instanceof Ast.NameExpr name))
                        throw unsupported("unsupported counted loop shape");
                    Set<String> prior = Set.copyOf(locals.keySet());
                    line("{");
                    block(List.of(loop.initializer()), depth + 1);
                    Local counter = local(name.name());
                    if (!counter.rebind || counter.slot || counter.type != INT)
                        throw unsupported("counted loop requires a rebindable int counter");
                    Value test = expression(loop.condition(), false, depth + 1); require(BOOL, test.type);
                    Value advance = expression(update.value(), false, depth + 1);
                    require(INT, advance.type);
                    String probe = probes == null ? "" : "$cover(" + probes.statement(update) + "), ";
                    line("for (; " + loopTest(loop.condition(), test) + "; " + probe + counter.code + " = " + advance.code + ") {");
                    loopBody(loop.body(), depth + 1);
                    line("}"); line("}");
                    locals.keySet().retainAll(prior);
                } else if (stmt instanceof Ast.BreakStmt || stmt instanceof Ast.ContinueStmt) {
                    if (loopDepth == 0) throw unsupported("control exit outside loop");
                    if (stmt instanceof Ast.BreakStmt) leavesLoop = true;
                    line(stmt instanceof Ast.BreakStmt ? "break;" : "continue;");
                    completes = false;
                } else if (stmt instanceof Ast.TryStmt attempt) {
                    if (callable.constructor != null) throw unsupported("constructor control exit");
                    if (!attempt(attempt, depth + 1)) completes = false;
                } else if (stmt instanceof Ast.MatchStmt matched) {
                    if (callable.constructor != null) throw unsupported("constructor control exit");
                    List<Arm> arms = new ArrayList<>();
                    for (Ast.MatchArm arm : matched.arms()) arms.add(new Arm(arm.pattern(), arm.guard(), arm.body(), null, null));
                    if (!matched.ordered()) arms.sort(Comparator.comparing(Arm::fallback));
                    if (!match(matched.subject(), arms, depth + 1, arm -> block(arm.body, depth + 1))) completes = false;
                } else if (stmt instanceof Ast.BlockStmt nested && !nested.localStreamTerminal()) {
                    line("{"); if (!scoped(nested.body(), depth + 1)) completes = false; line("}");
                } else throw unsupported("unsupported statement " + stmt.getClass().getSimpleName());
            }
            if (live >= 0) { java.setLength(live); selfTail = tailBeforeDead; leavesLoop = leftBeforeDead; }
            return completes;
        }
        /**
         * Code of a function that can wait. A statement that never waits is lowered as
         * elsewhere; the others are taken apart into jumps between the cases of the switch.
         * @return whether execution can reach the end of {@code body}
         */
        boolean waiting(List<Ast.Stmt> body, Jumps jumps, int depth) {
            if (depth > MAX_DEPTH) throw unsupported("block nesting budget");
            for (Ast.Stmt stmt : body) {
                if (++statements > MAX_STATEMENTS) throw unsupported("statement budget");
                if (!waits(stmt, false, cleanup(null) != null)) {
                    kept = stmt instanceof Ast.BindingStmt;
                    if (!kept) line("{");
                    boolean goesOn = block(List.of(stmt), depth);
                    if (!kept) line("}");
                    kept = false;
                    if (!goesOn) return false;
                } else if (!waitingStatement(stmt, jumps, depth + 1)) return false;
            }
            return true;
        }
        private boolean waitingBlock(List<Ast.Stmt> body, Jumps jumps, int depth) {
            Set<String> prior = Set.copyOf(locals.keySet());
            boolean completes = waiting(body, jumps, depth);
            locals.keySet().retainAll(prior);
            return completes;
        }
        private void jump(int label) { line("pc = " + label + "; continue;"); }
        private void label(int label) {
            line("case " + label + ":");
            if (region != null) places.put(label, region);
        }
        /** Starts code that belongs to {@code inside}. */
        private void enter(Region inside) {
            region = inside;
            int start = labels++;
            line("pc = " + start + ";");
            label(start);
        }
        /** The innermost `try` with a `finally` between here and {@code outside}. */
        private Region cleanup(Region outside) {
            for (Region each = region; each != outside; each = each.outer) if (each.kind == Region.Kind.FINALLY) return each;
            return null;
        }
        /** Goes to {@code label}, or returns if it is {@link Region#RETURN}, after every `finally` on the way. */
        private void leave(int label, Region outside) {
            Region cleanup = cleanup(outside);
            if (cleanup == null) {
                if (label == Region.RETURN) line("return result;"); else jump(label);
                return;
            }
            cleanup.exits.putIfAbsent(label, outside);
            line(cleanup.name("after") + " = " + label + ";");
            jump(cleanup.handler);
        }
        /** The value of {@code expr}, which may wait. */
        private Value operand(Ast.Expr expr, int depth) {
            if (!(expr instanceof Ast.AwaitExpr await)) return expression(settled(expr, depth), false, depth);
            Type type = await(await, depth);
            return new Value(type, resumed(type), mode(type));
        }
        /** The statement without an `await` inside a larger expression: that has run, and its value is in a field. */
        private Ast.Stmt settled(Ast.Stmt stmt, int depth) {
            return switch (stmt) {
                case Ast.BindingStmt binding when nested(binding.initializer()) -> new Ast.BindingStmt(binding.kind(), binding.declaredType(),
                        binding.name(), settled(binding.initializer(), depth), binding.mutableReferent(), binding.inferredTypeName());
                case Ast.ReturnStmt ret when ret.value() != null && nested(ret.value()) -> new Ast.ReturnStmt(settled(ret.value(), depth));
                case Ast.ExprStmt expr when expr.expression() instanceof Ast.AssignExpr assign -> {
                    boolean direct = written(assign.value()) instanceof Ast.AwaitExpr && assign.target() instanceof Ast.NameExpr;
                    if (direct || !waits(assign, true, false)) yield stmt;
                    if (!(assign.target() instanceof Ast.NameExpr)
                            && !(assign.target() instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr))
                        throw unsupported("waiting in an assignment to a nested place");
                    yield new Ast.ExprStmt(new Ast.AssignExpr(assign.target(), settled(assign.value(), depth)));
                }
                case Ast.ExprStmt expr when nested(expr.expression()) -> new Ast.ExprStmt(settled(expr.expression(), depth));
                default -> stmt;
            };
        }
        private static boolean nested(Ast.Expr expr) {
            return !(expr instanceof Ast.AwaitExpr) && !cooperates(expr) && waits(expr, true, false);
        }
        /** Runs every `await` in {@code expr}, and before it what stands left of it. */
        private Ast.Expr settled(Ast.Expr expr, int depth) {
            if (!waits(expr, true, false)) return expr;
            return switch (expr) {
                case Ast.AwaitExpr await -> {
                    Type type = await(await, depth);
                    yield kept(new Value(type, resumed(type), mode(type)));
                }
                case Ast.UnaryExpr unary -> new Ast.UnaryExpr(unary.operator(), settled(unary.operand(), depth));
                case Ast.MemberExpr member -> new Ast.MemberExpr(settled(member.receiver(), depth), member.member());
                case Ast.BinaryExpr binary -> {
                    if (waits(binary.right(), true, false) && !STRICT.contains(binary.valueOperator()))
                        throw unsupported("waiting on the right of " + binary.operator());
                    List<Ast.Expr> sides = settled(List.of(binary.left(), binary.right()), depth);
                    yield new Ast.BinaryExpr(binary.operator(), sides.getFirst(), sides.getLast());
                }
                case Ast.CallExpr call -> {
                    Ast.Expr callee = settled(call.callee(), depth);
                    if (callee instanceof Ast.MemberExpr member && !(member.receiver() instanceof Ast.NameExpr)
                            && call.arguments().stream().anyMatch(argument -> waits(argument, true, false)))
                        throw unsupported("waiting in an argument for a receiver that is not a name");
                    yield call.rewrite(callee, call.typeArguments(), call.typeArgumentsPresent(), settled(call.arguments(), depth));
                }
                case Ast.NewExpr fresh -> fresh.with(settled(fresh.arguments(), depth));
                case Ast.RuntimeCallExpr op when Set.of("$binding_transfer", "throw", "panic").contains(op.operation()) ->
                        new Ast.RuntimeCallExpr(op.operation(), settled(op.arguments(), depth));
                case Ast.MatchExpr choice when !waits(choice.arms(), true, false) ->
                        new Ast.MatchExpr(settled(choice.subject(), depth), choice.arms(), choice.resultType(), choice.first());
                case Ast.ConditionalExpr choice when !waits(choice.whenTrue(), true, false) && !waits(choice.whenFalse(), true, false) ->
                        new Ast.ConditionalExpr(settled(choice.condition(), depth), choice.whenTrue(), choice.whenFalse());
                default -> throw unsupported("waiting inside " + expr.getClass().getSimpleName());
            };
        }
        private List<Ast.Expr> settled(List<Ast.Expr> parts, int depth) {
            List<Ast.Expr> result = new ArrayList<>();
            for (int i = 0; i < parts.size(); i++) {
                Ast.Expr part = settled(parts.get(i), depth);
                // Names mean the same object after the wait, and its value is the one that is there then.
                boolean later = waits(parts.subList(i + 1, parts.size()), true, false);
                result.add(!later || part instanceof Ast.LiteralExpr || part instanceof Ast.NameExpr name && locals.containsKey(name.name()) && !local(name.name()).rebind
                        ? part : kept(expression(part, false, depth)));
            }
            return result;
        }
        private Ast.Expr kept(Value value) {
            if (value.type == VOID || value.type.reference()) throw unsupported("an object next to a wait in an expression; bind it to a name first");
            String java = field(javaType(value.type)), name = "$" + java;
            line(java + " = " + value.code + ";");
            locals.put(name, new Local(value.type, java, false, false, false));
            return new Ast.NameExpr(name);
        }
        private String field(String java) {
            String name = "v" + nextLocal++;
            fields.add(java + " " + name);
            return name;
        }

        private boolean waitingStatement(Ast.Stmt stmt, Jumps jumps, int depth) {
            Ast.Stmt settled = settled(stmt, depth);
            if (settled != stmt) return waiting(List.of(settled), jumps, depth);
            switch (stmt) {
                case Ast.BindingStmt binding when binding.initializer() instanceof Ast.AwaitExpr await -> {
                    if (binding.inferredTypeName() != null || locals.containsKey(binding.name())) throw unsupported("unsupported binding");
                    Type type = await(await, depth);
                    if (type == VOID || binding.declaredType() != null && !type(callable.module, binding.declaredType()).equals(type))
                        throw unsupported("type of binding " + binding.name());
                    String name = "v" + nextLocal++;
                    boolean slot = type.reference();
                    fields.add((slot ? "Slot<" + javaType(type) + ">" : javaType(type)) + " " + name);
                    line(name + " = " + (slot ? "new Slot<>(" + resumed(type) + ")" : resumed(type)) + ";");
                    locals.put(binding.name(), new Local(type, name, slot,
                            slot && (binding.mutableReferent() || binding.kind() == Ast.BindingKind.VAL), binding.kind() == Ast.BindingKind.LET));
                    return true;
                }
                case Ast.ExprStmt expr when expr.expression() instanceof Ast.AwaitExpr await -> {
                    Type type = await(await, depth);
                    if (type.reference()) throw unsupported("discarded value requires drop lowering");
                    return true;
                }
                case Ast.ExprStmt expr when expr.expression() instanceof Ast.AssignExpr assign
                        && written(assign.value()) instanceof Ast.AwaitExpr await && assign.target() instanceof Ast.NameExpr name -> {
                    Local local = local(name.name());
                    Type type = await(await, depth);
                    require(local.type, type);
                    if (!local.rebind || type.reference() && !local.slot) throw unsupported("assignment to fixed binding");
                    line(local.code + (local.slot ? ".set(" + resumed(type) + ");" : " = " + resumed(type) + ";"));
                    return true;
                }
                case Ast.ExprStmt expr when cooperates(expr.expression()) -> {
                    int next = labels++;
                    line("pc = " + next + "; return cooperate();");
                    label(next);
                    return true;
                }
                case Ast.ReturnStmt ret -> {
                    String value;
                    if (ret.value() == null) { require(VOID, function.result); value = "null"; }
                    else if (ret.value() instanceof Ast.AwaitExpr await) {
                        Type type = await(await, depth);
                        require(function.result, type);
                        value = type == VOID ? "null" : "in";
                    } else value = result(ret.value(), depth).code;
                    if (cleanup(null) == null) line("return " + value + ";");
                    else {
                        if (!fields.contains("Object result")) fields.add("Object result");
                        line("result = " + value + ";");
                        leave(Region.RETURN, null);
                    }
                    return false;
                }
                case Ast.IfStmt conditional -> {
                    int end = labels++;
                    boolean completes = conditional.elseBody().isEmpty();
                    for (Ast.IfBranch branch : conditional.branches()) {
                        Value test = operand(branch.condition(), depth); require(BOOL, test.type);
                        int otherwise = labels++;
                        line("if (!(" + test.code + ")) { pc = " + otherwise + "; continue; }");
                        if (waitingBlock(branch.body(), jumps, depth)) { completes = true; jump(end); }
                        label(otherwise);
                    }
                    if (waitingBlock(conditional.elseBody(), jumps, depth)) completes = true;
                    if (!completes) return false;
                    if (endsOpen()) jump(end);
                    label(end);
                    return true;
                }
                case Ast.LoopStmt loop -> { return waitingLoop(null, null, loop.body(), depth); }
                case Ast.ForStmt loop when loop.initializer() == null && loop.update() == null -> {
                    return waitingLoop(loop.condition(), null, loop.body(), depth);
                }
                case Ast.ForStmt loop when loop.initializer() instanceof Ast.BindingStmt -> {
                    Set<String> prior = Set.copyOf(locals.keySet());
                    kept = true;
                    block(List.of(loop.initializer()), depth);
                    kept = false;
                    boolean completes = waitingLoop(loop.condition(), loop.update(), loop.body(), depth);
                    locals.keySet().retainAll(prior);
                    return completes;
                }
                case Ast.BlockStmt nested when !nested.localStreamTerminal() -> { return waitingBlock(nested.body(), jumps, depth); }
                case Ast.ForOfStmt loop -> { return waitingForOf(loop, depth); }
                case Ast.MatchStmt matched -> { return waitingMatch(matched, jumps, depth); }
                case Ast.TryStmt attempt -> { return waitingTry(attempt, jumps, depth); }
                case Ast.BreakStmt leave -> {
                    if (jumps == null) throw unsupported("control exit outside loop");
                    jumps.left = true;
                    leave(jumps.leave, jumps.region);
                    return false;
                }
                case Ast.ContinueStmt again -> {
                    if (jumps == null) throw unsupported("control exit outside loop");
                    leave(jumps.next, jumps.region);
                    return false;
                }
                default -> throw unsupported("waiting inside " + stmt.getClass().getSimpleName());
            }
        }
        /** Whether the code so far does not end in a jump or a return. */
        private boolean endsOpen() {
            String code = java.toString().stripTrailing();
            String last = code.substring(code.lastIndexOf('\n') + 1).strip();
            return !last.endsWith("continue;") && !last.startsWith("return ") && !last.startsWith("throw ");
        }
        private boolean waitingLoop(Ast.Expr condition, Ast.Expr update, List<Ast.Stmt> body, int depth) {
            int test = labels++;
            Jumps jumps = new Jumps(update == null ? test : labels++, labels++, region);
            label(test);
            if (condition != null && !(condition instanceof Ast.LiteralExpr literal && Boolean.TRUE.equals(literal.value()))) {
                Value holds = operand(condition, depth); require(BOOL, holds.type);
                line("if (!(" + holds.code + ")) { pc = " + jumps.leave + "; continue; }");
                jumps.left = true;
            }
            boolean repeats = waitingBlock(body, jumps, depth);
            if (update == null) { if (repeats) jump(test); }
            else {
                label(jumps.next);
                if (!(update instanceof Ast.AssignExpr step)) throw unsupported("unsupported counted loop shape");
                assignment(step, depth);
                jump(test);
            }
            if (!jumps.left) return false;
            label(jumps.leave);
            return true;
        }
        private boolean waitingForOf(Ast.ForOfStmt loop, int depth) {
            if (loop.asyncIteration() || loop.bindingKind() != Ast.BindingKind.CONST || loop.mutableReferent()
                    || locals.containsKey(loop.bindingName())) throw unsupported("only readonly array iteration");
            Value collection = operand(loop.iterable(), depth);
            if (collection.type.kind != Kind.ARRAY) throw unsupported("only array iteration");
            Type element = collection.type.element;
            String rest = field("java.util.Iterator<" + boxedType(element) + ">"), each = field(javaType(element));
            line(rest + " = " + collection.code + ".iterator();");
            Jumps jumps = new Jumps(labels++, labels++, region);
            label(jumps.next);
            line("if (!" + rest + ".hasNext()) { pc = " + jumps.leave + "; continue; }");
            line(each + " = " + rest + ".next();");
            locals.put(loop.bindingName(), new Local(element, each, false, false, false));
            if (waitingBlock(loop.body(), jumps, depth)) jump(jumps.next);
            locals.remove(loop.bindingName());
            label(jumps.leave);
            return true;
        }
        private boolean waitingMatch(Ast.MatchStmt matched, Jumps jumps, int depth) {
            List<Arm> arms = new ArrayList<>();
            for (Ast.MatchArm arm : matched.arms()) arms.add(new Arm(arm.pattern(), arm.guard(), arm.body(), null, null));
            if (!matched.ordered()) arms.sort(Comparator.comparing(Arm::fallback));
            Value subject = operand(matched.subject(), depth);
            if (subject.type == VOID) throw unsupported("match on a void value");
            String value = field(javaType(subject.type));
            line(value + " = " + subject.code + ";");
            int end = labels++;
            boolean completes = false, covered = false;
            for (Arm arm : arms) {
                if (covered) throw unsupported("match arm after one that always matches");
                if (arm.guard != null && waits(arm.guard, false, false)) throw unsupported("waiting in the guard of a match arm");
                Set<String> prior = Set.copyOf(locals.keySet());
                List<String> tests = new ArrayList<>(), names = new ArrayList<>();
                namesAreFields = true;
                pattern(arm.pattern, new Value(subject.type, value, subject.mode), arm.guard != null, tests, names);
                namesAreFields = false;
                int otherwise = labels++;
                if (!tests.isEmpty()) line("if (!(" + String.join(" && ", tests) + ")) { pc = " + otherwise + "; continue; }");
                names.forEach(this::line);
                if (arm.guard != null) {
                    Value guard = expression(arm.guard, false, depth); require(BOOL, guard.type);
                    line("if (!(" + guard.code + ")) { pc = " + otherwise + "; continue; }");
                }
                covered = tests.isEmpty() && arm.guard == null;
                if (waitingBlock(arm.body, jumps, depth)) { completes = true; jump(end); }
                locals.keySet().retainAll(prior);
                if (!covered) label(otherwise);
            }
            // The checker has proved that one arm matches.
            if (!covered) line("throw new IllegalStateException(\"no match arm accepts the value\");");
            if (completes) label(end);
            return completes;
        }
        /**
         * A `try` with a wait in it. A failure finds its way by the place where it
         * happened, see {@link #handlers}, so the code in the `try` costs nothing more.
         */
        private boolean waitingTry(Ast.TryStmt attempt, Jumps jumps, int depth) {
            Region outer = region, cleans = attempt.finallyBody().isEmpty() ? null : region(Region.Kind.FINALLY, outer);
            int end = labels++;
            guarded++;
            if (cleans != null) {
                fields.add("Throwable " + cleans.name("pending"));
                fields.add("int " + cleans.name("after"));
                line(cleans.name("pending") + " = null;");
                enter(cleans);
            }
            boolean completes;
            if (attempt.hasCatch()) {
                if (locals.containsKey(attempt.errorName())) throw unsupported("catch binder hides a local");
                Region catches = region(Region.Kind.CATCH, region);
                fields.add("dev.oreslang.runtime.GuestOrdinaryThrow " + catches.name("caught"));
                enter(catches);
                completes = waitingBlock(attempt.body(), jumps, depth);
                if (completes) leave(end, outer);
                region = catches.outer;
                label(catches.handler);
                locals.put(attempt.errorName(), new Local(ERROR, catches.name("caught") + ".error()", false, false, false));
                boolean handled = waitingBlock(attempt.catchBody(), jumps, depth);
                if (handled) leave(end, outer);
                completes |= handled;
                locals.remove(attempt.errorName());
            } else {
                completes = waitingBlock(attempt.body(), jumps, depth);
                if (completes) leave(end, outer);
            }
            if (cleans != null) {
                int cleaned = labels++;
                region = outer;
                label(cleans.handler);
                line("if (" + CLEANUP + "skipped(" + cleans.name("pending") + ")) { pc = " + cleaned + "; continue; }");
                Region cleaning = region(Region.Kind.CLEANING, outer);
                cleaning.cleans = cleans;
                enter(cleaning);
                // Cleanup cannot leave through a loop around it.
                if (!waitingBlock(attempt.finallyBody(), null, depth)) throw unsupported("finally never ends");
                jump(cleaned);
                region = outer;
                label(cleaned);
                line("if (" + cleans.name("pending") + " != null) throw raise(" + cleans.name("pending") + ");");
                for (var exit : cleans.exits.entrySet()) {
                    line("if (" + cleans.name("after") + " == " + exit.getKey() + ") {");
                    leave(exit.getKey(), exit.getValue());
                    line("}");
                }
                line("throw new IllegalStateException(\"a finally block ended without a place to go\");");
            }
            guarded--;
            region = outer;
            if (completes) label(end);
            return completes;
        }
        private Region region(Region.Kind kind, Region outer) {
            Region added = new Region(regions.size() + 1, kind, outer, kind == Region.Kind.CLEANING ? 0 : labels++);
            regions.add(added);
            return added;
        }
        /** Finds the `catch` or `finally` for a failure, from the innermost `try` outwards. */
        String handlers() {
            StringBuilder out = new StringBuilder("""
                            @Override protected Object failed(Throwable failure) throws Exception {
                                caught(failure);
                                return turn(null);
                            }
                            private void caught(Throwable failure) throws Exception {
                                int region = switch (pc) {
                    """);
            for (Region each : regions) {
                String at = String.join(", ", places.entrySet().stream().filter(place -> place.getValue() == each)
                        .map(place -> place.getKey().toString()).toList());
                if (!at.isEmpty()) out.append("                case ").append(at).append(" -> ").append(each.number).append(";\n");
            }
            out.append("                default -> 0;\n            };\n            while (true) switch (region) {\n");
            for (Region each : regions) {
                out.append("                case ").append(each.number).append(" -> {\n                    ");
                switch (each.kind) {
                    case CATCH -> out.append("if (failure instanceof dev.oreslang.runtime.GuestOrdinaryThrow thrown && ").append(CLEANUP)
                            .append("catches(thrown)) { ").append(each.name("caught")).append(" = thrown; pc = ").append(each.handler).append("; return; }");
                    case FINALLY -> out.append(each.name("pending")).append(" = failure; pc = ").append(each.handler).append("; return;");
                    case CLEANING -> out.append("failure = combined(").append(each.cleans.name("pending")).append(", failure);");
                }
                out.append('\n');
                if (each.kind != Region.Kind.FINALLY) out.append("                    region = ").append(each.outer == null ? 0 : each.outer.number).append(";\n");
                out.append("                }\n");
            }
            return out.append("                default -> throw raise(failure);\n            }\n        }\n").toString();
        }
        /** Waits for the operand, which then is in {@code in}. */
        private Type await(Ast.AwaitExpr await, int depth) {
            if (await.coreAdapter()) throw unsupported("unsupported core await adapter");
            Value value = expression(settled(await.expression(), depth), false, depth, null, true);
            // `await spawn A()` goes on once the actor has started.
            if (value.type.kind == Kind.ACTOR) value = new Value(future(value.type), "await(" + value.code + ".readyRef())", ValueMode.OWNER);
            if (value.type.kind != Kind.FUTURE) throw unsupported("await of a value");
            int next = labels++;
            line("pc = " + next + "; return " + value.code + ";");
            label(next);
            return value.type.element;
        }
        private String resumed(Type type) { return "((" + boxedType(type) + ") in)"; }
        private static Ast.Expr written(Ast.Expr value) {
            return value instanceof Ast.RuntimeCallExpr op && op.operation().equals("$binding_transfer") ? op.arguments().getFirst() : value;
        }
        private void returned(Ast.Expr result, int depth) {
            if (function.result.kind == Kind.TASK) {
                if (guarded != 0 || !(result instanceof Ast.TaskExpr task))
                    throw unsupported("expected a directly returned task outside cleanup");
                line("return " + returnedTask(task, depth) + ";");
                return;
            }
            if (result instanceof Ast.MatchExpr choice) {
                // Each arm returns, so a call in an arm is a tail call like any other.
                match(choice.subject(), valueArms(choice), depth, arm -> {
                    if (arm.type != null) require(function.result, type(callable.module, arm.type));
                    prefix(arm, depth);
                    returned(arm.value, depth + 1);
                    return false;
                });
                return;
            }
            if (fields == null && emitSelfTail(result, depth)) return;
            line("return " + result(result, depth).code + ";");
        }
        /** Only capture plain values or an explicit transfer. A call, field
         * access or other computation belongs to the child, so evaluating
         * such an expression while building its frame would change timing. */
        private String returnedTask(Ast.TaskExpr task, int depth) {
            if (task.domain() != Ast.ExecutionDomain.CPU || task.legacyNb()
                    || task.typedDefaultSelectI64() || task.typedCountedSelectI64()
                    || task.body().size() != 1 || !(task.body().getFirst() instanceof Ast.ReturnStmt ret)
                    || !(ret.value() instanceof Ast.CallExpr call) || call.origin() != Ast.CallOrigin.DIRECT
                    || call.typeArgumentsPresent() || !(call.callee() instanceof Ast.NameExpr name)
                    || locals.containsKey(name.name())) throw unsupported("task needs one direct call");
            Callable target = function(callable.module, name.name(), call.arguments().size(), false);
            if (!target.function.suspends()) throw unsupported("task requires a suspending child");
            Code code = lowerWaiting(target);
            require(function.result.element, code.result);
            if (task.payloadType() != null) require(code.result, type(callable.module, task.payloadType()));
            Ast.Program program = graph.build().units().get(callable.module.unit()).program();
            var admission = Ast.CheckedTaskCaptures.require(program, task,
                    Ast.CheckedTaskCaptures.requireProgramEpoch(program));
            var admitted = admission.captureTransfers();
            Set<String> used = new HashSet<>();
            List<Value> captures = new ArrayList<>();
            for (int i = 0; i < code.params.size(); i++) {
                Ast.Expr capture = call.arguments().get(i);
                boolean transfer = false;
                Ast.Expr input = capture;
                if (capture instanceof Ast.RuntimeCallExpr op && op.operation().equals("take")
                        && op.arguments().size() == 1) {
                    input = op.arguments().getFirst();
                    transfer = true;
                }
                if (input instanceof Ast.NameExpr local) {
                    var mode = transfer ? Ast.TaskCaptureTransfer.MOVE : Ast.TaskCaptureTransfer.COPY;
                    if (admitted.get(local.name()) != mode) throw unsupported("unproven task capture");
                    used.add(local.name());
                } else if (!(capture instanceof Ast.LiteralExpr)) throw unsupported("task needs a simple capture");
                Type expected = code.params.get(i);
                Value value = expression(capture, false, depth + 1, expected);
                require(expected, value.type);
                if (target.parameters().get(i).type().isBorrow()
                        || !scalar(expected) && !(transfer && value.mode == ValueMode.OWNER && expected.kind == Kind.NOMINAL))
                    throw unsupported("task capture requires a scalar or a transferred owner");
                captures.add(value);
            }
            if (!used.equals(admitted.keySet())) throw unsupported("unlowered task capture");
            // Java evaluates every constructor argument (including Slot.take)
            // before startTask can publish the frame to another carrier.
            return "host.startTask(" + frameCode(code, join(captures)) + ")";
        }

        private Value result(Ast.Expr result, int depth) {
            // `return x` hands an owned x over, like `return take! x`.
            Value value = function.resultMode == ValueMode.OWNER && ownedName(result)
                    ? stored(result, depth, function.result)
                    : expression(result, guarded == 0, depth, function.result);
            require(function.result, value.type);
            if (value.type.reference() && value.mode != function.resultMode)
                throw unsupported("returned reference has the wrong ownership mode");
            return value;
        }
        /** @return whether execution can go on after the statement. */
        private boolean attempt(Ast.TryStmt attempt, int depth) {
            boolean cleans = !attempt.finallyBody().isEmpty();
            String pending = "pending" + nextLocal++;
            if (cleans) { line("Throwable " + pending + " = null;"); line("try {"); guarded++; }
            boolean reachesEnd;
            if (attempt.hasCatch()) {
                if (locals.containsKey(attempt.errorName())) throw unsupported("catch binder hides a local");
                line("try {");
                guarded++;
                reachesEnd = scoped(attempt.body(), depth);
                guarded--;
                String error = "caught" + nextLocal++;
                line("} catch (dev.oreslang.runtime.GuestOrdinaryThrow " + error + ") {");
                line("if (!" + CLEANUP + "catches(" + error + ")) throw " + error + ";");
                locals.put(attempt.errorName(), new Local(ERROR, error + ".error()", false, false, false));
                reachesEnd |= scoped(attempt.catchBody(), depth);
                locals.remove(attempt.errorName());
                line("}");
            } else reachesEnd = scoped(attempt.body(), depth);
            if (!cleans) return reachesEnd;
            String failure = "failure" + nextLocal++;
            line("} catch (RuntimeException | Error " + failure + ") { " + pending + " = " + failure + "; throw " + failure + "; }");
            line("finally { if (!" + CLEANUP + "skipped(" + pending + ")) {");
            line("try {");
            // Cleanup cannot leave through a loop around it.
            int loops = loopDepth;
            loopDepth = 0;
            if (!scoped(attempt.finallyBody(), depth)) throw unsupported("finally never ends");
            loopDepth = loops;
            line("} catch (RuntimeException | Error " + failure + ") { throw " + CLEANUP + "failed(" + pending + ", " + failure + "); }");
            line("} }");
            guarded--;
            return reachesEnd;
        }

        /** An arm of a statement match, which has no value, or of a value match. */
        private record Arm(Ast.Pattern pattern, Ast.Expr guard, List<Ast.Stmt> body, Ast.Expr value, Ast.TypeRef type) {
            boolean fallback() {
                return guard == null && (pattern instanceof Ast.WildcardPattern || pattern instanceof Ast.BindingPattern);
            }
        }
        private static List<Arm> valueArms(Ast.MatchExpr choice) {
            return choice.arms().stream().map(arm -> new Arm(arm.pattern(), arm.guard(), arm.prefixStatements(),
                    arm.value(), arm.resultType() == null ? choice.resultType() : arm.resultType())).toList();
        }
        /** The statements before an arm's value. They cannot leave through a loop around the match. */
        private void prefix(Arm arm, int depth) {
            int loops = loopDepth;
            loopDepth = 0;
            if (!block(arm.body, depth)) throw unsupported("match arm never gives its value");
            loopDepth = loops;
        }
        /**
         * Tests the arms in order. {@code body} lowers an arm in the scope of its names.
         * @return whether execution can go on after the match.
         */
        private boolean match(Ast.Expr subjectExpr, List<Arm> arms, int depth, Predicate<Arm> body) {
            Value subject = expression(subjectExpr, false, depth);
            if (subject.type == VOID) throw unsupported("match on a void value");
            String label = "match" + nextLocal++, value = "v" + nextLocal++;
            line(label + ": {");
            line(javaType(subject.type) + " " + value + " = " + subject.code + ";");
            boolean completes = false, covered = false;
            for (Arm arm : arms) {
                if (covered) throw unsupported("match arm after one that always matches");
                Set<String> prior = Set.copyOf(locals.keySet());
                List<String> tests = new ArrayList<>(), names = new ArrayList<>();
                pattern(arm.pattern, new Value(subject.type, value, subject.mode), arm.guard != null, tests, names);
                line(tests.isEmpty() ? "{" : "if (" + String.join(" && ", tests) + ") {");
                names.forEach(this::line);
                if (arm.guard != null) {
                    Value guard = expression(arm.guard, false, depth + 1); require(BOOL, guard.type);
                    line("if (" + guard.code + ") {");
                }
                covered = tests.isEmpty() && arm.guard == null;
                if (body.test(arm)) { completes = true; if (!covered) line("break " + label + ";"); }
                line(arm.guard != null ? "} }" : "}");
                locals.keySet().retainAll(prior);
            }
            // The checker has proved that one arm matches.
            if (!covered) line("throw new IllegalStateException(\"no match arm accepts the value\");");
            line("}");
            return completes;
        }
        /** Adds the tests for {@code pattern}, and the declarations of the names it binds. */
        private void pattern(Ast.Pattern pattern, Value value, boolean guarded, List<String> tests, List<String> names) {
            switch (pattern) {
                case Ast.WildcardPattern any -> { }
                case Ast.LiteralPattern literal -> {
                    Value wanted = expression(new Ast.LiteralExpr(literal.value()), false, 0);
                    require(wanted.type, value.type);
                    tests.add(value.type == TEXT ? "(" + value.code + ").equals(" + wanted.code + ")"
                            : value.code + " == " + wanted.code);
                }
                case Ast.BindingPattern binding -> {
                    if (locals.containsKey(binding.name()) || Set.of("Some", "None", "Ok", "Err").contains(binding.name()))
                        throw unsupported("match name hides a local or a constructor");
                    String name = "v" + nextLocal++;
                    // A match on a value of its own gives the arm the object; a match on a local lends it.
                    boolean slot = value.mode == ValueMode.OWNER;
                    if (slot && guarded) throw unsupported("guard on an owned object");
                    String java = slot ? "Slot<" + javaType(value.type) + ">" : javaType(value.type);
                    if (namesAreFields) fields.add(java + " " + name);
                    names.add((namesAreFields ? "" : java + " ") + name + " = "
                            + (slot ? "new Slot<>(" + value.code + ")" : value.code) + ";");
                    locals.put(binding.name(), new Local(value.type, name, slot, false, false));
                }
                case Ast.ConstructorPattern sum -> {
                    String test = switch (sum.constructor()) {
                        case "Some", "None" -> value.type.kind == Kind.OPTION ? "present" : null;
                        case "Ok", "Err" -> value.type.kind == Kind.RESULT ? "success" : null;
                        default -> null;
                    };
                    if (test == null) throw unsupported("unsupported constructor pattern " + sum.constructor());
                    boolean holds = Set.of("Some", "Ok").contains(sum.constructor()), error = sum.constructor().equals("Err");
                    if (sum.arguments().size() != (sum.constructor().equals("None") ? 0 : 1))
                        throw unsupported("constructor pattern arity");
                    tests.add((holds ? "" : "!") + value.code + "." + test);
                    if (sum.arguments().isEmpty()) return;
                    Type payload = error ? value.type.error : value.type.element;
                    ValueMode mode = !payload.reference() ? ValueMode.COPY
                            : value.mode == ValueMode.OWNER ? ValueMode.OWNER : ValueMode.BORROW;
                    pattern(sum.arguments().getFirst(), new Value(payload, value.code + "." + (error ? "error" : "value"), mode),
                            guarded, tests, names);
                }
                default -> throw unsupported("unsupported pattern " + pattern.getClass().getSimpleName());
            }
        }
        /** Yields the value of an arm or a try body out of the Java expression around it. */
        private Type give(Ast.Expr given, Type[] result, int depth) {
            Value value = expression(given, false, depth, result[0]);
            if (result[0] == null) result[0] = value.type;
            require(result[0], value.type);
            if (value.type == VOID) throw unsupported("value block without a value");
            if (value.type.reference() && value.mode != ValueMode.OWNER)
                throw unsupported("value block needs an owned object");
            String name = "v" + nextLocal++;
            line(javaType(result[0]) + " " + name + " = " + value.code + ";");
            line("yield " + name + ";");
            return value.type;
        }
        /** The last statements of the try values around the current statement, with the type each must give. */
        private final Map<Ast.ExprStmt, Type[]> tryValues = new IdentityHashMap<>();
        private Value tryValue(Ast.TryExpr tried, int depth, Type expected) {
            Type[] result = {expected};
            int start = java.length(), loops = loopDepth;
            tried.results().forEach(last -> tryValues.put(last, result));
            loopDepth = 0;
            if (attempt(tried.attempt(), depth)) throw unsupported("try body never gives its value");
            loopDepth = loops;
            tried.results().forEach(tryValues::remove);
            String code = switched(result[0], start);
            return new Value(result[0], code, mode(result[0]));
        }
        private final Map<Object, Boolean> containsTry = new IdentityHashMap<>();
        private boolean containsTry(Object node) {
            if (node instanceof Ast.TryExpr || node instanceof Ast.TryStmt) return true;
            if (node instanceof Ast.LambdaExpr || node instanceof Ast.TaskExpr) return false;
            Boolean known = containsTry.get(node);
            if (known == null) {
                known = SealedActorState.children(node).stream().anyMatch(this::containsTry);
                containsTry.put(node, known);
            }
            return known;
        }
        /** The parts of {@code expr} that Java holds on its operand stack while it computes the next one. */
        private static List<Ast.Expr> operands(Ast.Expr expr) {
            return switch (expr) {
                case Ast.BinaryExpr binary when !Set.of("&&", "||").contains(binary.operator()) ->
                        List.of(binary.left(), binary.right());
                case Ast.CallExpr call -> call.arguments();
                case Ast.NewExpr fresh -> fresh.arguments();
                default -> List.of();
            };
        }
        /**
         * javac (at least up to 27) crashes on a switch expression that contains a try while a long
         * is on the operand stack. So what comes before such an operand goes into a variable first.
         */
        private boolean spills(Ast.Expr expr) {
            List<Ast.Expr> operands = operands(expr);
            return operands.size() > 1 && operands.subList(1, operands.size()).stream().anyMatch(this::containsTry);
        }
        private Value spilled(Ast.Expr expr, int depth, Type expected) {
            if (expr instanceof Ast.CallExpr call && call.callee() instanceof Ast.MemberExpr member
                    && !(member.receiver() instanceof Ast.NameExpr)) throw unsupported("try value after another operand; bind it first");
            int start = java.length(), last = 0;
            List<Ast.Expr> operands = new ArrayList<>(operands(expr));
            for (int i = 1; i < operands.size(); i++) if (containsTry(operands.get(i))) last = i;
            List<String> names = new ArrayList<>();
            for (int i = 0; i <= last; i++) {
                Ast.Expr operand = operands.get(i);
                // A name of an object is only a reference, which may wait on the stack.
                if (operand instanceof Ast.RuntimeCallExpr of && of.arguments().size() == 1
                        && of.arguments().getFirst() instanceof Ast.NameExpr inner && reference(inner)) continue;
                if (operand instanceof Ast.NameExpr name && reference(name)) continue;
                Value value = expression(operand, false, depth + 1);
                boolean owned = value.mode == ValueMode.OWNER;
                if (value.type == VOID || value.type.reference() && !owned)
                    throw unsupported("try value after another operand; bind it first");
                String name = "$spilled" + nextLocal, code = "v" + nextLocal++, type = javaType(value.type);
                line(owned ? "Slot<" + type + "> " + code + " = new Slot<>(" + value.code + ");"
                        : type + " " + code + " = " + value.code + ";");
                locals.put(name, new Local(value.type, code, owned, false, false));
                names.add(name);
                operands.set(i, owned ? new Ast.RuntimeCallExpr("take", List.of(new Ast.NameExpr(name))) : new Ast.NameExpr(name));
            }
            Value value = expression(switch (expr) {
                case Ast.BinaryExpr binary -> new Ast.BinaryExpr(binary.operator(), operands.get(0), operands.get(1));
                case Ast.CallExpr call -> new Ast.CallExpr(call.callee(), call.typeArguments(), call.typeArgumentsPresent(),
                        operands, call.origin());
                default -> ((Ast.NewExpr) expr).with(operands);
            }, false, depth + 1, expected);
            locals.keySet().removeAll(names);
            // A call without a value is a statement, so its variables can stand before it.
            if (value.type == VOID) return value;
            line("yield " + value.code + ";");
            String code = switched(value.type, start);
            return new Value(value.type, code, value.mode);
        }
        private boolean reference(Ast.NameExpr name) {
            return !locals.containsKey(name.name()) || local(name.name()).type.reference();
        }
        /** The lines since {@code start}, which yield a value, as one Java expression. Its type is written out, so that Java can choose an overload by it. */
        private String switched(Type type, int start) {
            String code = "((" + javaType(type) + ") (switch (0) { default -> {\n" + java.substring(start) + "            } }))";
            java.setLength(start);
            return code;
        }
        /** A match that gives a value, as one Java expression, so that what stands before it runs first. */
        private Value matchValue(Ast.MatchExpr choice, int depth, Type expected) {
            Type[] result = {choice.resultType() == null ? expected : type(callable.module, choice.resultType())};
            int start = java.length();
            match(choice.subject(), valueArms(choice), depth, arm -> {
                prefix(arm, depth);
                Type given = give(arm.value, result, depth + 1);
                if (arm.type != null) require(type(callable.module, arm.type), given);
                return false;
            });
            String code = switched(result[0], start);
            return new Value(result[0], code, mode(result[0]));
        }
        /** @return whether the loop can end, other than by leaving the function. */
        private boolean whileLoop(Ast.Expr condition, List<Ast.Stmt> body, int depth) {
            boolean endless = condition instanceof Ast.LiteralExpr literal && Boolean.TRUE.equals(literal.value());
            Value test = expression(condition, false, depth); require(BOOL, test.type);
            line("while (" + (endless ? "true" : loopTest(condition, test)) + ") {");
            boolean leaves = loopBody(body, depth);
            line("}");
            return !endless || leaves;
        }
        /** @return whether the body has a `break` that can run. */
        private boolean loopBody(List<Ast.Stmt> body, int depth) {
            boolean outer = leavesLoop;
            leavesLoop = false;
            loopDepth++;
            scoped(body, depth);
            loopDepth--;
            boolean leaves = leavesLoop;
            leavesLoop = outer;
            return leaves;
        }
        private static String loopTest(Ast.Expr condition, Value test) {
            return constant(condition) ? "holds(" + test.code + ")" : test.code;
        }
        private static boolean constant(Ast.Expr expr) {
            return expr instanceof Ast.LiteralExpr
                    || expr instanceof Ast.UnaryExpr unary && constant(unary.operand())
                    || expr instanceof Ast.BinaryExpr binary && constant(binary.left()) && constant(binary.right())
                    || expr instanceof Ast.ConditionalExpr choice && constant(choice.condition())
                            && constant(choice.whenTrue()) && constant(choice.whenFalse());
        }
        private boolean emitSelfTail(Ast.Expr expr, int depth) {
            // The next turn of the tail loop would be outside the `try`.
            if (guarded > 0) return false;
            if (!(expr instanceof Ast.CallExpr call) || call.typeArgumentsPresent()
                    || call.origin() != Ast.CallOrigin.DIRECT || call.arguments().size() != function.params.size()) return false;
            boolean direct = callable.function != null && call.callee() instanceof Ast.NameExpr name
                    && !locals.containsKey(name.name()) && name.name().equals(callable.name());
            boolean sameReceiver = callable.instance() && call.callee() instanceof Ast.MemberExpr member
                    && member.receiver() instanceof Ast.NameExpr name && name.name().equals("self")
                    && member.member().equals(callable.name());
            if (!direct && !sameReceiver) return false;
            selfTail = true;
            List<String> temps = new ArrayList<>();
            for (int index = 0; index < function.params.size(); index++) {
                Ast.Param formal = callable.parameters().get(index);
                Type expected = function.params.get(index);
                Value value = expression(call.arguments().get(index), false, depth + 1, expected);
                require(expected, value.type);
                if (formal.consuming() && value.type.reference() && value.mode != ValueMode.OWNER)
                    throw unsupported("tail call requires an owned argument");
                if (lentWritable(formal, value)) writablePlace(call.arguments().get(index));
                String temp = "tailArgument" + nextLocal++;
                line(javaType(expected) + " " + temp + " = " + value.code + ";");
                temps.add(temp);
            }
            for (int index = 0; index < temps.size(); index++) line("argument" + index + " = " + temps.get(index) + ";");
            line("continue tailLoop;");
            return true;
        }

        private boolean scoped(List<Ast.Stmt> body, int depth) {
            boolean outer = kept;
            kept = false;
            try { return nested(body, depth); } finally { kept = outer; }
        }
        private boolean nested(List<Ast.Stmt> body, int depth) {
            Set<String> prior = Set.copyOf(locals.keySet());
            boolean completes = block(body, depth);
            locals.keySet().retainAll(prior);
            return completes;
        }
        /** A name that stands for a local with a slot of its own. */
        private boolean ownedName(Ast.Expr expr) {
            return expr instanceof Ast.NameExpr name && locals.containsKey(name.name()) && local(name.name()).slot;
        }
        /** The value for a binding, a set or a return: a plain name gives its object away, `<-` and a name lend it. */
        private Value stored(Ast.Expr expr, int depth, Type expected) {
            if (!ownedName(expr)) return expression(expr, false, depth, expected);
            Local local = local(((Ast.NameExpr)expr).name());
            return new Value(local.type, local.code + ".take()", ValueMode.OWNER);
        }

        private void assignment(Ast.AssignExpr assign, int depth) {
            Value value = stored(assign.value(), depth, null);
            if (assign.target() instanceof Ast.NameExpr name) {
                Local local = local(name.name()); require(local.type, value.type);
                if (!local.rebind) throw unsupported("assignment to fixed binding");
                if (local.slot) {
                    if (value.mode != ValueMode.OWNER && value.mode != ValueMode.BORROW)
                        throw unsupported("assignment needs an owned or lent value");
                    line(local.code + (value.mode == ValueMode.OWNER ? ".set(" : ".lend(") + value.code + ");");
                } else {
                    if (local.type.reference()) throw unsupported("assignment through borrowed local");
                    line(local.code + " = " + value.code + ";");
                }
            } else if (guardedField(assign.target()) instanceof Ast.FieldDecl field) {
                Value place = guardedState(field, "set"); require(place.type, value.type);
                line(place.code + ", " + value.code + ");");
            } else if (assign.target() instanceof Ast.MemberExpr access) {
                Value owner = writablePlace(access.receiver());
                if (owner.type.kind != Kind.NOMINAL) throw unsupported("field assignment requires writable nominal owner");
                Field field = field(owner.type.nominal, access.member()); require(field.type, value.type);
                boolean init = callable.constructor != null && access.receiver() instanceof Ast.NameExpr name
                        && name.name().equals("self");
                if (init && !initializedFields.add(access.member()) && field.source.bindingKind() != Ast.BindingKind.LET)
                    throw unsupported("duplicate fixed field initialization");
                if (!init && field.source.bindingKind() != Ast.BindingKind.LET) throw unsupported("assignment to fixed field");
                if (field.type.reference() && value.mode != ValueMode.OWNER) throw unsupported("field assignment needs an owned replacement");
                line("(" + owner.code + ")." + field.name + " = " + value.code + ";");
            } else if (assign.target() instanceof Ast.IndexExpr index) {
                Value owner = writablePlace(index.receiver());
                if (owner.type.kind != Kind.ARRAY) throw unsupported("indexed assignment requires an owned array");
                Value position = expression(index.index(), false, depth + 1);
                require(INT, position.type);
                require(owner.type.element, value.type);
                if (value.type.reference() && value.mode != ValueMode.OWNER)
                    throw unsupported("indexed replacement requires an owned element");
                line("(" + owner.code + ").set(Math.toIntExact(" + position.code + "), " + value.code + ");");
            } else throw unsupported("unsupported assignment target");
        }
        /** A field of the actor's state that a guard in place uses, or null. Only a lowered guard can name one. */
        private Ast.FieldDecl guardedField(Ast.Expr place) {
            if (!ownsState(callable.owner) || !(place instanceof Ast.MemberExpr member) || !SealedActorState.isHidden(member.member())
                    || !(member.receiver() instanceof Ast.NameExpr name) || !name.name().equals("self")) return null;
            return callable.owner.ast.fields().stream().filter(field -> field.name().equals(member.member())).findFirst()
                    .orElseThrow(() -> unsupported("unknown state field"));
        }
        private Value guardedState(Ast.FieldDecl field, String access) {
            Type type = type(callable.module, field.type());
            return copy(type, local("self").read() + ".state()." + access + (type == TEXT ? "String" : type == INT ? "Int" : "Bool")
                    + "(" + StaticJavaAotSupport.quote(SealedActorState.sourceName(field.name())));
        }
        private Value writablePlace(Ast.Expr expr) {
            if (expr instanceof Ast.UnaryExpr unary && unary.operator().equals("&mut"))
                return writablePlace(unary.operand());
            if (expr instanceof Ast.RuntimeCallExpr borrow && borrow.operation().equals("borrow")
                    && borrow.arguments().size() == 1) return writablePlace(borrow.arguments().getFirst());
            if (expr instanceof Ast.NameExpr name) {
                Local local = local(name.name());
                if (!local.writable) throw unsupported("field assignment requires writable owner");
                return new Value(local.type, local.slot ? local.code + ".own()" : local.code, ValueMode.MUT_BORROW);
            }
            if (expr instanceof Ast.MemberExpr member) {
                Value receiver = writablePlace(member.receiver());
                if (receiver.type.kind != Kind.NOMINAL) throw unsupported("writable projection needs a nominal owner");
                Field field = field(receiver.type.nominal, member.member());
                if (!field.source.mutableReferent() || !field.type.reference())
                    throw unsupported("readonly field projection");
                if (callable.constructor != null && member.receiver() instanceof Ast.NameExpr name
                        && name.name().equals("self") && !initializedFields.contains(member.member()))
                    throw unsupported("write through an uninitialized field");
                return new Value(field.type, "(" + receiver.code + ")." + field.name, ValueMode.MUT_BORROW);
            }
            if (expr instanceof Ast.IndexExpr index) {
                Value collection = writablePlace(index.receiver());
                if (collection.type.kind != Kind.ARRAY || !collection.type.element.reference())
                    throw unsupported("exclusive indexed projection requires mutable array of references");
                Value position = expression(index.index(), false, 0);
                require(INT, position.type);
                return new Value(collection.type.element, "(" + collection.code + ").get(Math.toIntExact("
                        + position.code + "))", ValueMode.MUT_BORROW);
            }
            throw unsupported("unsupported writable place");
        }

        private Field field(ClassId klass, String name) {
            Field field = layout(klass).fields.get(name);
            if (field == null || field.source.visibility() != Ast.Visibility.PUBLIC && !klass.equals(callable.owner))
                throw unsupported("unavailable nominal field " + name);
            return field;
        }

        private Value expression(Ast.Expr expr, boolean tail, int depth) {
            return expression(expr, tail, depth, null);
        }

        private Value expression(Ast.Expr expr, boolean tail, int depth, Type expected) {
            return expression(expr, tail, depth, expected, false);
        }

        private Value expression(Ast.Expr expr, boolean tail, int depth, Type expected, boolean directlyAwaited) {
            if (depth > MAX_DEPTH) throw unsupported("expression nesting budget");
            if (expr instanceof Ast.NameExpr n) {
                if (n.name().equals("None") && !locals.containsKey("None") && expected != null
                        && expected.kind == Kind.OPTION)
                    return new Value(expected, "Maybe.<" + boxedType(expected.element) + ">none()", mode(expected));
                if (callable.constructor != null && n.name().equals("self")
                        && !initializedFields.equals(layout(callable.owner).fields.keySet()))
                    throw unsupported("use of incomplete constructor self");
                Local local = local(n.name());
                return new Value(local.type, local.read(), local.type.reference() ? ValueMode.BORROW : ValueMode.COPY);
            }
            if (expr instanceof Ast.LiteralExpr literal) {
                Object value = literal.value();
                if (value instanceof String s) return copy(TEXT, StaticJavaAotSupport.quote(s));
                if (value instanceof Long l) return copy(INT, l + "L");
                if (value instanceof Boolean b) return copy(BOOL, b.toString());
            }
            if (expr instanceof Ast.RuntimeCallExpr op && op.arguments().size() == 1) {
                // A compiled program has no list of permitted names yet, so it may not read one.
                if (op.operation().equals(FileConstants.ENVIRONMENT))
                    throw unsupported("a constant that reads the environment");
                // `set a <- b`. What the arrow does with b follows from its type.
                if (op.operation().equals("$binding_transfer"))
                    return expression(op.arguments().getFirst(), false, depth + 1, expected);
                if (op.operation().equals("copy") || op.operation().equals("copy!!")) {
                    Value value = expression(op.arguments().getFirst(), false, depth + 1, expected);
                    if (!scalar(value.type)) throw unsupported("copy of an object");
                    return value;
                }
                if (op.operation().equals("take") && op.arguments().getFirst() instanceof Ast.NameExpr n) {
                    Local local = local(n.name());
                    // A string or a scalar is a value. The ownership check has refused later reads.
                    if (scalar(local.type) || local.type.kind == Kind.ACTOR) return copy(local.type, local.code);
                    if (!local.slot) throw unsupported("take requires an owning local slot");
                    return new Value(local.type, local.code + ".take()", ValueMode.OWNER);
                }
                if (op.operation().equals("borrow")) {
                    Value value = expression(op.arguments().getFirst(), false, depth + 1);
                    if (value.type.kind == Kind.SHARED || scalar(value.type)) return value;
                    if (!value.type.reference() || value.mode != ValueMode.BORROW) throw unsupported("borrow requires a live reference");
                    return value;
                }
                if (op.operation().equals("share")) {
                    Value value = expression(op.arguments().getFirst(), false, depth + 1);
                    if (value.type.kind == Kind.SHARED) return value;
                    if (value.mode != ValueMode.OWNER || !frozenMarker(value.type)
                            || !(op.arguments().getFirst() instanceof Ast.NewExpr))
                        throw unsupported("only fresh immutable nominal marker sharing");
                    return copy(shared(value.type), "new SharedRef<>(" + value.code + ")");
                }
            }
            if (spills(expr)) return spilled(expr, depth, expected);
            if (spawns != null && expr instanceof Ast.RuntimeCallExpr op) return actorOperation(op, depth);
            if (expr instanceof Ast.BinaryExpr binary) return binary(binary, depth);
            if (expr instanceof Ast.MatchExpr choice) return matchValue(choice, depth + 1, expected);
            if (expr instanceof Ast.TryExpr tried) return tryValue(tried, depth + 1, expected);
            if (expr instanceof Ast.ConditionalExpr choice) {
                Value test = expression(choice.condition(), false, depth + 1); require(BOOL, test.type);
                Value yes = expression(choice.whenTrue(), false, depth + 1, expected);
                Value no = expression(choice.whenFalse(), false, depth + 1, expected);
                require(yes.type, no.type);
                if (!scalar(yes.type)) throw unsupported("conditional value of an object");
                return copy(yes.type, "((" + test.code + ") ? (" + yes.code + ") : (" + no.code + "))");
            }
            if (expr instanceof Ast.UnaryExpr unary) {
                if (unary.operator().equals("&mut")) return writablePlace(unary.operand());
                Value value = expression(unary.operand(), false, depth + 1);
                return switch (unary.operator()) {
                    case "!" -> { require(BOOL, value.type); yield copy(BOOL, "!(" + value.code + ")"); }
                    case "-" -> { require(INT, value.type); yield copy(INT, ARITHMETIC + "negate(" + value.code + ")"); }
                    default -> throw unsupported("unsupported unary operator");
                };
            }
            if (guardedField(expr) instanceof Ast.FieldDecl field) {
                Value place = guardedState(field, "get");
                return copy(place.type, place.code + ")");
            }
            if (expr instanceof Ast.MemberExpr member) {
                Value receiver = expression(member.receiver(), false, depth + 1);
                if (receiver.type.kind == Kind.NOMINAL) {
                    if (callable.constructor != null && member.receiver() instanceof Ast.NameExpr n && n.name().equals("self")
                            && !initializedFields.contains(member.member())) throw unsupported("read of uninitialized field");
                    Field field = field(receiver.type.nominal, member.member());
                    if (receiver.mode == ValueMode.OWNER && field.type.reference())
                        throw unsupported("borrow from temporary owning receiver");
                    return new Value(field.type, "(" + receiver.code + ")." + field.name,
                            field.type.reference() ? ValueMode.BORROW : ValueMode.COPY);
                }
                if (receiver.type.kind == Kind.ACTOR && member.member().equals("outputs"))
                    return copy(new Type(Kind.OUTPUT_STREAM, null, receiver.type.element), receiver.code + ".outputs()");
                if (receiver.type.kind == Kind.OUTPUT_STEP) {
                    if (member.member().equals("done")) return copy(BOOL, receiver.code + ".done()");
                    if (member.member().equals("value"))
                        return copy(option(new Type(Kind.OUTPUT, null, receiver.type.element)), "outputValue(" + receiver.code + ")");
                }
                boolean envelope = receiver.type.kind == Kind.MAIL || receiver.type.kind == Kind.OUTPUT;
                if (envelope && member.member().equals("value"))
                    return copy(receiver.type.element, "((" + boxedType(receiver.type.element) + ") " + receiver.code + ".value())");
                if (envelope && member.member().equals("sequence"))
                    return copy(INT, receiver.code + ".sequence()");
                if (receiver.type.kind == Kind.ERROR && member.member().equals("message"))
                    return copy(TEXT, "(" + receiver.code + ").message()");
                if (receiver.type.kind == Kind.ARRAY && Set.of("size", "length").contains(member.member()))
                    return copy(INT, "(long)(" + receiver.code + ").size()");
                if (receiver.type == TEXT && member.member().equals("length"))
                    return copy(INT, "(long)(" + receiver.code + ").codePoints().count()");
                if (actorDemand != null && (receiver.type == SERVER || receiver.type == HANDLER || receiver.type == EXCHANGE))
                    return httpProperty(receiver, member.member());
                throw unsupported("unsupported member " + member.member());
            }
            if (expr instanceof Ast.ListExpr list && list.explicitArrayConstructor()) {
                List<Value> values = list.elements().stream().map(item -> expression(item, false, depth + 1)).toList();
                if (values.isEmpty()) throw unsupported("empty array requires explicit element type");
                Type element = values.getFirst().type;
                for (Value value : values) {
                    require(element, value.type);
                    if (element.reference() && value.mode != ValueMode.OWNER) throw unsupported("array insertion needs an owned element");
                }
                return new Value(array(element), "new ArrayList<>(List.of(" + join(values) + "))", ValueMode.OWNER);
            }
            if (expr instanceof Ast.IndexExpr index) {
                return element(expression(index.receiver(), false, depth + 1),
                        expression(index.index(), false, depth + 1));
            }
            if (expr instanceof Ast.NewExpr fresh) {
                Type type = type(callable.module, fresh.type());
                if (type.kind == Kind.ARRAY && fresh.arguments().isEmpty())
                    return new Value(type, "new ArrayList<>()", ValueMode.OWNER);
                if (type.kind != Kind.NOMINAL) throw unsupported("unsupported constructor");
                ClassId klass = type.nominal;
                var constructor = klass.ast.constructor();
                if (constructor == null) {
                    List<Field> fields = layout(klass).fields.values().stream()
                            .filter(field -> field.source.initializer() == null).toList();
                    if (fields.size() != fresh.arguments().size()) throw unsupported("positional constructor arity");
                    List<Value> values = new ArrayList<>();
                    for (int i = 0; i < fields.size(); i++) {
                        Value value = expression(fresh.arguments().get(i), false, depth + 1, fields.get(i).type);
                        require(fields.get(i).type, value.type);
                        if (value.type.reference() && value.mode != ValueMode.OWNER)
                            throw unsupported("positional constructor requires owned field");
                        values.add(value);
                    }
                    return new Value(type, "new " + layout(klass).name + "(" + join(values) + ")", ValueMode.OWNER);
                }
                if (constructor.visibility() != Ast.Visibility.PUBLIC && !klass.equals(callable.owner))
                    throw unsupported("unavailable constructor");
                return invoke(new Callable(klass.module, klass, null, null, constructor), null, fresh.arguments(), false, depth);
            }
            if (expr instanceof Ast.CallExpr call && !call.typeArgumentsPresent() && call.origin() == Ast.CallOrigin.DIRECT) {
                if (call.callee() instanceof Ast.NameExpr name && !locals.containsKey(name.name())
                        && Set.of("Some", "Ok", "Err").contains(name.name())) {
                    if (expected == null || call.arguments().size() != 1)
                        throw unsupported("sum constructor requires exact contextual type");
                    boolean optional = expected.kind == Kind.OPTION && name.name().equals("Some");
                    boolean success = expected.kind == Kind.RESULT && name.name().equals("Ok");
                    boolean error = expected.kind == Kind.RESULT && name.name().equals("Err");
                    if (!optional && !success && !error) throw unsupported("sum constructor type mismatch");
                    Type payload = error ? expected.error : expected.element;
                    Value value = expression(call.arguments().getFirst(), false, depth + 1, payload);
                    require(payload, value.type);
                    if (payload.reference() && value.mode != ValueMode.OWNER)
                        throw unsupported("sum requires owned payload transfer");
                    String constructor = optional ? "Maybe.<" + boxedType(payload) + ">some"
                            : "Outcome.<" + boxedType(expected.element) + ", " + boxedType(expected.error) + ">"
                                + (success ? "ok" : "err");
                    return new Value(expected, constructor + "(" + value.code + ")", mode(expected));
                }
                return call(call, tail, depth, directlyAwaited);
            }
            throw unsupported("unsupported expression " + expr.getClass().getSimpleName());
        }
        private Value element(Value collection, Value index) {
            if (collection.type.kind != Kind.ARRAY) throw unsupported("only checked array indexing");
            require(INT, index.type);
            Type element = collection.type.element;
            if (element.reference() && collection.mode == ValueMode.OWNER)
                throw unsupported("borrow from temporary array");
            return new Value(element, "(" + collection.code + ").get(Math.toIntExact(" + index.code + "))",
                    element.reference() ? ValueMode.BORROW : ValueMode.COPY);
        }

        private Value binary(Ast.BinaryExpr b, int depth) {
            Value left = expression(b.left(), false, depth + 1), right = expression(b.right(), false, depth + 1);
            require(left.type, right.type);
            String l = left.code, r = right.code;
            return switch (b.valueOperator()) {
                case "is" -> {
                    if (left.type.kind != Kind.SHARED) throw unsupported("unsupported identity domain");
                    yield copy(BOOL, "(" + l + " == " + r + ")");
                }
                case "eq", "neq" -> {
                    if (!scalar(left.type)) throw unsupported("unsupported equality domain");
                    String equality = left.type == TEXT ? "(" + l + ").equals(" + r + ")" : "(" + l + " == " + r + ")";
                    yield copy(BOOL, b.valueOperator().equals("neq") ? "!(" + equality + ")" : equality);
                }
                case "+" -> {
                    if (left.type == TEXT) yield copy(TEXT, "(" + l + " + " + r + ")");
                    require(INT, left.type); yield copy(INT, ARITHMETIC + "add(" + l + ", " + r + ")");
                }
                case "^^" -> {
                    require(INT, left.type);
                    yield copy(INT, "(" + l + " ^ " + r + ")");
                }
                case "/" -> throw unsupported("int / int gives a double, which this compiler does not lower");
                case "-", "*" -> {
                    require(INT, left.type);
                    String operation = b.operator().equals("-") ? "subtract" : "multiply";
                    yield copy(INT, ARITHMETIC + operation + "(" + l + ", " + r + ")");
                }
                case "<", "<=", ">", ">=" -> { require(INT, left.type); yield copy(BOOL, "(" + l + " " + b.operator() + " " + r + ")"); }
                case "&&", "||" -> { require(BOOL, left.type); yield copy(BOOL, "(" + l + " " + b.operator() + " " + r + ")"); }
                default -> throw unsupported("unsupported binary operator " + b.operator());
            };
        }
        private Value call(Ast.CallExpr call, boolean tail, int depth, boolean directlyAwaited) {
            if (call.callee() instanceof Ast.NameExpr name) {
                if (locals.containsKey(name.name())) throw unsupported("dynamic callable");
                // Match the checker's lexical family selection before arity.
                // Reuse explicit self lowering, including its writable-place checks.
                if (callable.instance() && !CallableSelector.reservedImplicitReceiverCallName(name.name())
                        && callable.owner.ast.methods().stream().anyMatch(m -> !m.isStatic() && m.name().equals(name.name()))) {
                    return call(call.rewrite(new Ast.MemberExpr(new Ast.NameExpr("self"), name.name()),
                            call.typeArguments(), call.typeArgumentsPresent(), call.arguments()), tail, depth, directlyAwaited);
                }
                if (spawns != null && name.name().equals("sleep") && call.arguments().size() == 1 && !declares("sleep")) return sleep(call, depth);
                if (spawns != null && name.name().equals("to_string") && call.arguments().size() == 1 && !declares("to_string")) {
                    Value value = expression(call.arguments().getFirst(), false, depth + 1);
                    if (!scalar(value.type)) throw unsupported("to_string of an object");
                    return copy(TEXT, "String.valueOf(" + value.code + ")");
                }
                return invoke(function(callable.module, name.name(), call.arguments().size(), false),
                        null, call.arguments(), tail, depth, directlyAwaited);
            }
            if (!(call.callee() instanceof Ast.MemberExpr member)) throw unsupported("dynamic call target");
            Ast.Expr receiver = member.receiver();
            if (receiver instanceof Ast.NameExpr name && !locals.containsKey(name.name())) {
                Module imported = importedModule(callable.module, name.name());
                if (imported != null) return invoke(function(imported, member.member(), call.arguments().size(), true),
                        null, call.arguments(), tail, depth, directlyAwaited);
                if (actorDemand != null && name.name().equals("http")) {
                    if (member.member().equals("handler") && call.arguments().size() == 1
                            && call.arguments().getFirst() instanceof Ast.LiteralExpr literal
                            && literal.value() instanceof String type) {
                        String key = actorDemand.register(callable.module, type);
                        return new Value(HANDLER, "host.handler(" + StaticJavaAotSupport.quote(key) + ")", ValueMode.OWNER);
                    }
                    if (member.member().equals("listen")) {
                        List<Value> args = exactArguments(call, depth, TEXT, INT, INT, INT, INT);
                        return new Value(SERVER, "host.listen(" + join(args) + ")", ValueMode.OWNER);
                    }
                    if (member.member().equals("listen_proxy")) {
                        List<Value> args = exactArguments(call, depth, TEXT, INT, INT, INT, INT);
                        return new Value(SERVER, "host.listenProxy(" + join(args) + ")", ValueMode.OWNER);
                    }
                    throw unsupported("unsupported hosted HTTP builtin " + member.member());
                }
                if (actorDemand != null && name.name().equals(dev.oreslang.parser.Parser.ORIGIN_CLIENT)) {
                    if (!member.member().equals("configure_pool") || callable.function != rootEntry)
                        throw unsupported("the root configures origin pools only");
                    return copy(StaticNominalAotCompiler.result(VOID, ERROR), "Outcome.settled(host.configurePool("
                            + join(exactArguments(call, depth, TEXT, INT, INT, INT, INT, INT)) + "))");
                }
                if (actorDemand != null && name.name().equals("stdio") && member.member().equals("log")
                        && call.arguments().size() == 1) {
                    Value value = expression(call.arguments().getFirst(), false, depth + 1);
                    if (!scalar(value.type)) throw unsupported("root log requires scalar");
                    return copy(VOID, "CompiledHttpGuest.log(String.valueOf(" + value.code + "))");
                }
                if (actorDemand != null && name.name().equals("stdio") && member.member().equals("println")
                        && callable.function == rootEntry && call.arguments().size() == 1) {
                    Value value = expression(call.arguments().getFirst(), false, depth + 1);
                    if (!scalar(value.type)) throw unsupported("root stdout requires scalar");
                    return new Value(future(VOID), "host.line(String.valueOf(" + value.code + "))", ValueMode.OWNER);
                }
                if (spawns != null && name.name().equals("process") && member.member().equals("sleep_async")
                        && call.arguments().size() == 1 && !declares("process")) return sleep(call, depth);
                if (spawns != null && name.name().equals("stdio") && member.member().equals("println")
                        && call.arguments().size() == 1 && !declares("stdio")) {
                    Value value = expression(call.arguments().getFirst(), false, depth + 1);
                    if (!scalar(value.type)) throw unsupported("only int, bool and String can be printed");
                    return copy(VOID, "host.println(String.valueOf(" + value.code + "))");
                }
                if (name.name().equals("Integer") && !declares("Integer")) {
                    List<Value> both = exactArguments(call, depth, INT, INT);
                    String left = both.get(0).code, right = both.get(1).code;
                    return copy(INT, switch (member.member()) {
                        case "div_trunc" -> ARITHMETIC + "divTrunc(" + left + ", " + right + ")";
                        case "rem", "mod" -> ARITHMETIC + member.member() + "(" + left + ", " + right + ")";
                        case "bit_xor" -> "(" + left + " ^ " + right + ")";
                        default -> throw unsupported("Integer." + member.member());
                    });
                }
                ClassId klass = classByName(callable.module, name.name(), false);
                if (klass != null) return invoke(method(klass, member.member(), call.arguments().size(), true), null, call.arguments(), tail, depth);
            }
            if (receiver instanceof Ast.MemberExpr qualified && qualified.receiver() instanceof Ast.NameExpr alias && !locals.containsKey(alias.name())) {
                if (spawns != null && alias.name().equals("stdio") && !declares("stdio")
                        && qualified.member().equals("stdout") && member.member().equals("write")
                        && call.arguments().size() == 1) {
                    Value argument = expression(call.arguments().getFirst(), false, depth + 1);
                    if (!scalar(argument.type)) throw unsupported("stdout requires a scalar");
                    return copy(VOID, "host.write(String.valueOf(" + argument.code + "))");
                }
                Module imported = importedModule(callable.module, alias.name());
                if (imported != null) {
                    ClassId klass = classByName(imported, qualified.member(), true);
                    if (klass == null) throw unsupported("unavailable imported nominal");
                    return invoke(method(klass, member.member(), call.arguments().size(), true), null, call.arguments(), tail, depth);
                }
            }
            Value value = expression(receiver, false, depth + 1);
            if (actorDemand != null && (value.type == SERVER || value.type == HANDLER || value.type == EXCHANGE))
                return httpMethod(receiver, value, member.member(), call, depth);
            if (value.type.kind == Kind.ACTOR) return actorCall(value, member.member(), call, depth);
            if (value.type.kind == Kind.OUTPUT_STREAM && member.member().equals("next")) {
                exactArguments(call, depth);
                return new Value(future(new Type(Kind.OUTPUT_STEP, null, value.type.element)),
                        "await(" + value.code + ".next())", ValueMode.OWNER);
            }
            if (value.type.kind == Kind.ACTOR_SELF) {
                if (spawns != null && member.member().equals("end")) {
                    exactArguments(call, depth);
                    return copy(VOID, "host.end()");
                }
                if (spawns != null && member.member().equals("send")) {
                    // The compiled ActorRef ABI has one scalar type. Reject a different
                    // output type at the producer, including in replacement code.
                    var receive = value.type.nominal.ast.methods().stream()
                            .filter(m -> m.name().equals("receive")).findFirst().orElseThrow();
                    Type mail = type(value.type.nominal.module, receive.parameters().getFirst().type());
                    Value output = exactArguments(call, depth, mail.element).getFirst();
                    return copy(VOID, "host.emit(" + output.code + ")");
                }
                return invoke(method(value.type.nominal, member.member(), call.arguments().size(), false), value, call.arguments(), tail, depth);
            }
            if (value.type.kind == Kind.INTERFACE) {
                InterfaceSlot slot = interfaceMethod(value.type.contract, member.member() + "/" + call.arguments().size());
                if (slot.source.mutableReceiver() && value.mode != ValueMode.OWNER)
                    value = writablePlace(receiver);
                List<Value> arguments = new ArrayList<>();
                for (int index = 0; index < slot.params.size(); index++) {
                    Ast.Param formal = slot.source.parameters().get(index);
                    Value argument = expression(call.arguments().get(index), false, depth + 1, slot.params.get(index));
                    require(slot.params.get(index), argument.type);
                    if (lentWritable(formal, argument)) writablePlace(call.arguments().get(index));
                    if (formal.consuming() && argument.type.reference() && argument.mode != ValueMode.OWNER)
                        throw unsupported("interface call requires an owned argument");
                    arguments.add(argument);
                }
                String args = join(arguments);
                if (hostType() != null) args = args.isEmpty() ? "host" : "host, " + args;
                return new Value(slot.result, "(" + value.code + ")." + slot.symbol + "(" + args + ")", mode(slot.result));
            }
            if (value.type.kind == Kind.NOMINAL) {
                Callable target = method(value.type.nominal, member.member(), call.arguments().size(), false);
                if (mutableSelf(target.method) && value.mode != ValueMode.OWNER) value = writablePlace(receiver);
                return invoke(target, value, call.arguments(), tail, depth);
            }
            if (value.type.kind == Kind.ARRAY && member.member().equals("get") && call.arguments().size() == 1)
                return element(value, expression(call.arguments().getFirst(), false, depth + 1));
            if ((value.type.kind == Kind.OPTION || value.type.kind == Kind.RESULT) && call.arguments().isEmpty()) {
                boolean optional = value.type.kind == Kind.OPTION;
                String name = member.member();
                if (optional && (name.equals("is_some") || name.equals("is_none")))
                    return copy(BOOL, "(" + value.code + ")." + (name.equals("is_some") ? "isSome()" : "isNone()"));
                if (!optional && (name.equals("is_ok") || name.equals("is_err")))
                    return copy(BOOL, "(" + value.code + ")." + (name.equals("is_ok") ? "isOk()" : "isErr()"));
                if (name.equals("unwrap")) {
                    String source = value.code;
                    if (value.type.reference() && value.mode != ValueMode.OWNER) {
                        if (!(receiver instanceof Ast.NameExpr root) || !local(root.name()).slot)
                            throw unsupported("owned sum unwrap requires an owner");
                        source = local(root.name()).code + ".take()";
                    }
                    return new Value(value.type.element, "(" + source + ").unwrap()", mode(value.type.element));
                }
            }
            if (value.type.kind == Kind.ARRAY && member.member().equals("pop") && call.arguments().isEmpty()) {
                Value owner = writablePlace(receiver);
                Type popped = option(owner.type.element);
                return new Value(popped, "pop(" + owner.code + ")", mode(popped));
            }
            if (value.type.kind == Kind.ARRAY && Set.of("add", "push").contains(member.member()) && call.arguments().size() == 1) {
                Value owner = writablePlace(receiver);
                Value item = expression(call.arguments().getFirst(), false, depth + 1);
                require(owner.type.element, item.type);
                if (item.type.reference() && item.mode != ValueMode.OWNER) throw unsupported("array insertion requires owned element");
                return copy(VOID, "(" + owner.code + ").add(" + item.code + ")");
            }
            if (value.type == TEXT && Set.of("starts_with", "ends_with", "contains_literal").contains(member.member())
                    && call.arguments().size() == 1) {
                Value needle = expression(call.arguments().getFirst(), false, depth + 1);
                require(TEXT, needle.type);
                String method = switch (member.member()) {
                    case "starts_with" -> "startsWith";
                    case "ends_with" -> "endsWith";
                    default -> "contains";
                };
                return copy(BOOL, "(" + value.code + ")." + method + "(" + needle.code + ")");
            }
            if (value.type == TEXT && member.member().equals("replace_literal") && call.arguments().size() == 2) {
                Value target = expression(call.arguments().get(0), false, depth + 1), replacement = expression(call.arguments().get(1), false, depth + 1);
                require(TEXT, target.type); require(TEXT, replacement.type);
                return copy(TEXT, "replaceLiteral(" + value.code + ", " + target.code + ", " + replacement.code + ")");
            }
            throw unsupported("unsupported method " + member.member());
        }
        /** Whether the module gives this name a meaning of its own. */
        private boolean declares(String name) {
            return importedModule(callable.module, name) != null || callable.module.ast.name().equals(name)
                    || callable.module.ast.declarations().stream().anyMatch(d -> d instanceof Ast.FunctionDecl f && f.name().equals(name)
                            || d instanceof Ast.ClassDecl c && c.name().equals(name) || d instanceof Ast.FieldDecl v && v.name().equals(name));
        }
        private Value sleep(Ast.CallExpr call, int depth) {
            return new Value(future(VOID), "suspend(host.sleep(" + exactArguments(call, depth, INT).getFirst().code + "))", ValueMode.OWNER);
        }
        /** A call whose result may be dropped: nothing is lost with it. */
        private static boolean discards(Ast.Expr expr) {
            return expr instanceof Ast.RuntimeCallExpr op && op.operation().equals("spawn");
        }
        /** The error that `throw!` or `panic!` is given. */
        private Value error(Ast.Expr expr, int depth) {
            if (expr instanceof Ast.NewExpr fresh && fresh.type().name().equals("Error") && fresh.type().arguments().isEmpty()
                    && fresh.arguments().size() == 1) {
                ClassId own = namedType(callable.module, "Error");
                if (own != null && !dev.oreslang.types.TypeChecker.isPreludeClass(own.ast)) throw unsupported("an Error class of the program");
                Value message = expression(fresh.arguments().getFirst(), false, depth + 1);
                require(TEXT, message.type);
                return copy(ERROR, "GuestErrorValue.baseError(" + message.code + ")");
            }
            Value value = expression(expr, false, depth + 1);
            require(ERROR, value.type);
            return value;
        }
        private Value actorOperation(Ast.RuntimeCallExpr op, int depth) {
            if (op.operation().equals("spawn")) {
                var selection = dev.oreslang.runtime.ActorStartupProfile.selection(op);
                if (selection.init() != null) throw unsupported("named startup fields");
                Spawned actor = spawns.register(callable.module, selection.target().type().name());
                started.add(actor.key());
                List<Ast.Expr> given = selection.target().arguments();
                if (given.size() != actor.arguments.size()) throw unsupported("spawn arity mismatch");
                if (given.stream().skip(1).anyMatch(this::containsTry))
                    throw unsupported("try value after another operand; bind it first");
                List<Value> values = new ArrayList<>();
                for (int index = 0; index < given.size(); index++) {
                    Value value = expression(given.get(index), false, depth + 1, actor.arguments.get(index));
                    require(actor.arguments.get(index), value.type);
                    values.add(value);
                }
                String name = StaticJavaAotSupport.quote(actor.key);
                String start = selection.workers() ? "host.spawnWorker(" + name + ", " + selection.mailboxCapacity()
                        : "host.spawn(" + name;
                return copy(actor(actor.message), start + (values.isEmpty() ? "" : ", " + join(values)) + ")");
            }
            if (op.operation().equals("$actor_graceful_stop") && op.arguments().size() == 1) {
                Value target = expression(op.arguments().getFirst(), false, depth + 1);
                if (target.type.kind != Kind.ACTOR) throw unsupported("stop of something else than an actor");
                return copy(VOID, "host.stop(" + target.code + ")");
            }
            if (SealedScalarState.isGuard(op.operation()) && ownsState(callable.owner)) return guard(op);
            throw unsupported("unsupported operation " + op.operation());
        }
        /**
         * The body of a `handle_state`. It is a Java lambda, which may only use
         * locals that never change, so those it reads are copied first.
         */
        private Value guard(Ast.RuntimeCallExpr op) {
            Map<String, String> copies = new LinkedHashMap<>();
            int id = nextLocal++;
            var lowered = HttpScalarGuardAotCompiler.lower(callable.owner.ast, op, name -> {
                String mail = SealedScalarState.mailName(name);
                Local local = locals.get(mail == null ? name : mail);
                if (local == null || mail != null && local.type.kind != Kind.MAIL) return null;
                Type type = mail == null ? local.type : local.type.element;
                if (!scalar(type)) return null;
                String from = mail == null ? local.code
                        : expression(new Ast.MemberExpr(new Ast.NameExpr(mail), "value"), false, 0).code;
                String copy = copies.computeIfAbsent(from, code -> "c" + id + "_" + copies.size());
                return new HttpScalarGuardAotCompiler.Scalar(type == TEXT ? "String" : type == INT ? "int" : "bool", copy);
            });
            Type type = switch (lowered.type()) {
                case "String" -> TEXT;
                case "int" -> INT;
                case "bool" -> BOOL;
                default -> VOID;
            };
            StringBuilder code = new StringBuilder("(switch (0) { default -> { ");
            copies.forEach((from, to) -> code.append("final var ").append(to).append(" = ").append(from).append("; "));
            code.append(type == VOID ? "Object" : javaType(type)).append(" r").append(id).append(" = self.state().")
                    .append(lowered.java().substring("state.".length())).append("; yield r").append(id).append("; } })");
            return copy(type, type == VOID ? "CompiledActorGuest.done" + code : code.toString());
        }
        private Value actorCall(Value actor, String name, Ast.CallExpr call, int depth) {
            if (name.equals("send") || name.equals("try_send")) sent.add(actor.type.element);
            return switch (name) {
                case "send" -> copy(VOID, actor.code + ".send(" + exactArguments(call, depth, actor.type.element).getFirst().code + ")");
                case "try_send" -> copy(BOOL, actor.code + ".trySend(" + exactArguments(call, depth, actor.type.element).getFirst().code + ")");
                case "stop" -> { exactArguments(call, depth); yield copy(VOID, actor.code + ".stop()"); }
                case "get_done", "get_ready" -> {
                    exactArguments(call, depth);
                    yield new Value(future(VOID), "await(" + actor.code + (name.equals("get_done") ? ".getDone())" : ".getReady())"), ValueMode.OWNER);
                }
                default -> throw unsupported("unsupported ActorRef method " + name);
            };
        }
        private List<Value> exactArguments(Ast.CallExpr call, int depth, Type... expected) {
            if (call.arguments().size() != expected.length) throw unsupported("hosted call arity mismatch");
            List<Value> values = new ArrayList<>();
            for (int index = 0; index < expected.length; index++) {
                Value value = expression(call.arguments().get(index), false, depth + 1, expected[index]);
                require(expected[index], value.type);
                values.add(value);
            }
            return values;
        }

        private String checkedInt(Value value) {
            require(INT, value.type);
            return "Math.toIntExact(" + value.code + ")";
        }

        private boolean detachedHttpResponse(Ast.Expr expression, Value value) {
            // A direct response starts an operation owned by the admitted HTTP
            // transport. Dropping its Future handle has no cancellation effect.
            // Only this resolved exchange operation may discard a Future here.
            if (actorDemand == null || !future(VOID).equals(value.type)
                    || !(expression instanceof Ast.CallExpr call) || call.typeArgumentsPresent()
                    || call.origin() != Ast.CallOrigin.DIRECT || call.arguments().size() != 3
                    || !(call.callee() instanceof Ast.MemberExpr member) || !member.member().equals("respond")
                    || !(member.receiver() instanceof Ast.NameExpr name)) return false;
            Local receiver = locals.get(name.name());
            return receiver != null && receiver.type == EXCHANGE;
        }

        private Value httpProperty(Value value, String name) {
            String receiver = "(" + value.code + ").";
            if (value.type == SERVER) return switch (name) {
                case "port", "accepted", "completed", "rejected", "active" ->
                    copy(INT, "(long)" + receiver + name + "()");
                default -> throw unsupported("unsupported hosted server property " + name);
            };
            if (value.type == HANDLER) return switch (name) {
                case "created", "reused" -> copy(INT, receiver + name + "()");
                case "isolated" -> copy(BOOL, receiver + "isolated()");
                default -> throw unsupported("unsupported hosted handler property " + name);
            };
            var property = HttpExchangeAotProperties.resolve(name);
            if (property == null) throw unsupported("unsupported hosted exchange property " + name);
            Type type = switch (property.scalar()) {
                case TEXT -> TEXT;
                case INT -> INT;
                case BOOL -> BOOL;
            };
            return copy(type, property.read(value.code));
        }

        private Value httpMethod(Ast.Expr receiverExpr, Value value, String name, Ast.CallExpr call, int depth) {
            String receiver = "(" + value.code + ").";
            if (value.type == SERVER) return switch (name) {
                case "accept" -> {
                    exactArguments(call, depth);
                    yield new Value(future(EXCHANGE), receiver + "accept()", ValueMode.OWNER);
                }
                case "shutdown" -> {
                    List<Value> args = exactArguments(call, depth, INT);
                    yield new Value(future(VOID), receiver + "shutdown(" + checkedInt(args.getFirst()) + ")", ValueMode.OWNER);
                }
                default -> throw unsupported("unsupported hosted server method " + name);
            };
            if (value.type == HANDLER) return switch (name) {
                case "pooled" -> {
                    List<Value> args = exactArguments(call, depth, INT);
                    yield new Value(HANDLER, receiver + "pooled(" + checkedInt(args.getFirst()) + ")", ValueMode.OWNER);
                }
                case "dispatch" -> {
                    List<Value> args = exactArguments(call, depth, EXCHANGE);
                    Value exchange = args.getFirst();
                    if (exchange.mode != ValueMode.OWNER) exchange = writablePlace(call.arguments().getFirst());
                    yield copy(VOID, receiver + "dispatch(" + exchange.code + ")");
                }
                default -> throw unsupported("unsupported hosted handler method " + name);
            };
            if (Set.of("respond", "set_header", "set_route", "add_param").contains(name)
                    && value.mode != ValueMode.OWNER) {
                Value writable = writablePlace(receiverExpr);
                receiver = "(" + writable.code + ").";
            }
            return switch (name) {
                case "respond" -> {
                    List<Value> args = exactArguments(call, depth, INT, TEXT, TEXT);
                    yield new Value(future(VOID), receiver + "respond(" + checkedInt(args.get(0))
                            + ", " + args.get(1).code + ", " + args.get(2).code + ")", ValueMode.OWNER);
                }
                case "set_header" -> copy(VOID, receiver + "setHeader(" + join(exactArguments(call, depth, TEXT, TEXT)) + ")");
                case "set_route" -> {
                    List<Value> args = exactArguments(call, depth, TEXT, INT, INT);
                    yield copy(VOID, receiver + "route(" + args.get(0).code + ", " + checkedInt(args.get(1))
                            + ", " + checkedInt(args.get(2)) + ")");
                }
                case "add_param" -> copy(VOID, receiver + "addParam(" + join(exactArguments(call, depth, TEXT, TEXT)) + ")");
                case "path_at" -> copy(TEXT, receiver + "pathAt(" + checkedInt(exactArguments(call, depth, INT).getFirst()) + ")");
                case "header", "query", "param" -> copy(TEXT, receiver + name + "(" + join(exactArguments(call, depth, TEXT)) + ")");
                case "param_size" -> copy(INT, "(long)" + receiver + "paramSize(" + join(exactArguments(call, depth, TEXT)) + ")");
                case "param_at" -> {
                    List<Value> args = exactArguments(call, depth, TEXT, INT);
                    yield copy(TEXT, receiver + "paramAt(" + args.get(0).code + ", " + checkedInt(args.get(1)) + ")");
                }
                default -> throw unsupported("unsupported hosted exchange method " + name);
            };
        }

        // An alloc file can import the like-named core module. Its public
        // functions then live at file scope, not inside a synthetic module.
        // Only resolve a checked, explicit library edge. Never search unrelated units.
        private Callable libraryFunction(Module owner, String localName, int arity) {
            var unit = graph.build().units().get(owner.unit);
            Callable selected = null;
            for (Ast.ImportDecl imp : unit.program().imports()) {
                if (imp.kind() != Ast.ImportKind.FUNCTION || imp.wildcard()
                        || !CoreLibrarySources.isLayeredLibraryImport(imp.path())) continue;
                for (String name : imp.names()) {
                    if (!ImportRules.localName(imp, name).equals(localName)) continue;
                    String target = ImportGraph.resolveImportUnitId(owner.unit, imp,
                            graph.build().units().keySet(), graph.resolutions());
                    if (target == null || !unit.dependencies().contains(target))
                        throw unsupported("unresolved library function " + localName);
                    for (var module : graph.build().units().get(target).program().modules()) {
                        if (module.visibility() != Ast.Visibility.PUBLIC) continue;
                        for (var decl : module.declarations()) {
                            if (!(decl instanceof Ast.FunctionDecl fn) || !fn.name().equals(name)
                                    || fn.visibility() != Ast.Visibility.PUBLIC) continue;
                            if (selected != null || fn.parameters().size() != arity)
                                throw unsupported("ambiguous library function or arity " + localName);
                            selected = new Callable(new Module(target, module), null, fn, null, null);
                        }
                    }
                }
            }
            return selected;
        }

        private Callable function(Module owner, String name, int arity, boolean external) {
            List<Callable> found = owner.ast.declarations().stream()
                    .filter(d -> d instanceof Ast.FunctionDecl f && f.name().equals(name) && f.parameters().size() == arity
                            && (!external || f.visibility() == Ast.Visibility.PUBLIC))
                    .map(d -> new Callable(owner, null, (Ast.FunctionDecl)d, null, null)).toList();
            if (found.isEmpty() && !external && !declares(name)) {
                Callable linked = libraryFunction(owner, name, arity);
                if (linked != null) return linked;
            }
            if (found.size() != 1) throw unsupported("missing or ambiguous function " + name);
            return found.getFirst();
        }
        private Callable method(ClassId klass, String name, int arity, boolean isStatic) {
            List<Callable> found = klass.ast.methods().stream().filter(m -> m.name().equals(name) && m.isStatic() == isStatic
                        && m.parameters().size() == arity && (klass.equals(callable.owner) || m.visibility() == Ast.Visibility.PUBLIC))
                    .map(m -> new Callable(klass.module, klass, null, m, null)).toList();
            if (found.size() != 1) throw unsupported("missing or ambiguous method " + name);
            return found.getFirst();
        }
        private Value invoke(Callable target, Value receiver, List<Ast.Expr> args, boolean tail, int depth) {
            return invoke(target, receiver, args, tail, depth, false);
        }
        private Value invoke(Callable target, Value receiver, List<Ast.Expr> args, boolean tail, int depth,
                             boolean directlyAwaited) {
            boolean recursiveEdge = active.contains(target); // never for a function that can wait: its calls are on the heap
            if (recursiveEdge && !target.equals(callable))
                throw unsupported("mutually recursive callable requires a trampoline");
            if (recursiveEdge && tail) throw unsupported("unresolved self-tail call");
            boolean waits = target.function != null && target.function.suspends() || target.method != null && target.method.suspends();
            Code code = waits ? lowerWaiting(target) : lower(target);
            if (args.size() != code.params.size()) throw unsupported("call arity mismatch");
            List<Value> arguments = new ArrayList<>();
            if (target.instance()) {
                if (receiver == null) throw unsupported("missing receiver");
                require(selfType(target.owner), receiver.type);
                if (mutableSelf(target.method) && !ownsState(target.owner) && receiver.mode != ValueMode.MUT_BORROW && receiver.mode != ValueMode.OWNER)
                    throw unsupported("mutating method requires an exclusive receiver");
                arguments.add(receiver);
            } else if (receiver != null) throw unsupported("unexpected static receiver");
            for (int i = 0; i < args.size(); i++) {
                Ast.Param formal = target.parameters().get(i);
                Value value = expression(args.get(i), false, depth + 1, code.params.get(i));
                require(code.params.get(i), value.type);
                if (lentWritable(formal, value)) {
                    Value writable = writablePlace(args.get(i));
                    require(value.type, writable.type);
                }
                if (formal.consuming() && value.type.reference() && value.mode != ValueMode.OWNER)
                    throw unsupported("consuming formal requires explicit owner transfer");
                arguments.add(value);
            }
            if (waits) return new Value(future(code.result), "call(" + frameCode(code, join(arguments)) + ")", ValueMode.OWNER);
            if (code.result.kind == Kind.TASK) {
                if (!directlyAwaited) throw unsupported("returned task needs an immediate await");
                return new Value(future(code.result.element),
                        "awaitTask(" + callCode(code, true, join(arguments)) + ")", ValueMode.OWNER);
            }
            return new Value(code.result, callCode(code, !tail, join(arguments)), code.resultMode);
        }
    }

    /** Where `break` and `continue` of a loop go that waits. */
    private static final class Jumps {
        final int next, leave;
        final Region region;
        boolean left;
        Jumps(int next, int leave, Region region) { this.next = next; this.leave = leave; this.region = region; }
    }

    /** The code of a `try`, or of its `finally`, in a function that can wait. */
    private static final class Region {
        enum Kind { CATCH, FINALLY, CLEANING }
        static final int RETURN = -1;
        final int number, handler;
        final Kind kind;
        final Region outer;
        /** Of a `finally`: where its code goes on afterwards, and in which `try` that is. */
        final Map<Integer, Region> exits = new LinkedHashMap<>();
        Region cleans;
        Region(int number, Kind kind, Region outer, int handler) {
            this.number = number;
            this.kind = kind;
            this.outer = outer;
            this.handler = handler;
        }
        String name(String field) { return field + number; }
    }

    private static boolean cooperates(Ast.Expr expr) {
        return expr instanceof Ast.RuntimeCallExpr op && op.operation().equals("cooperate") && op.arguments().isEmpty();
    }

    /** Whether the code waits, or leaves a loop around it, or returns and {@code returns} is set. Functions inside it run on their own. */
    private static boolean waits(Object code, boolean inLoop, boolean returns) {
        if (code instanceof List<?> list) {
            for (Object each : list) if (waits(each, inLoop, returns)) return true;
            return false;
        }
        if (code instanceof Ast.AwaitExpr || code instanceof Ast.Expr expr && cooperates(expr)) return true;
        if (returns && code instanceof Ast.ReturnStmt) return true;
        if (code instanceof Ast.BreakStmt || code instanceof Ast.ContinueStmt) return !inLoop;
        if (code == null || code instanceof Ast.LambdaExpr || code instanceof Ast.TaskExpr || !code.getClass().isRecord()
                || code.getClass().getEnclosingClass() != Ast.class) return false;
        boolean loop = inLoop || code instanceof Ast.LoopStmt || code instanceof Ast.ForStmt || code instanceof Ast.ForOfStmt;
        for (var part : code.getClass().getRecordComponents()) {
            try { if (waits(part.getAccessor().invoke(code), loop, returns)) return true; }
            catch (ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
        }
        return false;
    }

    /** Whether the argument is a loan the callee writes through. An owned value, such as `take! x`, needs no place. */
    private static boolean lentWritable(Ast.Param formal, Value argument) {
        return !formal.consuming() && argument.mode != ValueMode.OWNER
                && (formal.mutable() || formal.type().isBorrow() && formal.type().mutableBorrow());
    }
    private static ValueMode mode(Type type) { return type.reference() ? ValueMode.OWNER : ValueMode.COPY; }
    private static Value copy(Type type, String java) { return new Value(type, java, ValueMode.COPY); }
    private static String join(List<Value> values) { return String.join(", ", values.stream().map(Value::code).toList()); }
    private void require(Type expected, Type actual) {
        if (expected.equals(actual)) return;
        if (expected.kind == Kind.INTERFACE && actual.kind == Kind.INTERFACE
                && interfaceLayout(actual.contract).ancestors.contains(expected.contract)) return;
        if (expected.kind == Kind.INTERFACE && actual.kind == Kind.NOMINAL
                && layout(actual.nominal).contracts.contains(expected.contract)) return;
        throw unsupported("static type mismatch " + expected.kind + "/" + actual.kind);
    }
    private static IllegalArgumentException unsupported(String reason) { return new IllegalArgumentException("ATTO_STATIC_NOMINAL_AOT: " + reason); }
}
