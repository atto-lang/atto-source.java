package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.ast.ExtensionMethods;
import dev.oreslang.ast.SealedActorState;
import dev.oreslang.imports.ImportRules;
import dev.oreslang.parser.Parser;

import java.lang.reflect.RecordComponent;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * {@code define const int limit = 5;} in a file or a module, and its imports (atto-spec file-module-const-v1
 * and constant-imports-v1). The value is computed here and takes the place of every use, so later passes only
 * see literals. A parameter, a local or a field of the same name is nearer than the constant.
 */
public final class FileConstants {
    /** The most characters that the text of a constant may have. */
    private static final int MAX_TEXT = 64 * 1024;
    /** The operation that reads the variable of a constant such as {@code std.env.read_env("HOST")}. */
    public static final String ENVIRONMENT = "$environment";
    private static final Set<String> RESERVED = Set.of("main", "self", "state", "stdio", "None");
    /** The parts of a node that run before the names it binds exist. */
    private static final Set<String> BEFORE_BINDING =
            Set.of("iterable", "resource", "channel", "value", "source", "name");
    private static final Set<String> BINDER_PARTS = Set.of("binding", "bindingName", "binder", "tail");

    /** A constant of {@code unit}; {@code module} is null for one of the file itself. */
    private record Key(String unit, String module, String name) { }

    /** The value of a constant that the program reads when it starts. */
    private record Variable(String name) { }

    /** What a name before a dot stands for: a file, or a module in it. */
    private record Home(String unit, String module) { }

    /** The unit that an import of {@code unit} names, or null if it is no source file. */
    public interface Resolver {
        String target(String unit, Ast.ImportDecl imported);
    }

    private final Map<String, Ast.Program> programs;
    private final Resolver resolver;
    private final Map<Key, Ast.ConstDecl> declared = new LinkedHashMap<>();
    private final Map<Key, Key> imported = new HashMap<>();
    private final Map<String, Map<String, Home>> homes = new HashMap<>();
    private final Map<Key, Object> values = new HashMap<>();
    private final Map<String, TreeMap<String, Object>> used = new HashMap<>();
    private final IdentityHashMap<Object, Object> replacements = new IdentityHashMap<>();
    /** The file whose code is read now, and its module; null is the file itself. */
    private String unit;
    private String module;

    private FileConstants(Map<String, Ast.Program> programs, Resolver resolver) {
        this.programs = programs;
        this.resolver = resolver;
    }

    /** The program without its constants and with their values in place of their uses. */
    public static Ast.Program expand(Ast.Program program) {
        if (!uses(program)) return program;
        return new FileConstants(Map.of("", program), (unit, imported) -> null).expanded().get("");
    }

    /**
     * The same for files that import each other. {@code values} gets, for each file, the values that came
     * from other files: a file must be checked again when one of them changes.
     */
    static Map<String, Ast.Program> expand(Map<String, Ast.Program> programs, Resolver resolver,
                                           Map<String, String> values) {
        if (programs.values().stream().noneMatch(FileConstants::uses)) return programs;
        FileConstants constants = new FileConstants(programs, resolver);
        try {
            Map<String, Ast.Program> expanded = constants.expanded();
            constants.used.forEach((unit, each) -> values.put(unit, each.toString()));
            return expanded;
        } catch (SourceUnitDiagnosticException located) {
            throw located;
        } catch (IllegalArgumentException refused) {
            throw new SourceUnitDiagnosticException(constants.unit, "", "", refused);
        }
    }

    private static boolean uses(Ast.Program program) {
        return !program.constants().isEmpty() || program.imports().stream().anyMatch(FileConstants::isConst);
    }

    private static boolean isConst(Ast.ImportDecl imported) { return imported.kind() == Ast.ImportKind.CONST; }

