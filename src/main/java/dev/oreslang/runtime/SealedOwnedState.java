package dev.oreslang.runtime;

import dev.oreslang.ast.Ast;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;
import java.util.function.BiPredicate;

/**
 * A bounded serial actor state profile. A guard is a checked slot transfer,
 * never a general guest callback receiving the state object. Moves from
 * state must replace the source slot before the guard can publish the owner.
 */
public final class SealedOwnedState implements AutoCloseable {
    private final ActorRuntime runtime;
    private final ActorRuntime.ActorId actorId;
    private final Object domain;
    private final Ast.ClassDecl actor;
    private final Map<String, Object> values = new LinkedHashMap<>();
    private boolean retired;
    private boolean guardedCallActive;
    private final Map<Ast.RuntimeCallExpr, java.util.Optional<GuardedStateBlocks.Site>> blocks =
            new java.util.IdentityHashMap<>();

    private static IllegalArgumentException denied(String detail) {
        return new IllegalArgumentException("ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED: " + detail);
    }

    public static boolean scalar(Ast.TypeRef type) {
        return !type.inferArguments() && type.arguments().isEmpty()
                && List.of("int", "bool", "String", "string").contains(type.name());
    }

    public static boolean scalarValue(Ast.TypeRef type, Object value) {
        return switch (type.name()) {
            case "int" -> value instanceof Long;
            case "bool" -> value instanceof Boolean;
            case "String", "string" -> value instanceof String text && text.length() <= 65536;
            default -> false;
        };
    }

    private static boolean nominalShape(Ast.TypeRef type) {
        return !type.inferArguments() && type.arguments().isEmpty()
                && type.name().matches("[A-Za-z_][A-Za-z_0-9]*(\\.[A-Za-z_][A-Za-z_0-9]*)*")
                && !List.of("void", "never", "float").contains(type.name());
    }

    public static boolean slotShape(Ast.TypeRef type) {
        return scalar(type) || nominalShape(type) || GuardedStateBlocks.arraySlot(type)
                || !type.inferArguments() && type.arguments().size() == 1
                   && List.of("Option", "ActorRef").contains(type.name())
                   && nominalShape(type.arguments().getFirst());
    }

    public static boolean noneInitializer(Ast.TypeRef type, Ast.Expr expr) {
        return type.name().equals("Option") && type.arguments().size() == 1
                && expr instanceof Ast.NameExpr name && name.name().equals("None");
    }

    public static boolean selected(Ast.ClassDecl actor) {
        return actor != null && actor.sealedStateFields().stream().anyMatch(field -> !scalar(field.type()) || uninitialized(field));
    }

    private static boolean uninitialized(Ast.ProtectedStateField field) {
        return field.initializer() instanceof Ast.LiteralExpr literal && literal.value() == null;
    }

    private static boolean copied(Ast.TypeRef type) {
        return scalar(type) || type.name().equals("ActorRef");
    }

    public record Capture(Ast.Expr expression, Ast.TypeRef type, boolean moves) { }
    public record Assignment(String field, Capture capture, boolean optionSome, boolean optionNone) { }
    public record Plan(List<Assignment> assignments, String resultField, boolean movesResult, Ast.TypeRef result) { }

    private static String fieldName(Ast.Expr expr, String binder) {
        return expr instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr name
                && name.name().equals(binder) ? member.member() : null;
    }

    private static Ast.Expr takeOperand(Ast.Expr expr) {
        return expr instanceof Ast.RuntimeCallExpr move && move.operation().equals("take")
                && move.arguments().size() == 1 ? move.arguments().getFirst() : null;
    }

    private static Ast.LambdaExpr lambda(Ast.RuntimeCallExpr call) {
        if (call.arguments().size() != 1 || !(call.arguments().getFirst() instanceof Ast.LambdaExpr callback)
                || callback.nonLexical() || callback.parameters().size() != 1
                || callback.parameters().getFirst().mutable()
                || !callback.parameters().getFirst().type().name().equals("$infer$")) {
            throw denied("owned guard requires one inline state binder");
        }
        return callback;
    }

