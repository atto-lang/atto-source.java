package dev.oreslang.ast;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The {@code /} expressions whose operands the type checker proved to be sized
 * integers ({@code i32}, {@code u64}, ...).
 *
 * <p>{@code int / int} is a double. What sized integers do is still open in the
 * spec (S-71), so they keep whole-number division. The evaluator holds every
 * integer as an i64 and cannot tell the two apart; the checker can.
 *
 * <p>Keys are the exact AST nodes, held weakly: {@code BinaryExpr} is a record,
 * so two equal-looking divisions in one program must not share an entry.
 */
public final class SizedIntegerDivisionsV1 {
    private SizedIntegerDivisionsV1() { }

    private static final ReferenceQueue<Ast.BinaryExpr> CLEARED = new ReferenceQueue<>();
    private static final Map<Key, Boolean> MARKED = new ConcurrentHashMap<>();

    private static final class Key extends WeakReference<Ast.BinaryExpr> {
        private final int hash;

        private Key(Ast.BinaryExpr division, ReferenceQueue<Ast.BinaryExpr> queue) {
            super(division, queue);
            hash = System.identityHashCode(division);
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            Ast.BinaryExpr mine = get();
            return mine != null && other instanceof Key key && mine == key.get();
        }
    }

    public static void mark(Ast.BinaryExpr division) {
        Reference<? extends Ast.BinaryExpr> gone;
        while ((gone = CLEARED.poll()) != null) MARKED.remove(gone);
        MARKED.put(new Key(division, CLEARED), Boolean.TRUE);
    }

    public static boolean contains(Ast.BinaryExpr division) {
        return !MARKED.isEmpty() && MARKED.containsKey(new Key(division, null));
    }
}
