package dev.oreslang.types;

import dev.oreslang.ast.Ast;
import dev.oreslang.types.Types.Generic;
import dev.oreslang.types.Types.ListType;
import dev.oreslang.types.Types.Named;
import dev.oreslang.types.Types.Record;
import dev.oreslang.types.Types.Tuple;
import dev.oreslang.types.Types.Type;
import dev.oreslang.types.Types.Union;
import java.lang.reflect.RecordComponent;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Finds the generic parameters whose values end up in a {@code Channel<T>}.
 *
 * <p>{@code Channel<T>} is checked where it is written. Inside a generic
 * declaration T is still abstract there, so the rule that a channel cannot
 * carry callables has to be repeated where T receives a concrete type. This
 * class records which parameters need that second check:
 *
 * <ul>
 *   <li>for a class or alias: T appears in a channel type of a field, parent or
 *       alias target, directly or through another such class or alias;</li>
 *   <li>for a callable: T appears in a channel type of its signature or body, or
 *       is passed on to such a parameter of another generic callable.</li>
 * </ul>
 *
 * <p>Both sets only grow over a finite set of names, so the fixed points end,
 * also for recursive and mutually recursive declarations.
 */
final class ChannelPayloadGenerics {
    /** One checked call: which concrete or caller-generic type each callee parameter received. */
    private record Call(Object caller, Object callee, Map<String, Type> bindings, String label) {}

    private final java.util.function.Function<String, Ast.ClassDecl> classes;
    private final java.util.function.Function<String, Ast.TypeAliasDecl> aliases;
    private final Map<Object, Set<String>> nominal = new IdentityHashMap<>();
    private final Map<Object, Set<String>> callables = new IdentityHashMap<>();
    private final List<Call> calls = new ArrayList<>();

    ChannelPayloadGenerics(
            java.util.function.Function<String, Ast.ClassDecl> classes,
            java.util.function.Function<String, Ast.TypeAliasDecl> aliases) {
        this.classes = classes;
        this.aliases = aliases;
    }

    /** The class parameters that reach a channel stored in its instances. */
    Set<String> ofClass(Ast.ClassDecl klass) {
        return klass.genericParameters().isEmpty() ? Set.of() : ofNominal(klass);
    }

    void recordCall(Object caller, Object callee, Map<String, Type> bindings, String label) {
        if (!bindings.isEmpty()) calls.add(new Call(caller, callee, Map.copyOf(bindings), label));
    }

    interface Violation {
        void check(Type actual, String label);
    }