    private static Ast.ProtectedStateField findField(Ast.ClassDecl actor, String name) {
        return actor.sealedStateFields().stream().filter(field -> field.name().equals(name)).findFirst()
                .orElseThrow(() -> denied("unknown owned sealed field"));
    }

    /**
     * The compiler verifies each capture's resolved type and consumes each
     * moved owner in the enclosing lexical ownership ledger. State-local
     * extraction and replacement are proven together by this plan.
     */
    public static Plan plan(Ast.ClassDecl actor, Ast.RuntimeCallExpr call) {
        if (!selected(actor) || !SealedScalarState.isGuard(call.operation())) throw denied("owned guard requires owning schema");
        Ast.LambdaExpr callback = lambda(call);
        String binder = callback.parameters().getFirst().name();
        boolean writable = call.operation().equals(SealedScalarState.WRITE);
        var assignments = new java.util.ArrayList<Assignment>();
        var written = new HashSet<String>();
        String resultField = null;
        boolean movesResult = false;
        String extractedLocal = null;
        if (callback.expressionBody() != null) {
            resultField = fieldName(callback.expressionBody(), binder);
            if (resultField == null || !copied(findField(actor, resultField).type()))
                throw denied("owned read guard can return only a direct copied field");
        } else {
            List<Ast.Stmt> statements = callback.blockBody();
            for (int i = 0; i < statements.size(); i++) {
                Ast.Stmt statement = statements.get(i);
                if (i == 0 && writable && statement instanceof Ast.BindingStmt binding
                        && binding.kind() == Ast.BindingKind.VAL && !binding.name().equals(binder)
                        && !binding.name().equals("self") && takeOperand(binding.initializer()) != null) {
                    resultField = fieldName(takeOperand(binding.initializer()), binder);
                    if (resultField == null) throw denied("owned extraction must move a direct state slot");
                    var field = findField(actor, resultField);
                    if (!field.rebindable() || copied(field.type()) || binding.declaredType() != null
                            && !binding.declaredType().equals(field.type())) throw denied("owned extraction requires mutable matching owner slot");
                    movesResult = true;
                    extractedLocal = binding.name();
                } else if (statement instanceof Ast.ExprStmt stmt && stmt.expression() instanceof Ast.AssignExpr assign) {
                    String fieldName = fieldName(assign.target(), binder);
                    if (!writable || fieldName == null) throw denied("only write guards may assign owned state");
                    var field = findField(actor, fieldName);
                    if (!field.rebindable() || !written.add(fieldName)) throw denied("owned guard requires distinct rebindable targets");
                    Ast.Expr expression = assign.value();
                    boolean none = noneInitializer(field.type(), expression);
                    boolean some = false;
                    Ast.TypeRef expected = field.type();
                    if (!none && expected.name().equals("Option") && expression instanceof Ast.CallExpr init
                            && init.callee() instanceof Ast.NameExpr name && name.name().equals("Some")
                            && init.arguments().size() == 1 && !init.typeArgumentsPresent()) {
                        some = true;
                        expression = init.arguments().getFirst();
                        expected = expected.arguments().getFirst();
                    }
                    Capture capture = null;
                    if (!none) {
                        boolean move = !copied(expected);
                        Ast.Expr source = move ? takeOperand(expression) : expression;
                        if (!(source instanceof Ast.NameExpr name && !name.name().equals("self")
                                && !name.name().equals(binder) && !name.name().equals(extractedLocal))
                                && !(scalar(expected) && source instanceof Ast.LiteralExpr literal && literal.value() != null)) {
                            throw denied("owned assignment requires explicit take! local owner or a copied scalar/ActorRef");
                        }
                        capture = new Capture(expression, expected, move);
                    }
                    assignments.add(new Assignment(fieldName, capture, some, none));
                } else if (statement instanceof Ast.ReturnStmt returned && i == statements.size() - 1 && movesResult
                        && takeOperand(returned.value()) instanceof Ast.NameExpr name && name.name().equals(extractedLocal)) {
                    // The moved slot is published only after its replacement commits.
                } else throw denied("owned state guard admits only direct transfers and copied fields; no arbitrary calls or effects");
            }
            if (movesResult && (!written.contains(resultField)
                    || !(statements.getLast() instanceof Ast.ReturnStmt))) {
                throw denied("moved state slot must be replaced and returned before leaving write guard");
            }
        }
        Ast.TypeRef result = resultField == null ? Ast.TypeRef.simple("void") : findField(actor, resultField).type();
        if (callback.declaredReturnType() != null && !callback.declaredReturnType().equals(result))
            throw denied("owned critical return type mismatch");
        return new Plan(List.copyOf(assignments), resultField, movesResult, result);
    }