    private Map<String, Ast.Program> expanded() {
        programs.forEach((id, program) -> {
            unit = id;
            for (Ast.ConstDecl constant : program.constants()) declare(constant);
        });
        for (String id : programs.keySet()) {
            unit = id;
            link();
        }
        // A constant that nothing uses must be right as well.
        for (Key key : declared.keySet()) value(key);
        Map<String, Ast.Program> result = new LinkedHashMap<>();
        programs.forEach((id, program) -> {
            unit = id;
            replacements.clear();
            for (Ast.ModuleDecl each : program.modules()) {
                module = each.name().equals(Parser.ROOT_MODULE) ? null : each.name();
                for (Ast.Decl declaration : each.declarations()) replace(declaration, Set.of());
            }
            module = null;
            if (replacements.isEmpty() && !uses(program)) {
                result.put(id, program);
                return;
            }
            List<Ast.ModuleDecl> modules = program.modules().stream().map(each -> (Ast.ModuleDecl)
                    ExtensionMethods.replaceNodes(each, replacements, new IdentityHashMap<>())).toList();
            result.put(id, new Ast.Program(program.namespace(),
                    program.imports().stream().filter(each -> !isConst(each)).toList(), modules, program.exports()));
        });
        return result;
    }

    private void declare(Ast.ConstDecl constant) {
        String name = constant.name();
        Ast.Program program = programs.get(unit);
        if (RESERVED.contains(name) || PRIMITIVES.containsKey(name)) {
            throw refused("E_CONST: " + name + " cannot name a constant");
        }
        boolean taken = declares(unit, constant.module(), name)
                || constant.module() == null && (program.modules().stream().anyMatch(each -> each.name().equals(name))
                        || program.imports().stream().anyMatch(each -> bindsName(each, name)));
        if (taken || declared.putIfAbsent(new Key(unit, constant.module(), name), constant) != null) {
            throw refused("E_DUPLICATE: const " + name);
        }
    }

    private static boolean bindsName(Ast.ImportDecl imported, String name) {
        if (imported.names().isEmpty()) return name.equals(imported.namespace());
        return imported.names().stream().anyMatch(each -> ImportRules.localName(imported, each).equals(name));
    }

    /** Whether a module of a unit, or the file itself, declares something else than a constant of this name. */
    private boolean declares(String owner, String inside, String name) {
        String home = inside == null ? Parser.ROOT_MODULE : inside;
        return programs.get(owner).modules().stream().filter(each -> each.name().equals(home))
                .flatMap(each -> each.declarations().stream()).anyMatch(each -> name.equals(nameOf(each)));
    }

    private static String nameOf(Ast.Decl declaration) {
        for (RecordComponent part : declaration.getClass().getRecordComponents()) {
            if (part.getName().equals("name")) return String.valueOf(read(part, declaration));
        }
        return null;
    }

    // ---- imports ----

    private void link() {
        Map<String, Home> here = new HashMap<>();
        for (Ast.ModuleDecl each : programs.get(unit).modules()) here.put(each.name(), new Home(unit, each.name()));
        homes.put(unit, here);
        for (Ast.ImportDecl each : programs.get(unit).imports()) {
            String target = resolver.target(unit, each);
            if (target == null) {
                if (isConst(each)) {
                    throw refused("E_LINK: '" + each.path() + "' is no source file, so it has no constants");
                }
                continue;
            }
            if (each.wildcard()) {
                here.put(each.namespace(), new Home(target, null));
                continue;
            }
            for (String name : each.names()) {
                String local = ImportRules.localName(each, name);
                if (each.kind() == Ast.ImportKind.MODULE) here.put(local, new Home(target, name));
                if (!isConst(each)) {
                    if (declared.containsKey(new Key(target, null, name)) && !declares(target, null, name)) {
                        throw refused("E_IMPORT_KIND: " + name + " is a constant; write import const " + name);
                    }
                    continue;
                }
                Key constant = published(target, name, new HashSet<>());
                if (constant == null) {
                    throw refused(declares(target, null, name)
                            ? "E_IMPORT_KIND: " + name + " in '" + each.path() + "' is no constant"
                            : "E_UNBOUND: no constant " + name + " in '" + each.path() + "'");
                }
                requireVisible(constant, name);
                if (ImportRules.isReexport(each)) continue;
                Key known = imported.putIfAbsent(new Key(unit, null, local), constant);
                if (known != null && !known.equals(constant) || declares(unit, null, local)) {
                    throw refused("E_LINK_DUP_BINDING: " + local + " already has a meaning in this file");
                }
            }
        }
    }

    /** The constant that a file declares or publishes again under a name. */
    private Key published(String owner, String name, Set<String> seen) {
        Key own = new Key(owner, null, name);
        if (declared.containsKey(own)) return own;
        if (!seen.add(owner)) return null;
        for (Ast.ImportDecl each : programs.get(owner).imports()) {
            if (!isConst(each) || !(ImportRules.REEXPORT_PREFIX + name).equals(each.namespace())) continue;
            String target = resolver.target(owner, each);
            return target == null ? null : published(target, each.names().getFirst(), seen);
        }
        return null;
    }

