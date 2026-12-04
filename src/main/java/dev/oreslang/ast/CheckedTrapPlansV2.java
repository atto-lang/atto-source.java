package dev.oreslang.ast;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;

/** Checked expression and callable trap shape, indexed by exact AST identity.
 * No runtime type guessing, no per-expression global lookup on the guest path.
 * Full ownership and executable admission remain separate prerequisites.
 */
public final class CheckedTrapPlansV2 {
    private CheckedTrapPlansV2() { }

    public enum Shape { WRAP_VALUE, PRESERVE_RESULT, NORMALIZE_OPTION, OPTION_STATUS_OK, OPTION_STATUS_ERR }

    /** Return the exact checked trap child; never infer a plan from runtime values. */
    public static Ast.TrapExpr statusOperand(Ast.CallExpr call, Shape shape) {
        String member = switch (shape) {
            case OPTION_STATUS_OK -> "is_ok";
            case OPTION_STATUS_ERR -> "is_err";
            default -> throw new AssertionError("not a status projection plan");
        };
        if (call.origin() != Ast.CallOrigin.DIRECT || call.typeArgumentsPresent()
                || !call.typeArguments().isEmpty() || !call.arguments().isEmpty()
                || !(call.callee() instanceof Ast.MemberExpr access)
                || !access.member().equals(member)
                || !(access.receiver() instanceof Ast.TrapExpr trap)
                || !(trap.expression() instanceof Ast.NameExpr))
            throw new AssertionError("invalid checked trap status projection");
        return trap;
    }

    public static boolean isStatus(Shape shape) {
        return shape == Shape.OPTION_STATUS_OK || shape == Shape.OPTION_STATUS_ERR;
    }

    private static final ReferenceQueue<Ast.Program> CLEARED = new ReferenceQueue<>();
    private static final Map<Key, Map<Object, Shape>> PROGRAMS = new HashMap<>();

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

    public static synchronized void publish(Ast.Program program, Map<Object, Shape> plans) {
        IdentityHashMap<Object, Shape> copy = new IdentityHashMap<>();
        plans.forEach((node, shape) -> {
            Objects.requireNonNull(shape);
            if (isStatus(shape)) {
                if (!(node instanceof Ast.CallExpr call))
                    throw new IllegalArgumentException("status plan requires a call");
                statusOperand(call, shape);
            } else if (!(node instanceof Ast.TrapExpr)
                    && !(node instanceof Ast.FunctionDecl fn && fn.trapped()))
                throw new IllegalArgumentException("invalid checked trap plan owner");
            copy.put(node, shape);
        });
        for (var entry : copy.entrySet()) {
            if (isStatus(entry.getValue())) {
                Ast.TrapExpr trap = statusOperand((Ast.CallExpr) entry.getKey(), entry.getValue());
                if (copy.get(trap) != Shape.NORMALIZE_OPTION)
                    throw new IllegalArgumentException("status plan lacks exact checked Option trap child");
            }
        }
        expunge();
        Key key = new Key(program, CLEARED);
        Map<Object, Shape> previous = PROGRAMS.get(key);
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

    public static synchronized Map<Object, Shape> forProgram(Ast.Program program) {
        expunge();
        return PROGRAMS.getOrDefault(new Key(program, null), Map.of());
    }
}
