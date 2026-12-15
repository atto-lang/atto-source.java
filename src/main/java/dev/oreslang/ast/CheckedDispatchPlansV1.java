package dev.oreslang.ast;

import dev.oreslang.compiler.AotDispatchPlannerV1;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable compiler-issued call plans indexed by exact Program and CallExpr
 * identity. There is deliberately no unscoped global per-call registry:
 * failed/partial type checks must not publish optimizable guest calls.
 *
 * <p>Plans do not authorize execution. The full compiler admission, ownership
 * checking, and evaluator-side declaration/slot and generation checks remain
 * independent prerequisites.
 */
public final class CheckedDispatchPlansV1 {
    private CheckedDispatchPlansV1() { }

    public record Plan(
            AotDispatchPlannerV1.CallKind kind,
            AotDispatchPlannerV1.Strategy strategy,
            String name,
            int arity,
            Ast.FunctionDecl function,
            Ast.ClassDecl receiverClass,
            Ast.MethodDecl method,
            dev.oreslang.types.CheckedCallPlan argumentBinding,
            java.util.List<Ast.NamedArgExpr> checkedPuns) {
        public Plan(AotDispatchPlannerV1.CallKind kind, AotDispatchPlannerV1.Strategy strategy,
                    String name, int arity, Ast.FunctionDecl function,
                    Ast.ClassDecl receiverClass, Ast.MethodDecl method,
                    dev.oreslang.types.CheckedCallPlan argumentBinding) {
            this(kind, strategy, name, arity, function, receiverClass, method,
                    argumentBinding, java.util.List.of());
        }
        public Plan(AotDispatchPlannerV1.CallKind kind, AotDispatchPlannerV1.Strategy strategy,
                    String name, int arity, Ast.FunctionDecl function,
                    Ast.ClassDecl receiverClass, Ast.MethodDecl method) {
            this(kind, strategy, name, arity, function, receiverClass, method, null);
        }
        public Plan {
            checkedPuns = java.util.List.copyOf(checkedPuns);
            if (!checkedPuns.isEmpty() && (argumentBinding == null
                    || checkedPuns.stream().anyMatch(p -> !p.pun())))
                throw new IllegalArgumentException("invalid checked pun provenance");
            Objects.requireNonNull(kind, "checked call kind");
            Objects.requireNonNull(strategy, "checked dispatch strategy");
            Objects.requireNonNull(name, "checked callable name");
            if (name.isBlank() || arity < 0) {
                throw new IllegalArgumentException("invalid checked callable selector");
            }
            if (argumentBinding != null && (kind != AotDispatchPlannerV1.CallKind.FREE_FUNCTION
                    || function == null || argumentBinding.omittedCount() != 0
                    || argumentBinding.suppliedCount() != arity
                    || !argumentBinding.parameterNames().equals(function.parameters().stream().map(Ast.Param::name).toList()))) {
                throw new IllegalArgumentException("invalid direct named argument binding");
            }
            switch (kind) {
                case FREE_FUNCTION -> {
                    if (strategy != AotDispatchPlannerV1.Strategy.DIRECT_SYMBOL
                            || function == null || receiverClass != null || method != null
                            || !function.name().equals(name) || function.parameters().size() != arity) {
                        throw new IllegalArgumentException("invalid checked free-function target");
                    }
                }
                case STATIC_METHOD, INSTANCE_METHOD -> {
                    AotDispatchPlannerV1.Strategy required =
                            kind == AotDispatchPlannerV1.CallKind.STATIC_METHOD
                                    ? AotDispatchPlannerV1.Strategy.DIRECT_SYMBOL
                                    : AotDispatchPlannerV1.Strategy.METHOD_SLOT;
                    if (strategy != required || function != null || receiverClass == null || method == null
                            || !method.name().equals(name) || method.arity() != arity
                            || method.isStatic() != (kind == AotDispatchPlannerV1.CallKind.STATIC_METHOD)) {
                        throw new IllegalArgumentException("invalid checked class-method target");
                    }
                }
                default -> throw new IllegalArgumentException(
                        "only resolved local named calls have executable checked plans");
            }
        }

        /** Extra lexical check, never used in place of the type checker. */
        public void requireCallShape(Ast.CallExpr call) {
            Objects.requireNonNull(call, "checked call");
            if (call.arguments().size() != arity
                    || call.arguments().stream().anyMatch(a -> a instanceof Ast.SpreadExpr)) {
                throw new IllegalArgumentException("checked dispatch requires fixed source call arity");
            }
            boolean named = dev.oreslang.types.DirectNamedCallV1.hasNamed(call);
            if (named != (argumentBinding != null)) {
                throw new IllegalArgumentException("named call requires its immutable argument binding");
            }
            if (named && !argumentBinding.equals(dev.oreslang.types.DirectNamedCallV1.replayCheckedShape(call, function, checkedPuns))) {
                throw new IllegalArgumentException("checked named call provenance mismatch");
            }
            if (kind == AotDispatchPlannerV1.CallKind.FREE_FUNCTION) {
                if (!(call.callee() instanceof Ast.NameExpr n) || !name.equals(n.name())) {
                    throw new IllegalArgumentException("checked free function must match named callee");
                }
            } else if (!(call.callee() instanceof Ast.MemberExpr m)
                    || !name.equals(m.member())) {
                throw new IllegalArgumentException("checked method must match named member");
            }
        }

        /** Targets must remain identical across repeated admission of this AST. */
        public boolean sameTargets(Plan other) {
            return other != null && kind == other.kind && strategy == other.strategy
                    && arity == other.arity && name.equals(other.name)
                    && function == other.function
                    && receiverClass == other.receiverClass && method == other.method
                    && Objects.equals(argumentBinding, other.argumentBinding)
                    && checkedPuns.size() == other.checkedPuns.size()
                    && java.util.stream.IntStream.range(0, checkedPuns.size())
                            .allMatch(i -> checkedPuns.get(i) == other.checkedPuns.get(i));
        }
    }