    /** Checks every recorded call once all bodies are known. */
    void checkCalls(Violation violation) {
        for (Call call : calls) {
            callables.computeIfAbsent(call.callee(), this::ofCallable);
            if (call.caller() != null) callables.computeIfAbsent(call.caller(), this::ofCallable);
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Call call : calls) {
                if (call.caller() == null) continue;
                Set<String> caller = callables.get(call.caller());
                for (String parameter : callables.get(call.callee())) {
                    Type actual = call.bindings().get(parameter);
                    if (actual != null) changed |= addGenerics(actual, caller);
                }
            }
        }
        for (Call call : calls) {
            for (String parameter : callables.get(call.callee())) {
                Type actual = call.bindings().get(parameter);
                if (actual != null) violation.check(actual, call.label());
            }
        }
    }

    private Set<String> ofCallable(Object declaration) {
        Set<String> found = new LinkedHashSet<>();
        collect(declaration, found, null);
        return found;
    }

    private Set<String> ofNominal(Object declaration) {
        Set<String> known = nominal.get(declaration);
        if (known != null) return known;
        // Collect everything reachable first, then grow all sets together:
        // a depth-first answer would be incomplete for recursive classes.
        ArrayDeque<Object> pending = new ArrayDeque<>();
        List<Object> reached = new ArrayList<>();
        pending.add(declaration);
        nominal.put(declaration, new LinkedHashSet<>());
        while (!pending.isEmpty()) {
            Object next = pending.remove();
            reached.add(next);
            collect(shape(next), new HashSet<>(), pending);
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Object next : reached) {
                changed |= collect(shape(next), nominal.get(next), new ArrayDeque<>());
            }
        }
        return nominal.get(declaration);
    }

    private static Object shape(Object declaration) {
        return declaration instanceof Ast.ClassDecl klass
                ? List.of(klass.fields(), klass.parents())
                : ((Ast.TypeAliasDecl) declaration).target();
    }

    /**
     * Adds every type name written inside a channel type to {@code found}. Names
     * that are not generic parameters are harmless: no binding exists for them.
     * With {@code discovered}, new classes and aliases are queued there instead
     * of being resolved at once.
     */
    private boolean collect(Object node, Set<String> found, ArrayDeque<Object> discovered) {
        boolean changed = false;
        if (node instanceof Ast.TypeRef ref) {
            if (ref.name().equals("Channel")) {
                for (Ast.TypeRef argument : ref.arguments()) changed |= addNames(argument, found);
            } else {
                Object declared = declarationOf(ref.name());
                if (declared != null && !ref.arguments().isEmpty()) {
                    if (discovered == null) {
                        ofNominal(declared);
                    } else if (!nominal.containsKey(declared)) {
                        nominal.put(declared, new LinkedHashSet<>());
                        discovered.add(declared);
                    }
                    List<String> parameters = parametersOf(declared);
                    Set<String> carried = nominal.get(declared);
                    for (int i = 0; i < parameters.size() && i < ref.arguments().size(); i++) {
                        // A named argument may stand at any position, so it
                        // counts when any parameter of the type is carried.
                        boolean named = ref.arguments().get(i).isNamedParameter();
                        if (named ? !carried.isEmpty() : carried.contains(parameters.get(i))) {
                            changed |= addNames(ref.arguments().get(i), found);
                        }
                    }
                }
            }
            for (Ast.TypeRef argument : ref.arguments()) changed |= collect(argument, found, discovered);
            return changed;
        }
        if (node instanceof Ast.CallExpr call
                && call.callee() instanceof Ast.MemberExpr member
                && member.member().equals("new")
                && member.receiver() instanceof Ast.NameExpr factory
                && factory.name().equals("Channel")) {
            for (Ast.TypeRef argument : call.typeArguments()) changed |= addNames(argument, found);
        }
        if (node instanceof Collection<?> items) {
            for (Object item : items) changed |= collect(item, found, discovered);
        } else if (node instanceof java.lang.Record record
                && record.getClass().getName().startsWith("dev.oreslang.ast.")) {
            for (RecordComponent component : record.getClass().getRecordComponents()) {
                Class<?> kind = component.getType();
                if (kind.isPrimitive() || kind == String.class || kind.isEnum()) continue;
                try {
                    changed |= collect(component.getAccessor().invoke(record), found, discovered);
                } catch (ReflectiveOperationException failure) {
                    throw new IllegalStateException(failure);
                }
            }
        }
        return changed;
    }

    private Object declarationOf(String name) {
        Ast.TypeAliasDecl alias = aliases.apply(name);
        return alias != null ? alias : classes.apply(name);
    }

    private static List<String> parametersOf(Object declaration) {
        return declaration instanceof Ast.ClassDecl klass
                ? klass.genericParameters()
                : ((Ast.TypeAliasDecl) declaration).genericParameters();
    }

    private static boolean addNames(Ast.TypeRef ref, Set<String> found) {
        boolean changed = ref.arguments().isEmpty() && found.add(ref.name());
        for (Ast.TypeRef argument : ref.arguments()) changed |= addNames(argument, found);
        return changed;
    }

    private static boolean addGenerics(Object type, Set<String> found) {
        if (type instanceof Generic generic) return found.add(generic.name());
        boolean changed = false;
        if (type instanceof Collection<?> items) {
            for (Object item : items) changed |= addGenerics(item, found);
        } else if (type instanceof Map<?, ?> members) {
            for (Object member : members.values()) changed |= addGenerics(member, found);
        } else if (type instanceof Named named) {
            changed = addGenerics(named.arguments(), found);
        } else if (type instanceof Tuple tuple) {
            changed = addGenerics(tuple.elements(), found);
        } else if (type instanceof Union union) {
            changed = addGenerics(union.options(), found);
        } else if (type instanceof ListType list) {
            changed = addGenerics(list.element(), found);
        } else if (type instanceof Record record) {
            changed = addGenerics(record.members(), found);
        }
        return changed;
    }
}