    private void requireVisible(Key constant, String name) {
        if (constant.unit().equals(unit) && (constant.module() == null || constant.module().equals(module))) return;
        Ast.ConstDecl written = declared.get(constant);
        boolean near = constant.module() == null && !written.fileOnly()
                && namespace(constant.unit()).equals(namespace(unit));
        if (written.visibility() != Ast.Visibility.PUBLIC && !near) {
            throw refused("E_PRIVATE: private const " + name);
        }
    }

    /** Files without a header share the namespace of their folder. */
    private String namespace(String id) {
        String written = programs.get(id).namespace();
        if (written != null) return written;
        int folder = id.lastIndexOf('/');
        return folder < 0 ? "" : "/" + id.substring(0, folder);
    }

    /** The constant that an expression names, or null. */
    private Key target(Object expression, Set<String> bound) {
        if (expression instanceof Ast.NameExpr name) {
            if (bound.contains(name.name())) return null;
            if (module != null) {
                Key nearest = new Key(unit, module, name.name());
                if (declared.containsKey(nearest)) return nearest;
                if (declares(unit, module, name.name())) return null;
            }
            Key ofFile = new Key(unit, null, name.name());
            return declared.containsKey(ofFile) ? ofFile : imported.get(ofFile);
        }
        if (!(expression instanceof Ast.MemberExpr member)
                || !(home(member.receiver(), bound) instanceof Home home)) return null;
        Key key = new Key(home.unit(), home.module(), member.member());
        if (home.module() == null) key = published(home.unit(), member.member(), new HashSet<>());
        if (key == null || !declared.containsKey(key)) return null;
        String owner = member.receiver() instanceof Ast.NameExpr name ? name.name() : home.module();
        requireVisible(key, owner + "." + member.member());
        return key;
    }

    private Home home(Ast.Expr receiver, Set<String> bound) {
        if (receiver instanceof Ast.NameExpr name) {
            return bound.contains(name.name()) ? null : homes.get(unit).get(name.name());
        }
        return receiver instanceof Ast.MemberExpr inner && home(inner.receiver(), bound) instanceof Home file
                && file.module() == null ? new Home(file.unit(), inner.member()) : null;
    }

    // ---- uses ----

    private void replace(Object node, Set<String> bound) {
        if (node instanceof Map<?, ?> map) {
            for (Object part : map.values()) replace(part, bound);
            return;
        }
        if (node instanceof List<?> list) {
            replaceAll(list, bound);
            return;
        }
        if (!(node instanceof Record record) || !record.getClass().getName().startsWith("dev.oreslang.ast.")
                || node instanceof Ast.TypeRef) return;
        if (node instanceof Ast.AssignExpr assign && target(assign.target(), bound) instanceof Key key) {
            throw refused("E_ASSIGN_CONST: " + key.name() + " is a constant, so it cannot be assigned");
        }
        if (node instanceof Ast.CallExpr call && target(call.callee(), bound) instanceof Key key) {
            throw refused("E_CONST: " + key.name() + " is not a function");
        }
        if (node instanceof Ast.RuntimeCallExpr call && OWNERSHIP.contains(call.operation())
                && !call.arguments().isEmpty() && target(call.arguments().getFirst(), bound) instanceof Key key) {
            throw refused("E_CONST: " + key.name() + " is a constant, so " + call.operation()
                    + "! cannot be used on it");
        }
        if (node instanceof Ast.UnaryExpr loan && loan.operator().equals("&mut")
                && target(loan.operand(), bound) instanceof Key key) {
            throw refused("E_CONST: " + key.name() + " is a constant, so borrow! mut cannot be used on it");
        }
        if (target(node, bound) instanceof Key key) {
            replacements.put(node, used(key) instanceof Variable variable
                    ? new Ast.RuntimeCallExpr(ENVIRONMENT, List.of(new Ast.LiteralExpr(variable.name())))
                    : new Ast.LiteralExpr(used(key), true));
            return;
        }
        if (node instanceof Ast.TryStmt attempt) {
            replace(attempt.body(), bound);
            replace(attempt.catchBody(), with(bound, attempt.errorName()));
            replace(attempt.finallyBody(), bound);
            return;
        }
        if (node instanceof Ast.ForStmt loop) {
            Set<String> inside = bound;
            if (loop.initializer() != null) {
                replaceAll(List.of(loop.initializer()), bound);
                inside = with(bound, namesOf(loop.initializer()));
            }
            replace(loop.condition(), inside);
            replace(loop.update(), inside);
            replace(loop.body(), inside);
            return;
        }
        Set<String> inside = with(bound, binders(record));
        boolean arm = node instanceof Ast.MatchValueArm; // its value comes after its pattern
        for (RecordComponent part : record.getClass().getRecordComponents()) {
            Class<?> type = part.getType();
            if (type.isPrimitive() || type == String.class || type.isEnum()) continue;
            replace(read(part, record), !arm && BEFORE_BINDING.contains(part.getName()) ? bound : inside);
        }
    }