    public static boolean fixedSourceArity(Ast.CallExpr call) {
        Objects.requireNonNull(call, "call");
        return call.arguments().stream().noneMatch(arg -> arg instanceof Ast.SpreadExpr);
    }

    private static final ReferenceQueue<Ast.Program> CLEARED_PROGRAMS = new ReferenceQueue<>();
    private record Snapshot(Map<Ast.CallExpr, Plan> dispatch, Set<Ast.CallExpr> timerSleeps) { }
    private static final Snapshot EMPTY = new Snapshot(Map.of(), Set.of());
    private static final Map<ProgramKey, Snapshot> BY_PROGRAM = new HashMap<>();

    private static final class ProgramKey extends WeakReference<Ast.Program> {
        private final int hash;

        private ProgramKey(Ast.Program program, ReferenceQueue<Ast.Program> queue) {
            super(Objects.requireNonNull(program, "checked program"), queue);
            hash = System.identityHashCode(program);
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof ProgramKey key)) return false;
            Ast.Program left = get();
            return left != null && left == key.get();
        }
    }

    private static void expunge() {
        Reference<? extends Ast.Program> ref;
        while ((ref = CLEARED_PROGRAMS.poll()) != null) BY_PROGRAM.remove(ref);
    }

    /**
     * Publish only after successful macro-expanded type validation. The caller
     * holds this full program and its identity-indexed checker-local targets.
     * All entries are copied and shape-validated before any publication.
     */
    public static void publish(Ast.Program program, Map<Ast.CallExpr, Plan> resolved) {
        publish(program, resolved, Set.of());
    }

    public static synchronized void publish(Ast.Program program, Map<Ast.CallExpr, Plan> resolved,
                                            Set<Ast.CallExpr> timerSleeps) {
        Objects.requireNonNull(program, "checked program");
        Objects.requireNonNull(resolved, "checked call plans");
        IdentityHashMap<Ast.CallExpr, Plan> snapshot = new IdentityHashMap<>();
        for (Map.Entry<Ast.CallExpr, Plan> entry : resolved.entrySet()) {
            Ast.CallExpr call = Objects.requireNonNull(entry.getKey(), "checked call");
            Plan plan = Objects.requireNonNull(entry.getValue(), "checked call plan");
            plan.requireCallShape(call);
            snapshot.put(call, plan);
        }
        Map<Ast.CallExpr, Plan> immutable = Collections.unmodifiableMap(snapshot);
        Set<Ast.CallExpr> sleepSites = Collections.newSetFromMap(new IdentityHashMap<>());
        sleepSites.addAll(timerSleeps);
        expunge();
        ProgramKey key = new ProgramKey(program, CLEARED_PROGRAMS);
        Snapshot previous = BY_PROGRAM.get(key);
        if (previous != null) {
            if (previous.dispatch().size() != immutable.size()
                    || previous.timerSleeps().size() != sleepSites.size()
                    || !previous.timerSleeps().containsAll(sleepSites)) {
                throw new IllegalStateException("conflicting checked dispatch snapshot for program");
            }
            for (Map.Entry<Ast.CallExpr, Plan> entry : immutable.entrySet()) {
                Plan old = previous.dispatch().get(entry.getKey());
                if (!entry.getValue().sameTargets(old)) {
                    throw new IllegalStateException(
                            "same program identity acquired changed call targets");
                }
            }
        } else {
            BY_PROGRAM.put(key, new Snapshot(immutable, Collections.unmodifiableSet(sleepSites)));
        }
    }

    /**
     * Unpublished or rewritten programs get no shortcut. The evaluator makes
     * a single code-image-local immutable copy after verifying all link slots.
     */
    public static synchronized Map<Ast.CallExpr, Plan> forProgram(Ast.Program program) {
        return snapshot(program).dispatch();
    }

    public static synchronized Set<Ast.CallExpr> timerSleeps(Ast.Program program) {
        return snapshot(program).timerSleeps();
    }

    private static Snapshot snapshot(Ast.Program program) {
        expunge();
        return BY_PROGRAM.getOrDefault(new ProgramKey(program, null), EMPTY);
    }
}