    /** True when the guard is only checked slot transfers, which {@link #plan} runs. */
    static boolean transfersOnly(Ast.ClassDecl actor, Ast.RuntimeCallExpr guard) {
        try {
            plan(actor, guard);
            return true;
        } catch (IllegalArgumentException other) {
            return false;
        }
    }

    // A failing validation can exit startup before the slot transfer.
    // Neither path may skip a required write and still publish READY.
    private static boolean startupFailureGuard(Ast.Stmt statement) {
        if (!(statement instanceof Ast.IfStmt guard) || guard.branches().size() != 1
                || !guard.elseBody().isEmpty()) return false;
        List<Ast.Stmt> body = guard.branches().getFirst().body();
        return body.size() == 1 && body.getFirst() instanceof Ast.ExprStmt failure
                && failure.expression() instanceof Ast.RuntimeCallExpr call
                && call.operation().equals("throw");
    }

    static void validateDeclaration(Ast.ClassDecl actor) {
        if (!actor.actorConcurrency().serialReceive()) throw denied("owned state requires a serial actor");
        if (actor.sealedStateFields().size() > 64) throw denied("owned state field capacity");
        Set<String> required = new HashSet<>();
        for (var field : actor.sealedStateFields()) {
            if (!slotShape(field.type()) || !field.rebindable()) throw denied("owned profile requires rebindable typed slots");
            if (uninitialized(field)) required.add(field.name());
            else if (scalar(field.type())) {
                if (!(field.initializer() instanceof Ast.LiteralExpr literal)
                        || !scalarValue(field.type(), literal.value()))
                    throw denied("invalid owned scalar initializer");
            } else if (!noneInitializer(field.type(), field.initializer())) {
                throw denied("unsupported owned state initializer");
            }
        }
        // Only unconditional direct startup write operations can discharge a
        // required initial slot. Every actual write is separately checked.
        for (var method : actor.methods()) {
            if (!method.name().equals("on_start") && !method.name().equals("init")
                    || method.suspends() || method.async()) continue;
            for (int i = 0; i < method.body().size(); i++) {
                var statement = method.body().get(i);
                if (statement instanceof Ast.ExprStmt expr && expr.expression() instanceof Ast.RuntimeCallExpr call
                        && call.operation().equals(SealedScalarState.WRITE)) {
                    Plan startup = plan(actor, call);
                    if (startup.movesResult()) throw denied("startup cannot extract owned slots");
                    startup.assignments().forEach(next -> required.remove(next.field()));
                } else if (!startupFailureGuard(statement) && !(statement instanceof Ast.BindingStmt)
                        && !(statement instanceof Ast.ReturnStmt returned && returned.value() == null
                        && i == method.body().size() - 1)) {
                    throw denied("owned startup requires straight-line bindings and checked slot transfers");
                }
            }
        }
        if (!required.isEmpty()) throw denied("owned state slots require unconditional startup initialization: " + required);
    }

    /** The exact compiler-owned actor declaration is authenticated by the same
     * image admission as scalar state. No guest-visible handle is allocated. */
    public SealedOwnedState(Ast.ClassDecl actor, Object noneValue) {
        SealedScalarState.validateActor(actor);
        SealedActorStateRegion.requireAdmittedDeclaration(actor);
        this.actor = actor;
        runtime = ActorRuntime.currentActorRuntime();
        actorId = ActorRuntime.currentActorId().orElseThrow();
        domain = ActorRuntime.currentActorExecutionDomain();
        for (var field : actor.sealedStateFields()) {
            if (uninitialized(field)) continue;
            values.put(field.name(), field.initializer() instanceof Ast.LiteralExpr literal ? literal.value() : noneValue);
        }
    }