    /** A local is bound for the statements after it, and a generator of a comprehension for its later parts. */
    private void replaceAll(List<?> list, Set<String> bound) {
        Set<String> now = bound;
        for (Object item : list) {
            if (item instanceof Ast.Stmt && !(item instanceof Ast.BindingStmt || item instanceof Ast.DestructureStmt)) {
                // `if (x is T t)` also binds t for what comes after.
                now = with(now, tested(item));
            }
            replace(item, now);
            if (item instanceof Ast.Stmt statement) now = with(now, namesOf(statement));
            if (item instanceof Ast.CompFor each) now = with(now, List.of(each.binder()));
        }
    }

    private List<String> binders(Record node) {
        List<String> names = new ArrayList<>();
        for (RecordComponent part : node.getClass().getRecordComponents()) {
            Object value = read(part, node);
            if (value instanceof String name && BINDER_PARTS.contains(part.getName())) names.add(name);
            if (value instanceof Ast.Pattern pattern) bound(pattern, names);
            if (!(value instanceof List<?> list)) continue;
            for (Object item : list) {
                switch (item) {
                    case Ast.Param parameter -> names.add(parameter.name());
                    case Ast.DestructureBinding binding -> names.add(binding.name());
                    case Ast.CompFor each -> names.add(each.binder());
                    case Ast.ProtectedStateField field -> names.add(field.name());
                    case null, default -> { }
                }
            }
        }
        if (node instanceof Ast.ClassDecl klass) fields(unit, klass, names, new HashSet<>());
        if (node instanceof Ast.MethodDecl method && method.explicitReceiverType() != null) {
            fields(unit, method.explicitReceiverType().name(), names, new HashSet<>());
        }
        return names;
    }

    /** The fields that the methods of a class can use without {@code self}. */
    private void fields(String owner, Ast.ClassDecl klass, List<String> names, Set<String> seen) {
        if (!seen.add(owner + "\0" + klass.name())) return;
        for (Ast.FieldDecl field : klass.fields()) names.add(field.name());
        for (Ast.TypeRef parent : klass.parents()) fields(owner, parent.name(), names, seen);
    }

    private void fields(String owner, String name, List<String> names, Set<String> seen) {
        Ast.Program program = programs.get(owner);
        for (Ast.ModuleDecl each : program.modules()) {
            for (Ast.Decl declaration : each.declarations()) {
                if (declaration instanceof Ast.ClassDecl klass && klass.name().equals(name)) {
                    fields(owner, klass, names, seen);
                    return;
                }
            }
        }
        for (Ast.ImportDecl each : program.imports()) {
            if (!each.kind().isClass() || each.wildcard()) continue;
            for (String source : each.names()) {
                if (!ImportRules.localName(each, source).equals(name)) continue;
                String target = resolver.target(owner, each);
                if (target != null && seen.add(target + "\0import " + source)) fields(target, source, names, seen);
            }
        }
    }

    /** What {@code is}, pattern tests and captures in the conditions of a statement bind. */
    private static List<String> tested(Object node) {
        List<String> names = new ArrayList<>();
        ArrayDeque<Object> open = new ArrayDeque<>(SealedActorState.children(node));
        while (!open.isEmpty()) {
            Object next = open.pop();
            if (next instanceof Ast.LambdaExpr || next instanceof Ast.Stmt) continue;
            if (next instanceof Ast.TypeTestExpr test && test.binding() != null) names.add(test.binding());
            if (next instanceof Ast.PatternTestExpr test) bound(test.pattern(), names);
            if (next instanceof Ast.CaptureExpr capture) names.add(capture.name());
            open.addAll(SealedActorState.children(next));
        }
        return names;
    }

