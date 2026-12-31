package dev.oreslang.runtime;

import dev.oreslang.ast.Ast;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A guard whose body is ordinary statements over sealed slots, at least one of
 * which is an {@code Array} of scalars. The state binder is never a guest
 * object: each {@code s.field} becomes a scoped name for that slot. An Array
 * slot is lent for the length of the block and a scalar slot is a local that
 * is stored back when the block ends.
 *
 * <p>A critical-write guard is not a transaction, so a change made before the
 * block throws stays, exactly as for a guarded call.</p>
 */
public final class GuardedStateBlocks {
    private static final String SLOT = "$sealed_state_slot$";

    private GuardedStateBlocks() { }

    /** {@code slots} maps each scoped name to its sealed field. */
    public record Site(Map<String, Ast.ProtectedStateField> slots, boolean write, List<Ast.Stmt> body) { }

    private static IllegalArgumentException denied(String detail) {
        return new IllegalArgumentException("ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED: guarded block " + detail);
    }

    public static boolean arraySlot(Ast.TypeRef type) {
        return type.name().equals("Array") && !type.inferArguments() && type.arguments().size() == 1
                && SealedOwnedState.scalar(type.arguments().getFirst());
    }

    /** The block this guard runs, or null when another guard profile owns it. */
    public static Site site(Ast.ClassDecl actor, Ast.RuntimeCallExpr guard) {
        if (!SealedOwnedState.selected(actor) || guard.arguments().size() != 1
                || !(guard.arguments().getFirst() instanceof Ast.LambdaExpr callback)
                || callback.parameters().size() != 1) return null;
        String binder = callback.parameters().getFirst().name();
        boolean usesArray = actor.sealedStateFields().stream()
                .anyMatch(field -> arraySlot(field.type()) && mentions(callback, binder, field.name()));
        if (!usesArray || SealedOwnedState.transfersOnly(actor, guard)) return null;
        if (callback.nonLexical() || callback.parameters().getFirst().mutable()
                || !callback.parameters().getFirst().type().name().equals("$infer$")
                || callback.declaredReturnType() != null)
            throw denied("requires one inferred inline state binder");
        boolean write = guard.operation().equals(SealedScalarState.WRITE);
        Map<String, Ast.ProtectedStateField> slots = new LinkedHashMap<>();
        List<Ast.Stmt> body = callback.expressionBody() != null
                ? List.of(new Ast.ReturnStmt(callback.expressionBody())) : callback.blockBody();
        List<Ast.Stmt> scoped = new ArrayList<>();
        for (Ast.Stmt statement : body) scoped.add((Ast.Stmt) rewrite(statement, actor, binder, slots));
        return new Site(slots, write, List.copyOf(scoped));
    }

    private static boolean mentions(Object node, String binder, String field) {
        if (node instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr name
                && name.name().equals(binder) && member.member().equals(field)) return true;
        if (node instanceof Iterable<?> items) {
            for (Object item : items) if (mentions(item, binder, field)) return true;
            return false;
        }
        if (!(node instanceof Record record)) return false;
        for (RecordComponent component : record.getClass().getRecordComponents())
            if (mentions(read(record, component), binder, field)) return true;
        return false;
    }

    private static Object rewrite(Object node, Ast.ClassDecl actor, String binder,
                                  Map<String, Ast.ProtectedStateField> slots) {
        if (node instanceof Ast.LambdaExpr) throw denied("cannot contain a nested callable");
        if (node instanceof Ast.BindingStmt binding && reserved(binding.name(), binder)
                || node instanceof Ast.ForOfStmt loop && reserved(loop.bindingName(), binder))
            throw denied("cannot rebind its state binder");
        if (node instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr name
                && name.name().equals(binder)) {
            Ast.ProtectedStateField field = actor.sealedStateFields().stream()
                    .filter(slot -> slot.name().equals(member.member())).findFirst()
                    .orElseThrow(() -> denied("names an unknown state field"));
            if (!arraySlot(field.type()) && !SealedOwnedState.scalar(field.type()))
                throw denied("may use only scalar and scalar Array slots");
            slots.put(SLOT + field.name(), field);
            return new Ast.NameExpr(SLOT + field.name());
        }
        if (node instanceof Ast.NameExpr name && reserved(name.name(), binder))
            throw denied("cannot use the state or actor as a value");
        if (node instanceof List<?> items) {
            List<Object> copy = new ArrayList<>(items.size());
            for (Object item : items) copy.add(rewrite(item, actor, binder, slots));
            return copy;
        }
        if (!(node instanceof Record record) || node instanceof Ast.TypeRef) return node;
        RecordComponent[] components = record.getClass().getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        boolean changed = false;
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            Object before = read(record, components[i]);
            values[i] = rewrite(before, actor, binder, slots);
            changed |= values[i] != before && !values[i].equals(before);
        }
        if (!changed) return node;
        try {
            return record.getClass().getDeclaredConstructor(types).newInstance(values);
        } catch (InvocationTargetException failure) {
            throw denied("has an unsupported shape: " + failure.getCause().getMessage());
        } catch (ReflectiveOperationException failure) {
            throw denied("has an unsupported shape");
        }
    }

    private static boolean reserved(String name, String binder) {
        return binder.equals(name) || "self".equals(name) || name != null && name.startsWith(SLOT);
    }

    private static Object read(Record record, RecordComponent component) {
        try {
            return component.getAccessor().invoke(record);
        } catch (ReflectiveOperationException failure) {
            throw denied("has an unreadable shape");
        }
    }
}