    private void requireOwner() {
        if (ActorRuntime.currentActorRuntime() != runtime
                || retired && !runtime.ownsGracefulTeardown(this)
                || !ActorRuntime.currentActorId().filter(actorId::equals).isPresent()
                || ActorRuntime.currentActorExecutionDomain() != domain
                || ActorRuntime.currentMutexExecutionSegment() == null) {
            throw new SecurityException("owned sealed state requires a live owner turn");
        }
    }

    public synchronized void requireInitialized() {
        requireOwner();
        if (values.size() != actor.sealedStateFields().size())
            throw new IllegalStateException("owned state startup left uninitialized slot");
    }

    /** A read returns only independent Copy values. Bind these in an
     * ordinary lexical scope, never expose the state object itself. */
    public record Projection(Ast.Expr value, Map<String, Ast.ProtectedStateField> slots) { }

    public static Projection projection(Ast.ClassDecl actor, Ast.RuntimeCallExpr guard) {
        if (!guard.operation().equals(SealedScalarState.READ)) return null;
        var lambda = lambda(guard);
        Ast.Expr body = lambda.expressionBody();
        if (!(body instanceof Ast.BinaryExpr) && !(body instanceof Ast.NewExpr)) return null;
        if (lambda.declaredReturnType() != null) throw denied("snapshot requires an inferred result");
        String binder = lambda.parameters().getFirst().name();
        var slots = new LinkedHashMap<String, Ast.ProtectedStateField>();
        Function<Ast.Expr, Ast.Expr> copy = expr -> {
            String key = fieldName(expr, binder);
            if (key == null) throw denied("snapshot requires a direct copied field");
            var field = findField(actor, key);
            if (!copied(field.type())) throw denied("snapshot cannot copy a move-only state field");
            String name = "$state_copy$" + key;
            slots.put(name, field);
            return new Ast.NameExpr(name);
        };
        Ast.Expr result;
        if (body instanceof Ast.NewExpr created) {
            if (created.arguments().isEmpty()) throw denied("empty snapshot");
            result = new Ast.NewExpr(created.type(), created.arguments().stream().map(copy).toList());
        } else {
            Ast.BinaryExpr binary = (Ast.BinaryExpr) body;
            if (!List.of("eq", "neq", "==", "!=").contains(binary.operator()))
                throw denied("snapshot comparison requires equality");
            Function<Ast.Expr, Ast.Expr> operand = expr -> {
                if (fieldName(expr, binder) != null) return copy.apply(expr);
                Ast.Expr root = expr;
                while (root instanceof Ast.MemberExpr member) root = member.receiver();
                if (root instanceof Ast.NameExpr name && !name.name().equals(binder)
                        && !name.name().equals("self") && !name.name().startsWith("$")
                        || expr instanceof Ast.LiteralExpr literal && literal.value() != null) return expr;
                throw denied("snapshot comparison requires a stable outer place");
            };
            result = new Ast.BinaryExpr(binary.operator(), operand.apply(binary.left()), operand.apply(binary.right()));
            if (slots.isEmpty() || slots.values().stream().anyMatch(field -> !scalar(field.type())))
                throw denied("snapshot comparison requires a scalar slot");
        }
        return new Projection(result, Map.copyOf(slots));
    }

    public synchronized Map<String, Object> snapshot(Projection projection) {
        requireOwner();
        Map<String, Object> result = new LinkedHashMap<>();
        for (var entry : projection.slots().entrySet()) {
            var field = entry.getValue();
            if (findField(actor, field.name()) != field || !copied(field.type()))
                throw denied("foreign or non-copy snapshot slot");
            Object value = values.get(field.name());
            if (value == null) throw new IllegalStateException("uninitialized snapshot field");
            result.put(entry.getKey(), value);
        }
        return result;
    }


