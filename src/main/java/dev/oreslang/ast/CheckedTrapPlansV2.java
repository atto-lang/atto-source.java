package dev.oreslang.ast;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;

/** Checked expression-only trap shape, indexed by exact AST identity.
 * No runtime type guessing, no per-expression global lookup on the guest path.
 * Full ownership and executable admission remain separate prerequisites.
 */
public final class CheckedTrapPlansV2 {
    private CheckedTrapPlansV2() { }

    public enum Shape { WRAP_VALUE, PRESERVE_RESULT, NORMALIZE_OPTION }

    private static final ReferenceQueue<Ast.Program> CLEARED = new ReferenceQueue<>();
    private static final Map<Key, Map<Ast.TrapExpr, Shape>> PROGRAMS = new HashMap<>();

    private static final class Key extends WeakReference<Ast.Program> {
        private final int hash;
        Key(Ast.Program program, ReferenceQueue<Ast.Program> queue) {
            super(Objects.requireNonNull(program), queue);
            hash = System.identityHashCode(program);
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Key key)) return false;
            Ast.Program left = get();
            return left != null && left == key.get();
        }
    }

    private static void expunge() {
        Reference<? extends Ast.Program> ref;
        while ((ref = CLEARED.poll()) != null) PROGRAMS.remove(ref);
    }

    public static synchronized void publish(Ast.Program program, Map<Ast.TrapExpr, Shape> plans) {
        IdentityHashMap<Ast.TrapExpr, Shape> copy = new IdentityHashMap<>();
        plans.forEach((expr, shape) -> copy.put(Objects.requireNonNull(expr), Objects.requireNonNull(shape)));
        expunge();
        Key key = new Key(program, CLEARED);
        Map<Ast.TrapExpr, Shape> previous = PROGRAMS.get(key);
        if (previous != null) {
            if (previous.size() != copy.size()) throw new IllegalStateException("conflicting trap plan snapshot");
            for (var entry : copy.entrySet()) {
                if (previous.get(entry.getKey()) != entry.getValue())
                    throw new IllegalStateException("conflicting trap expression shape");
            }
            return;
        }
        PROGRAMS.put(key, Collections.unmodifiableMap(copy));
    }

    public static synchronized Map<Ast.TrapExpr, Shape> forProgram(Ast.Program program) {
        expunge();
        return PROGRAMS.getOrDefault(new Key(program, null), Map.of());
    }
}
