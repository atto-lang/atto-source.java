package dev.oreslang.ast;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;

/** Type-only, exact program/expression identity ledger. Not execution authority:
 * full ownership and compiler admission remain independently required.
 */
public final class CheckedTrapPlansV2 {
    private CheckedTrapPlansV2() {}
    public enum Mode { LEGACY, PRESERVE_INT_OPTION, OPTION_INT, RESULT_OPTION_INT }
    private static final ReferenceQueue<Ast.Program> DEAD = new ReferenceQueue<>();
    private static final Map<Key, Map<Ast.TrapExpr, Mode>> PLANS = new HashMap<>();
    private static final class Key extends WeakReference<Ast.Program> {
        private final int hash;
        Key(Ast.Program program, ReferenceQueue<Ast.Program> queue) {
            super(Objects.requireNonNull(program), queue);
            hash = System.identityHashCode(program);
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            if (this == other) return true;
            return other instanceof Key k && get() != null && get() == k.get();
        }
    }
    private static void expunge() {
        java.lang.ref.Reference<? extends Ast.Program> key;
        while ((key = DEAD.poll()) != null) PLANS.remove(key);
    }
    public static synchronized void publish(Ast.Program program, Map<Ast.TrapExpr, Mode> plans) {
        IdentityHashMap<Ast.TrapExpr, Mode> copy = new IdentityHashMap<>();
        plans.forEach((expr, mode) -> {
            Objects.requireNonNull(expr); Objects.requireNonNull(mode);
            if (mode != Mode.LEGACY && (mode == Mode.PRESERVE_INT_OPTION) != expr.preserveOptionalSuccess())
                throw new IllegalArgumentException("trap plan disagrees with source suffix");
            copy.put(expr, mode);
        });
        expunge();
        var key = new Key(program, DEAD);
        var old = PLANS.get(key);
        if (old != null) {
            if (old.size() != copy.size() || copy.entrySet().stream().anyMatch(e -> old.get(e.getKey()) != e.getValue()))
                throw new IllegalStateException("changed checked trap plan");
            return;
        }
        PLANS.put(key, Collections.unmodifiableMap(copy));
    }
    public static synchronized Map<Ast.TrapExpr, Mode> forProgram(Ast.Program program) {
        expunge();
        return PLANS.getOrDefault(new Key(program, null), Map.of());
    }
    /** Exact ownership type for the admitted copyable optional payload slice. */
    public static Ast.TypeRef boundedResult(Mode mode) {
        if (mode == null || mode == Mode.LEGACY) return null;
        var scalar = new Ast.TypeRef("int", java.util.List.of(), false);
        var payload = mode == Mode.PRESERVE_INT_OPTION
                ? new Ast.TypeRef("Option", java.util.List.of(scalar), false) : scalar;
        return new Ast.TypeRef("Result", java.util.List.of(payload,
                new Ast.TypeRef("Error", java.util.List.of(), false)), false);
    }
}
