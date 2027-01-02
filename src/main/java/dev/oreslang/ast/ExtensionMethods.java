package dev.oreslang.ast;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Extension methods v1 (atto-spec proposals/extension-methods-v1.md) for
 * {@code int}, {@code bool} and {@code string} receivers.
 *
 * <p>An extension is an ordinary file-root function whose first parameter is
 * {@code self}. Its name contains '$', which source cannot spell, so the
 * function, member and extension namespaces cannot meet (rule I5). The type
 * checker resolves {@code value.name(args)} and replaces it by a direct call of
 * that function. Ownership, effects, pruning and execution therefore see
 * nothing but functions and calls.
 */
public final class ExtensionMethods {
    private static final String PREFIX = "$extension$";

    /** Members of each supported receiver (rule D4). Arity and signature do not matter. */
    private static final Map<String, Set<String>> MEMBERS = Map.of(
            "int", Set.of("to_string", "size"),
            "bool", Set.of("to_string", "size"),
            "string", Set.of("to_string", "size", "length", "trim", "codepoints", "utf8_bytes",
                    "starts_with", "ends_with", "contains_literal", "replace_literal",
                    "split_literal", "is_identifier", "is_route_segment"));
    /** Compiler-owned names, for every receiver (rule D6). */
    private static final Set<String> RESERVED = Set.of("call", "apply", "init", "receive");
    private static final Set<String> OTHER_SCALARS = Set.of("i8", "i16", "i32", "u8", "u16", "u32", "u64",
            "uint", "bigint", "f32", "f64", "float", "decimal", "complex64", "complex128", "complex");

    private ExtensionMethods() { }

    /** The name of the function that a declaration of {@code method} becomes. */
    public static String functionName(String method) { return PREFIX + method; }

    /** A local binding for one {@code import extension} selection; {@code ordinal} keeps bindings apart. */
    public static String importName(int ordinal, String method) { return PREFIX + ordinal + "$" + method; }

    public static boolean isExtension(String name) { return name != null && name.startsWith(PREFIX); }

    /** The method name behind {@link #functionName} or {@link #importName}. */
    public static String methodName(String name) { return name.substring(name.lastIndexOf('$') + 1); }

    /** {@code message} with the names that source spells. */
    public static String readable(String message) {
        return message.replaceAll("(?:\\$imports\\$[.]|imports::)?\\$extension\\$(?:[0-9]+\\$)?", "");
    }

    /** Whether {@code receiver} itself has a member {@code name}; then only members are considered (rule C2). */
    public static boolean isMember(String receiver, String name) {
        return MEMBERS.getOrDefault(receiver, Set.of()).contains(name);
    }

    /** Rules D4, D6 and I4. */
    public static void requireFreeName(String receiver, String name) {
        if (!RESERVED.contains(name) && !isMember(receiver, name)) return;
        throw new IllegalArgumentException("E_EXTENSION_SHADOWS_MEMBER: an extension on '" + receiver
                + "' cannot be named '" + name + "'; " + (RESERVED.contains(name)
                        ? "that name belongs to the compiler" : "'" + receiver + "' has a member with that name"));
    }

    /**
     * The canonical receiver of an extension declared among {@code declarations}:
     * "int", "bool" or "string". Transparent aliases of this file are followed.
     */
    public static String receiver(Ast.TypeRef written, boolean mutable, List<Ast.Decl> declarations,
                                  List<Ast.ImportDecl> imports) {
        Ast.TypeRef type = written;
        Set<String> followed = new HashSet<>();
        Ast.Decl declared = declaration(type, declarations);
        while (declared instanceof Ast.TypeAliasDecl alias && alias.genericParameters().isEmpty()
                && type.arguments().isEmpty() && followed.add(alias.name())) {
            type = alias.target();
            declared = declaration(type, declarations);
        }
        String name = type.name();
        boolean plain = type.arguments().isEmpty() && !type.inferArguments();
        if (plain && declared instanceof Ast.EnumDecl) {
            if (mutable) throw receiverRefused(written, "only a struct or class receiver may be 'mut self'");
            throw owned(written);
        }
        if (plain && declared instanceof Ast.ClassDecl klass && klass.actorKind() == Ast.ActorKind.NONE
                && klass.genericParameters().isEmpty()) {
            throw owned(written);
        }
        if (!plain || declared != null) {
            throw receiverRefused(written, "a receiver is a built-in scalar, string, or a plain struct, class or enum");
        }
        String canonical = builtin(type);
        if (mutable && (canonical != null || OTHER_SCALARS.contains(name))) {
            throw receiverRefused(written, "a scalar or string receiver cannot be 'mut self'");
        }
        if (canonical != null) return canonical;
        boolean nominalImport = imports.stream().anyMatch(use ->
                use.wildcard() && name.startsWith(use.namespace() + ".")
                        || Set.of(Ast.ImportKind.CLASS, Ast.ImportKind.STRUCT, Ast.ImportKind.TYPE,
                                Ast.ImportKind.TYPES).contains(use.kind()) && !use.wildcard()
                                && dev.oreslang.imports.ImportRules.exposedBindings(use).contains(name));
        if (nominalImport || OTHER_SCALARS.contains(name)) {
            throw new IllegalArgumentException("E_UNSUPPORTED: this compiler supports extensions on int, bool and "
                    + "string only, not on '" + name + "'");
        }
        throw receiverRefused(written, "a receiver is a built-in scalar, string, or a plain struct, class or enum");
    }