    /** The evaluator reads only admitted capture AST nodes. No guest callback
     * or state view runs under this lock. Slot replacement commits atomically. */
    public synchronized Object execute(Ast.RuntimeCallExpr call, Function<String, Object> lookup,
                                       BiPredicate<Ast.TypeRef, Object> accepts,
                                       Function<Object, Object> some, Object none) {
        requireOwner();
        if (guardedCallActive) throw denied("nested state guard cannot enter a live call loan");
        Plan plan = plan(actor, call);
        Map<String, Object> staged = new LinkedHashMap<>();
        for (Assignment write : plan.assignments()) {
            Object value;
            if (write.optionNone()) {
                value = none;
            } else {
                Capture capture = write.capture();
                Ast.Expr source = capture.moves() ? takeOperand(capture.expression()) : capture.expression();
                value = source instanceof Ast.NameExpr name ? lookup.apply(name.name())
                        : ((Ast.LiteralExpr) source).value();
                if (!accepts.test(capture.type(), value))
                    throw new IllegalStateException("owned state capture runtime type/domain mismatch");
                if (write.optionSome()) value = some.apply(value);
            }
            if (value == null) throw new IllegalStateException("missing owned state value");
            staged.put(write.field(), value);
        }
        Object result = plan.resultField() == null ? null : values.get(plan.resultField());
        if (plan.resultField() != null && result == null) throw new IllegalStateException("uninitialized owned state projection");
        values.putAll(staged);
        return result;
    }

    /** Critical call uses a single ephemeral slot loan. The caller retains
     * physical turn ownership; STOP may fence immediately without waiting on
     * the guest body or observing a half-published result. */
    public Object executeCall(GuardedStateCalls.Site site, Function<Object, Object> invoke) {
        Object value;
        synchronized (this) {
            requireOwner();
            if (actor.sealedStateFields().stream().noneMatch(field -> field == site.field()))
                throw new SecurityException("guarded state call slot lacks exact schema identity");
            if (guardedCallActive) throw denied("nested guarded call");
            guardedCallActive = true;
            value = values.get(site.field().name());
            if (value == null) {
                guardedCallActive = false;
                throw new IllegalStateException("guarded call uses uninitialized state slot");
            }
        }
        try {
            Object result = invoke.apply(value);
            synchronized (this) { requireOwner(); }
            return result;
        } finally {
            synchronized (this) { guardedCallActive = false; }
        }
    }

    /** The block behind this exact guard expression, resolved once per actor. */
    public synchronized GuardedStateBlocks.Site block(Ast.RuntimeCallExpr guard) {
        requireOwner();
        return blocks.computeIfAbsent(guard,
                key -> java.util.Optional.ofNullable(GuardedStateBlocks.site(actor, key))).orElse(null);
    }

    /** As {@link #executeCall}, for a block over several slots. Scalar slots
     * are stored back even when the block throws: a guard is no transaction. */
    public Object executeBlock(GuardedStateBlocks.Site site, Function<Map<String, Object>, Object> invoke) {
        Map<String, Object> loans = new LinkedHashMap<>();
        synchronized (this) {
            requireOwner();
            if (guardedCallActive) throw denied("nested guarded block");
            for (var slot : site.slots().entrySet()) {
                if (actor.sealedStateFields().stream().noneMatch(field -> field == slot.getValue()))
                    throw new SecurityException("guarded state block slot lacks exact schema identity");
                Object value = values.get(slot.getValue().name());
                if (value == null) throw new IllegalStateException("guarded block uses uninitialized state slot");
                loans.put(slot.getKey(), value);
            }
            guardedCallActive = true;
        }
        try {
            return invoke.apply(loans);
        } finally {
            synchronized (this) {
                guardedCallActive = false;
                requireOwner();
                if (site.write()) for (var slot : site.slots().entrySet()) {
                    Object value = loans.get(slot.getKey());
                    if (!scalar(slot.getValue().type())) continue;
                    if (!scalarValue(slot.getValue().type(), value))
                        throw new IllegalStateException("guarded block left an invalid scalar state value");
                    values.put(slot.getValue().name(), value);
                }
            }
        }
    }

    public synchronized void sealOnStop() { retired = true; }
    @Override public synchronized void close() {
        if (guardedCallActive) throw new IllegalStateException("owned state retired before guarded call quiescence");
        retired = true;
        values.clear();
    }
}