    private static void bound(Object pattern, List<String> names) {
        switch (pattern) {
            case Ast.BindingPattern each -> names.add(each.name());
            case Ast.TypePattern each -> names.add(each.binding());
            case Ast.StructuralPattern each -> names.add(each.binding());
            case Ast.SequencePattern each -> {
                names.add(each.tail());
                each.elements().forEach(element -> names.add(element.binding()));
            }
            default -> { }
        }
        for (Object part : SealedActorState.children(pattern)) {
            if (part instanceof Ast.Pattern || part instanceof Ast.RecordFieldPattern || part instanceof List<?>) {
                bound(part, names);
            }
        }
    }

    /** The value of a constant that the current file uses; one from another file is remembered. */
    private Object used(Key key) {
        Object value = value(key);
        if (!key.unit().equals(unit)) used.computeIfAbsent(unit, ignored -> new TreeMap<>()).put(key.toString(), value);
        return value;
    }

    private static List<String> namesOf(Ast.Stmt statement) {
        return switch (statement) {
            case Ast.BindingStmt binding -> List.of(binding.name());
            case Ast.DestructureStmt group -> group.bindings().stream().map(Ast.DestructureBinding::name).toList();
            default -> List.of();
        };
    }

    private static Set<String> with(Set<String> bound, String name) {
        return name == null ? bound : with(bound, List.of(name));
    }

    private static Set<String> with(Set<String> bound, List<String> names) {
        if (names.isEmpty()) return bound;
        Set<String> all = new HashSet<>(bound);
        for (String name : names) if (name != null) all.add(name);
        return all;
    }