    /** The receiver that {@code type} spells directly, or null. */
    public static String builtin(Ast.TypeRef type) {
        if (!type.arguments().isEmpty() || type.inferArguments()) return null;
        return switch (type.name()) {
            case "int", "i64" -> "int";
            case "bool", "Bool" -> "bool";
            case "string", "String" -> "string";
            default -> null;
        };
    }

    private static Ast.Decl declaration(Ast.TypeRef type, List<Ast.Decl> declarations) {
        for (Ast.Decl declaration : declarations) {
            String name = switch (declaration) {
                case Ast.ClassDecl klass -> klass.name();
                case Ast.InterfaceDecl iface -> iface.name();
                case Ast.EnumDecl enumeration -> enumeration.name();
                case Ast.TypeAliasDecl alias -> alias.name();
                default -> null;
            };
            if (type.name().equals(name)) return declaration;
        }
        return null;
    }

    private static IllegalArgumentException receiverRefused(Ast.TypeRef receiver, String reason) {
        String written = receiver.name().startsWith("$") ? "this type" : "'" + receiver.name() + "'";
        return new IllegalArgumentException("E_EXTENSION_RECEIVER: " + written + " cannot be extended; " + reason);
    }

    private static IllegalArgumentException owned(Ast.TypeRef receiver) {
        return new IllegalArgumentException("E_EXTENSION_OWNED: '" + receiver.name()
                + "' is declared in this file; write an ordinary mtd");
    }

    /** Whether {@code node} names {@code name} anywhere. */
    public static boolean mentions(Object node, String name) {
        if (node instanceof Ast.NameExpr reference) return reference.name().equals(name);
        if (node instanceof List<?> items) return items.stream().anyMatch(item -> mentions(item, name));
        if (!(node instanceof Record)) return false;
        try {
            for (RecordComponent component : node.getClass().getRecordComponents()) {
                if (mentions(component.getAccessor().invoke(node), name)) return true;
            }
            return false;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** The receiver of an already accepted extension function. */
    public static String receiverOf(Ast.FunctionDecl extension) {
        return extension.parameters().getFirst().type().name();
    }

    /** The extension {@code method} that {@code module} declares, or null. */
    public static Ast.FunctionDecl find(Ast.ModuleDecl module, String method) {
        for (Ast.Decl declaration : module.declarations()) {
            if (declaration instanceof Ast.FunctionDecl fn && fn.name().equals(functionName(method))) return fn;
        }
        return null;
    }

    /**
     * The program with each key of {@code calls} replaced by its value. Parts
     * without a replaced call are shared, so their identity does not change.
     */
    public static Ast.Program replaceCalls(Ast.Program program, IdentityHashMap<Ast.Expr, Ast.Expr> calls) {
        return calls.isEmpty() ? program : (Ast.Program) replace(program, calls, new IdentityHashMap<>());
    }

    /**
     * {@code node} with each key of {@code nodes} replaced by its value, and each statement of {@code statements} by
     * its list. A replacement may hold parts of what it replaces, but not the whole.
     */
    public static Object replaceNodes(Object node, IdentityHashMap<Object, Object> nodes,
                                      IdentityHashMap<Ast.Stmt, List<Ast.Stmt>> statements) {
        IdentityHashMap<Object, Object> all = new IdentityHashMap<>(nodes);
        all.putAll(statements);
        return replace(node, all, new IdentityHashMap<>());
    }

    private static Object replace(Object node, IdentityHashMap<?, ?> calls,
                                  IdentityHashMap<Object, Object> done) {
        if (!(node instanceof Record || node instanceof List || node instanceof Map)) return node;
        Object known = done.get(node);
        if (known != null) return known;
        Object result;
        // The replacement still holds the original receiver and arguments.
        Object source = node;
        while (source instanceof Record && calls.containsKey(source)) source = calls.get(source);
        if (source instanceof List<?> list) {
            List<Object> items = new ArrayList<>(list.size());
            boolean changed = false;
            for (Object item : list) {
                Object next = replace(item, calls, done);
                changed |= next != item;
                if (item instanceof Ast.Stmt && next instanceof List<?> several) items.addAll(several);
                else items.add(next);
            }
            result = changed ? java.util.Collections.unmodifiableList(items) : list;
        } else if (source instanceof Map<?, ?> map) {
            Map<Object, Object> entries = new LinkedHashMap<>();
            boolean changed = false;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                Object next = replace(entry.getValue(), calls, done);
                changed |= next != entry.getValue();
                entries.put(entry.getKey(), next);
            }
            result = changed ? java.util.Collections.unmodifiableMap(entries) : map;
        } else {
            result = replaceComponents((Record) source, calls, done);
        }
        done.put(node, result);
        return result;
    }

    private static Object replaceComponents(Record node, IdentityHashMap<?, ?> calls,
                                            IdentityHashMap<Object, Object> done) {
        RecordComponent[] components = node.getClass().getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        boolean changed = false;
        try {
            for (int i = 0; i < components.length; i++) {
                types[i] = components[i].getType();
                Object value = components[i].getAccessor().invoke(node);
                values[i] = replace(value, calls, done);
                changed |= values[i] != value;
            }
            return changed ? node.getClass().getDeclaredConstructor(types).newInstance(values) : node;
        } catch (InvocationTargetException refused) {
            if (refused.getCause() instanceof RuntimeException cause) throw cause;
            throw new IllegalStateException(refused);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