    private static Object read(RecordComponent part, Object record) {
        try {
            return part.getAccessor().invoke(record);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
    }

    // ---- values ----

    private static final Map<String, Class<?>> PRIMITIVES = Map.of("int", Long.class, "double", Double.class,
            "float", Double.class, "bool", Boolean.class, "String", String.class, "string", String.class);
    private static final Set<String> OWNERSHIP = Set.of("take");

    /** The value of a constant. Those it depends on come first, one by one, so a long chain needs no deep stack. */
    private Object value(Key key) {
        ArrayDeque<Key> open = new ArrayDeque<>(List.of(key));
        String beforeUnit = unit;
        String before = module;
        while (!open.isEmpty()) {
            Key next = open.peek();
            if (values.containsKey(next)) {
                open.pop();
                continue;
            }
            unit = next.unit();
            module = next.module();
            Ast.ConstDecl constant = declared.get(next);
            Key needed = firstUnknown(constant.value());
            if (needed == null) values.put(next, checked(constant));
            else if (open.contains(needed)) {
                throw refused("E_CONST_CYCLE: the value of " + needed.name() + " depends on itself");
            } else open.push(needed);
        }
        unit = beforeUnit;
        module = before;
        return values.get(key);
    }

    private Key firstUnknown(Object node) {
        if (target(node, Set.of()) instanceof Key key) return values.containsKey(key) ? null : key;
        for (Object part : SealedActorState.children(node)) {
            if (part instanceof Ast.TypeRef) continue;
            Key found = firstUnknown(part);
            if (found != null) return found;
        }
        return null;
    }

    private Object checked(Ast.ConstDecl constant) {
        Class<?> type = constant.type() == null ? null : primitive(constant.type(), new HashSet<>());
        if (constant.type() != null && type == null) {
            throw refused("E_CONST_TYPE: " + constant.name() + " must be an int, a double, a bool or a String");
        }
        if (environment(constant.value()) instanceof List<?> arguments) {
            return atStart(constant.name(), type, arguments);
        }
        Object value = fold(constant.value(), true);
        if (type != null && !type.isInstance(value)) {
            throw refused("E_CONST_TYPE: " + constant.name() + " is declared " + kind(type)
                    + ", but its value is " + kind(value.getClass()));
        }
        if (value instanceof String text && text.length() > MAX_TEXT) {
            throw refused("E_CONST: the text of " + constant.name() + " is too long");
        }
        return value;
    }

    /** What {@code std.env.read_env} or {@code os.read_env} is given, or null if it is another expression. */
    private List<Ast.Expr> environment(Ast.Expr expression) {
        if (!(expression instanceof Ast.CallExpr call) || !(call.callee() instanceof Ast.MemberExpr member)
                || !member.member().equals("read_env")) return null;
        String root = member.receiver() instanceof Ast.NameExpr name && name.name().equals("os") ? "os"
                : member.receiver() instanceof Ast.MemberExpr inner && inner.member().equals("env")
                && inner.receiver() instanceof Ast.NameExpr name && name.name().equals("std") ? "std" : null;
        // A module, a class or an import of this name is something else.
        boolean own = root == null || homes.get(unit).containsKey(root) || declares(unit, null, root)
                || programs.get(unit).imports().stream().anyMatch(each -> bindsName(each, root))
                || target(new Ast.NameExpr(root), Set.of()) != null;
        return own ? null : call.arguments();
    }

    private Variable atStart(String constant, Class<?> type, List<?> arguments) {
        if (type != null && type != String.class) {
            throw refused("E_CONST_TYPE: " + constant + " is declared " + kind(type)
                    + ", but an environment variable is a String");
        }
        if (arguments.size() != 1) {
            throw refused("E_CONST: read_env takes the name of one environment variable");
        }
        if (fold((Ast.Expr) arguments.getFirst(), true) instanceof String name) return new Variable(name);
        throw refused("E_CONST_TYPE: the name of an environment variable is a String");
    }

    private Class<?> primitive(Ast.TypeRef type, Set<String> seen) {
        if (!type.arguments().isEmpty() || !seen.add(type.name())) return null;
        Class<?> known = PRIMITIVES.get(type.name());
        if (known != null) return known;
        for (String home : module == null ? List.of(Parser.ROOT_MODULE) : List.of(module, Parser.ROOT_MODULE)) {
            for (Ast.ModuleDecl each : programs.get(unit).modules()) {
                if (!each.name().equals(home)) continue;
                for (Ast.Decl declaration : each.declarations()) {
                    if (declaration instanceof Ast.TypeAliasDecl alias && alias.name().equals(type.name())) {
                        return primitive(alias.target(), seen);
                    }
                }
            }
        }
        return null;
    }

    /** A part that does not run gives some value of the right type, so only the part that runs can overflow. */
    private Object fold(Ast.Expr expression, boolean runs) {
        if (environment(expression) != null) {
            throw refused("E_CONST: read_env can only be the whole value of a constant");
        }
        Object value = target(expression, Set.of()) instanceof Key key ? known(key)
                : switch (expression) {
            case Ast.LiteralExpr literal when PRIMITIVES.containsValue(
                    literal.value() == null ? null : literal.value().getClass()) -> literal.value();
            case Ast.NameExpr name -> throw refused("E_UNBOUND: no constant " + name.name());
            case Ast.UnaryExpr unary -> unary(unary.operator(), fold(unary.operand(), runs));
            case Ast.BinaryExpr binary -> {
                Object left = fold(binary.left(), runs);
                boolean decided = switch (binary.operator()) {
                    case "&&", "and" -> Boolean.FALSE.equals(left);
                    case "||", "or" -> Boolean.TRUE.equals(left);
                    default -> false;
                };
                yield binary(binary.operator(), left, fold(binary.right(), runs && !decided));
            }
            case Ast.ConditionalExpr choice -> {
                if (!(fold(choice.condition(), runs) instanceof Boolean test)) {
                    throw refused("E_CONST_TYPE: the test of an `if` is a bool");
                }
                Object yes = fold(choice.whenTrue(), runs && test);
                Object no = fold(choice.whenFalse(), runs && !test);
                if (yes.getClass() != no.getClass()) {
                    throw refused("E_CONST_TYPE: both values of an `if` have the same type");
                }
                yield test ? yes : no;
            }
            default -> throw refused(
                    "E_CONST: the value of a constant is made of literals, other constants and operators");
        };
        return runs ? value : sample(value);
    }

    private Object known(Key key) {
        Object value = used(key);
        if (value instanceof Variable) {
            throw refused("E_CONST: " + key.name()
                    + " has its value when the program starts, so no other constant can use it");
        }
        return value;
    }

    private static Object sample(Object value) {
        return switch (value) {
            case Long ignored -> 1L;
            case Double ignored -> 1.0;
            case Boolean ignored -> true;
            default -> "";
        };
    }

    private static Object unary(String operator, Object value) {
        return switch (value) {
            case Long number when operator.equals("-") -> {
                if (number == Long.MIN_VALUE) throw overflow();
                yield -number;
            }
            case Long number when operator.equals("~") -> ~number;
            case Double number when operator.equals("-") -> -number;
            case Boolean flag when operator.equals("!") || operator.equals("not") -> !flag;
            default -> throw refused("E_CONST_TYPE: " + operator + " cannot be used on " + kind(value.getClass())
                    + " in a constant");
        };
    }

    /** An operator on two values, with the meaning it has in a function. */
    private static Object binary(String operator, Object left, Object right) {
        if (left instanceof Long a && right instanceof Long b && !operator.equals("/")) return integer(operator, a, b);
        if (left instanceof Boolean a && right instanceof Boolean b) {
            return switch (operator) {
                case "&&", "and" -> a && b;
                case "||", "or" -> a || b;
                case "==", "eq" -> a.equals(b);
                case "!=", "neq", "^^", "xor" -> !a.equals(b);
                default -> throw wrong(operator, left, right);
            };
        }
        if (left instanceof String a && right instanceof String b) {
            return switch (operator) {
                case "+" -> {
                    if (a.length() + b.length() > MAX_TEXT) {
                        throw refused("E_CONST: the text of a constant is too long");
                    }
                    yield a + b;
                }
                case "==", "eq" -> a.equals(b);
                case "!=", "neq" -> !a.equals(b);
                default -> throw wrong(operator, left, right);
            };
        }
        if (!(left instanceof Number first && right instanceof Number second)) throw wrong(operator, left, right);
        double a = first.doubleValue();
        double b = second.doubleValue();
        switch (operator) {
            case "+": return a + b;
            case "-": return a - b;
            case "*": return a * b;
            case "/": return a / b;
            default: break;
        }
        boolean result = switch (operator) {
            case "==", "eq" -> a == b;
            case "!=", "neq" -> a != b;
            case "<" -> a < b;
            case "<=" -> a <= b;
            case ">" -> a > b;
            case ">=" -> a >= b;
            default -> throw wrong(operator, left, right);
        };
        // The conversion of a large int could change the answer.
        for (Object side : List.of(left, right)) {
            if (side instanceof Long number && (number > 1L << 53 || number < -(1L << 53))) {
                throw refused("E_CONST_TYPE: this int is too large to compare with a double");
            }
        }
        return result;
    }

    private static Object integer(String operator, long a, long b) {
        try {
            return switch (operator) {
                case "+" -> Math.addExact(a, b);
                case "-" -> Math.subtractExact(a, b);
                case "*" -> Math.multiplyExact(a, b);
                case "&" -> a & b;
                case "|" -> a | b;
                case "^^" -> a ^ b;
                case "<<<" -> a << shift(b);
                case ">>>" -> a >>> shift(b);
                case "ashr" -> a >> shift(b);
                case "==", "eq" -> a == b;
                case "!=", "neq" -> a != b;
                case "<" -> a < b;
                case "<=" -> a <= b;
                case ">" -> a > b;
                case ">=" -> a >= b;
                default -> throw refused("E_CONST_TYPE: " + operator + " cannot be used on two ints in a constant");
            };
        } catch (ArithmeticException tooLarge) {
            throw overflow();
        }
    }

    private static long shift(long by) {
        if (by < 0 || by > 63) throw refused("E_CONST_OVERFLOW: a shift is by 0 to 63 bits");
        return by;
    }

    private static String kind(Class<?> type) {
        return type == Long.class ? "an int" : type == Double.class ? "a double"
                : type == Boolean.class ? "a bool" : "a String";
    }

    private static IllegalArgumentException wrong(String operator, Object left, Object right) {
        return refused("E_CONST_TYPE: " + operator + " cannot be used on " + kind(left.getClass()) + " and "
                + kind(right.getClass()) + " in a constant");
    }

    private static IllegalArgumentException overflow() {
        return refused("E_CONST_OVERFLOW: the value does not fit in an int");
    }

    private static IllegalArgumentException refused(String message) { return new IllegalArgumentException(message); }
}
