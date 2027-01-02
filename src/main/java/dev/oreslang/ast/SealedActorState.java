package dev.oreslang.ast;

import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Sealed actor state: {@code state { ... }} read and written only through
 * {@code self.handle_state(critical-read|critical-write |s| -> ...)}
 * (atto-spec chapter 05, "State confinement"). A guard also reaches the plain
 * {@code let} fields of an actor; see {@link #guardPlainFields}.
 *
 * <p>A guard body is checked against a closed list of forms, then runs in place
 * with {@code s.field} naming a hidden actor field. The hidden name contains
 * '$', which source cannot spell, so {@code self.field}, an alias of
 * {@code self} and an outside reference all name a field that does not exist.
 *
 * <p>No lock is taken. ActorRuntime runs at most one turn of an actor at a
 * time, and an admitted body has no suspension, early exit or nested guard. It
 * may call functions and methods and create objects. The compiler then follows
 * each call and refuses one that may wait, send, spawn or reach the actor, so
 * nothing else of that actor can run before the guard ends. It may loop: a loop
 * holds the turn as it does outside a guard.
 */
public final class SealedActorState {
    private static final String PREFIX = "$state_";
    /** Marks an actor whose state block became private fields when it was parsed: it holds more than the sealed region can. */
    public static final String BLOCK = "$StateBlock";
    /** Marks a collection method a guard calls, until {@link #lower} has checked the field's type. */
    private static final String GUARDED_CALL = "$guarded_";
    /** The same in a critical-read guard. */
    private static final String GUARDED_READ = "$guarded_read_";
    private static final Set<String> COLLECTIONS = Set.of("Map", "List", "Array");
    /** Built-in Map and List methods: they run to completion and call no guest code. */
    private static final Set<String> COLLECTION_READS = Set.of("get", "get_copy", "get_optional");
    private static final Set<String> COLLECTION_WRITES =
            Set.of("set", "put", "delete", "add", "push", "pop", "reserve", "sort", "sort_desc",
                    "erase_swap", "insert", "remove_at", "$sort_rows");

    private SealedActorState() { }

    /** Whether {@code method} of a built-in Map or List runs to completion and calls no guest code. */
    public static boolean isCollectionMethod(String method) {
        return COLLECTION_READS.contains(method) || COLLECTION_WRITES.contains(method);
    }

    private static String hiddenField(String field) { return PREFIX + field; }

    /**
     * The name the source gives a field, sealed or not. Upgrade identities and
     * checkpoints use it, so they match other backends and the hidden name never
     * reaches a user.
     */
    public static String sourceName(String field) {
        return field.startsWith(PREFIX) ? field.substring(PREFIX.length()) : field;
    }

    /** Whether {@code field} is a hidden field that only a lowered guard can name. */
    public static boolean isHidden(String field) { return field.startsWith(PREFIX); }

    /** Whether {@code field} is part of the sealed state of a lowered {@code actor}. */
    public static boolean seals(Ast.ClassDecl actor, String field) {
        return actor != null && actor.fields().stream().anyMatch(f -> f.name().equals(hiddenField(field)));
    }

    /** Whether the fields of {@code actor} come from its {@code state { ... }} block. */
    public static boolean holdsBlock(Ast.ClassDecl actor) {
        return actor.annotations().stream().anyMatch(annotation -> annotation.name().equals(BLOCK));
    }

    /** Whether the actor takes its next message while a receive waits. */
    public static boolean overlapsReceives(Ast.ClassDecl actor) {
        return !actor.actorConcurrency().serialReceive() && actor.parents().isEmpty()
                && (actor.fields().isEmpty() || holdsBlock(actor));
    }

    private static IllegalArgumentException refused(String reason) {
        return new IllegalArgumentException("ACTOR_STATE_GUARD: " + reason);
    }

    /** Checks and rewrites one guard body. Locals are scoped to their block. */
    public static final class Guard {
        private final String binder;
        private final boolean writable;
        /** Loops of the body around the current statement. A break of a loop around the guard would leave the guard. */
        private int loops;

        public Guard(String binder, boolean writable) {
            this.binder = binder;
            this.writable = writable;
        }

        public Ast.Expr value(Ast.Expr body) {
            Ast.Expr value = expression(body, Set.of());
            return calls(value) ? marked(List.of(), value) : value;
        }

        /** A value that is computed inside the guard: see {@link SealedActorState#guardOf}. */
        private Ast.Expr marked(List<Ast.Stmt> before, Ast.Expr value) {
            List<Ast.Stmt> prefix = new ArrayList<>();
            prefix.add(guarded(List.of()));
            prefix.addAll(before);
            return new Ast.MatchExpr(new Ast.LiteralExpr(true), List.of(
                    new Ast.MatchValueArm(new Ast.WildcardPattern(), null, prefix, value)));
        }

        /** A block whose last statement returns the value of the guard. */
        public Ast.Expr valueBlock(List<Ast.Stmt> body) {
            if (body.isEmpty() || !(body.getLast() instanceof Ast.ReturnStmt returned) || returned.value() == null) {
                throw refused("a guard used as a value is a block that ends with 'return value;'");
            }
            Set<String> locals = new HashSet<>();
            List<Ast.Stmt> before = new ArrayList<>();
            for (Ast.Stmt stmt : body.subList(0, body.size() - 1)) {
                Ast.Stmt lowered = statement(stmt, locals);
                // A local stays visible to the value, so only the other statements get a marked block.
                before.add(lowered instanceof Ast.BindingStmt ? lowered : guarded(List.of(lowered)));
            }
            Ast.Expr value = expression(returned.value(), locals);
            return before.isEmpty() && !calls(value) ? value : marked(before, value);
        }

        /** A body in statement position: a block, or a single assignment. */
        public Ast.BlockStmt statement(List<Ast.Stmt> body) {
            return guarded(block(body, Set.of()));
        }

        private Ast.BlockStmt guarded(List<Ast.Stmt> body) {
            return new Ast.BlockStmt(body, false, writable ? Ast.Hold.STATE_WRITE : Ast.Hold.STATE_READ);
        }

        private List<Ast.Stmt> block(List<Ast.Stmt> body, Set<String> outer) {
            Set<String> locals = new HashSet<>(outer);
            List<Ast.Stmt> out = new ArrayList<>();
            for (Ast.Stmt stmt : body) out.add(statement(stmt, locals));
            return out;
        }

        private List<Ast.Stmt> loopBody(List<Ast.Stmt> body, Set<String> outer) {
            loops++;
            try { return block(body, outer); } finally { loops--; }
        }

        private Ast.Stmt statement(Ast.Stmt stmt, Set<String> locals) {
            return switch (stmt) {
                case Ast.ExprStmt value -> new Ast.ExprStmt(effect(value.expression(), locals));
                case Ast.BindingStmt binding -> {
                    if (binding.name().equals(binder)) {
                        throw refused("a local cannot reuse the guard name '" + binder + "'");
                    }
                    Ast.Expr initializer = binding.initializer() == null
                            ? null : lent(binding.initializer(), locals);
                    locals.add(binding.name());
                    yield new Ast.BindingStmt(binding.kind(), binding.declaredType(), binding.name(),
                            initializer, binding.mutableReferent(), binding.inferredTypeName());
                }
                case Ast.BlockStmt nested -> new Ast.BlockStmt(block(nested.body(), locals));
                case Ast.IfStmt choice -> {
                    List<Ast.IfBranch> branches = new ArrayList<>();
                    for (Ast.IfBranch branch : choice.branches()) {
                        branches.add(new Ast.IfBranch(
                                expression(branch.condition(), locals), block(branch.body(), locals)));
                    }
                    yield new Ast.IfStmt(branches, block(choice.elseBody(), locals));
                }
                case Ast.ForStmt loop -> {
                    Set<String> inner = new HashSet<>(locals);
                    Ast.Stmt initializer = loop.initializer() == null ? null : statement(loop.initializer(), inner);
                    yield new Ast.ForStmt(initializer,
                            loop.condition() == null ? null : expression(loop.condition(), inner),
                            loop.update() == null ? null : effect(loop.update(), inner), loopBody(loop.body(), inner));
                }
                case Ast.ForOfStmt loop when !loop.asyncIteration() -> {
                    if (loop.bindingName().equals(binder)) {
                        throw refused("a local cannot reuse the guard name '" + binder + "'");
                    }
                    Set<String> inner = new HashSet<>(locals);
                    inner.add(loop.bindingName());
                    yield new Ast.ForOfStmt(loop.bindingKind(), loop.bindingName(), expression(loop.iterable(), locals),
                            false, loopBody(loop.body(), inner), loop.mutableReferent());
                }
                case Ast.LoopStmt loop -> new Ast.LoopStmt(loopBody(loop.body(), locals));
                case Ast.DoWhileStmt loop ->
                        new Ast.DoWhileStmt(loopBody(loop.body(), locals), expression(loop.condition(), locals));
                case Ast.BreakStmt leave when loops > 0 -> leave;
                case Ast.ContinueStmt next when loops > 0 -> next;
                default -> throw unsupported(stmt);
            };
        }

        private Ast.Expr effect(Ast.Expr expr, Set<String> locals) {
            return expr instanceof Ast.AssignExpr assign ? assignment(assign, locals) : expression(expr, locals);
        }

        /**
         * Whether {@code target} is a part of a state field, such as {@code s.rows[0][1]} or
         * {@code s.rows[0].size}, or of a local, such as {@code row.size} in a loop over the rows.
         * The type checker decides if that local may change what it refers to.
         */
        private boolean partOfState(Ast.Expr target, Set<String> locals) {
            boolean field = false;
            int steps = 0;
            while (true) {
                Ast.Expr receiver = target instanceof Ast.IndexExpr element ? element.receiver()
                        : target instanceof Ast.MemberExpr member ? member.receiver() : null;
                if (receiver == null) break;
                field = target instanceof Ast.MemberExpr;
                target = receiver;
                steps++;
            }
            return target instanceof Ast.NameExpr owner
                    && (owner.name().equals(binder) ? field && steps > 1 : locals.contains(owner.name()) && steps > 0);
        }

        private Ast.Expr assignment(Ast.AssignExpr assign, Set<String> locals) {
            if (partOfState(assign.target(), locals)) {
                if (!writable) throw refused("critical-read cannot assign an element or another part of a state field");
                return new Ast.AssignExpr(expression(assign.target(), locals), expression(assign.value(), locals));
            }
            if (assign.target() instanceof Ast.MemberExpr member
                    && member.receiver() instanceof Ast.NameExpr owner && owner.name().equals(binder)) {
                if (!writable) throw refused("critical-read cannot assign state field '" + member.member() + "'");
                return new Ast.AssignExpr(state(member), expression(assign.value(), locals));
            }
            if (assign.target() instanceof Ast.NameExpr local && locals.contains(local.name())) {
                return new Ast.AssignExpr(local, expression(assign.value(), locals));
            }
            throw refused("a guard may assign only its state fields and its own locals");
        }

        private static Ast.MemberExpr state(Ast.MemberExpr member) {
            return new Ast.MemberExpr(new Ast.NameExpr("self"), hiddenField(member.member()));
        }

        private Ast.Expr expression(Ast.Expr expr, Set<String> locals) {
            return switch (expr) {
                case Ast.LiteralExpr literal -> literal;
                case Ast.NameExpr name -> plainName(name);
                case Ast.MemberExpr member when member.receiver() instanceof Ast.NameExpr owner
                        && owner.name().equals(binder) -> state(member);
                case Ast.MemberExpr member ->
                        new Ast.MemberExpr(expression(member.receiver(), locals), member.member());
                case Ast.IndexExpr element -> new Ast.IndexExpr(
                        expression(element.receiver(), locals), expression(element.index(), locals));
                case Ast.BinaryExpr binary -> new Ast.BinaryExpr(binary.operator(),
                        expression(binary.left(), locals), expression(binary.right(), locals));
                case Ast.UnaryExpr unary when Set.of("-", "+", "!", "not", "~").contains(unary.operator()) ->
                        new Ast.UnaryExpr(unary.operator(), expression(unary.operand(), locals));
                case Ast.ConditionalExpr choice -> new Ast.ConditionalExpr(
                        expression(choice.condition(), locals),
                        expression(choice.whenTrue(), locals), expression(choice.whenFalse(), locals));
                case Ast.CallExpr call when call.origin() == Ast.CallOrigin.DIRECT && !call.typeArgumentsPresent()
                        && call.callee() instanceof Ast.MemberExpr method
                        && method.receiver() instanceof Ast.MemberExpr field
                        && field.receiver() instanceof Ast.NameExpr owner && owner.name().equals(binder) ->
                        collectionCall(state(field), method.member(), call.arguments(), locals);
                // Whole-number division: an operator with a name.
                case Ast.CallExpr call when call.origin() == Ast.CallOrigin.DIRECT && !call.typeArgumentsPresent()
                        && call.arguments().size() == 2 && call.callee() instanceof Ast.MemberExpr method
                        && method.member().equals("div_trunc") && method.receiver() instanceof Ast.NameExpr owner
                        && owner.name().equals("Integer") && !binder.equals("Integer") && !locals.contains("Integer") ->
                        new Ast.CallExpr(call.callee(),
                                call.arguments().stream().map(argument -> expression(argument, locals)).toList());
                // Any other call. SourceRequestEffectVerifier follows it once every file is checked.
                case Ast.CallExpr call when call.origin() == Ast.CallOrigin.DIRECT
                        && (call.callee() instanceof Ast.NameExpr || call.callee() instanceof Ast.MemberExpr) ->
                        new Ast.CallExpr(expression(call.callee(), locals), call.typeArguments(),
                                call.typeArgumentsPresent(),
                                call.arguments().stream().map(argument -> lent(argument, locals)).toList());
                case Ast.NewExpr created -> created.with(all(created.arguments(), locals));
                case Ast.ObjectExpr record when record.kind() == Ast.ObjectKind.RECORD -> new Ast.ObjectExpr(
                        record.fields().stream().map(field -> new Ast.ObjectField(
                                field.name(), expression(field.value(), locals))).toList(),
                        record.kind(), record.declaredFields());
                case Ast.ListExpr list -> new Ast.ListExpr(all(list.elements(), locals), list.explicitArrayConstructor());
                // `set x <- s.count`: an arrow only marks how the value is handed over.
                // A copy reads its operand and runs no code of the program.
                case Ast.RuntimeCallExpr arrow when Set.of("$binding_transfer", "copy!!", "copy")
                        .contains(arrow.operation()) && arrow.arguments().size() == 1 ->
                        new Ast.RuntimeCallExpr(arrow.operation(), all(arrow.arguments(), locals));
                case Ast.RuntimeCallExpr moved when moved.operation().equals("take") && moved.arguments().size() == 1
                        && moved.arguments().getFirst() instanceof Ast.NameExpr name ->
                        new Ast.RuntimeCallExpr("take", List.of(plainName(name)));
                // The steps of `s.rows.sort_by_key(key)`.
                case Ast.RuntimeCallExpr sort when sort.operation().startsWith("$sort_") -> new Ast.RuntimeCallExpr(
                        sort.operation(), all(sort.arguments(), locals));
                default -> throw unsupported(expr);
            };
        }

        /** An argument or the value of a local: only these may be a loan, which then ends inside the guard. */
        private Ast.Expr lent(Ast.Expr expr, Set<String> locals) {
            if (expr instanceof Ast.RuntimeCallExpr loan && loan.operation().equals("borrow") && loan.arguments().size() == 1) {
                return new Ast.RuntimeCallExpr("borrow", all(loan.arguments(), locals));
            }
            if (expr instanceof Ast.UnaryExpr loan && loan.operator().equals("&mut")) {
                if (!writable) throw refused("critical-read cannot lend a value for writing");
                return new Ast.UnaryExpr("&mut", expression(loan.operand(), locals));
            }
            return expression(expr, locals);
        }

        private List<Ast.Expr> all(List<Ast.Expr> values, Set<String> locals) {
            return values.stream().map(value -> expression(value, locals)).toList();
        }

        private Ast.Expr collectionCall(Ast.MemberExpr field, String method, List<Ast.Expr> arguments, Set<String> locals) {
            boolean builtIn = COLLECTION_WRITES.contains(method) || COLLECTION_READS.contains(method);
            return new Ast.CallExpr(new Ast.MemberExpr(field,
                    !builtIn ? method : (writable ? GUARDED_CALL : GUARDED_READ) + method), all(arguments, locals));
        }

        private Ast.Expr plainName(Ast.NameExpr name) {
            if (name.name().equals(binder)) throw refused("the state view '" + binder + "' cannot leave its guard");
            if (name.name().equals("self")) throw refused("use '" + binder + "', not 'self', inside a guard");
            return name;
        }

        private static IllegalArgumentException unsupported(Object node) {
            return refused(node.getClass().getSimpleName()
                    + " is not allowed inside handle_state; a guard cannot suspend, return, nest or create a closure");
        }
    }

    /** Whether {@code node} calls anything or creates an object. */
    private static boolean calls(Object node) {
        if (node instanceof Ast.CallExpr || node instanceof Ast.NewExpr) return true;
        for (Object child : children(node)) if (calls(child)) return true;
        return false;
    }

    /** The guard that computes the value of {@code arm}, or null: an empty block that is its first statement. */
    public static Ast.BlockStmt guardOf(Ast.MatchValueArm arm) {
        return !arm.prefixStatements().isEmpty() && arm.prefixStatements().getFirst() instanceof Ast.BlockStmt mark
                && mark.stateGuard() && mark.body().isEmpty() ? mark : null;
    }

    /** Whether a guard in {@code node} calls anything, so that the calls must be followed. */
    public static boolean hasGuardedCalls(Object node) {
        if (node instanceof Ast.BlockStmt block && block.stateGuard() && calls(block)) return true;
        if (node instanceof Ast.MatchValueArm arm && guardOf(arm) != null) return true;
        for (Object child : children(node)) if (hasGuardedCalls(child)) return true;
        return false;
    }

    /** Replaces each actor's sealed schema with its hidden private fields. */
    public static Ast.Program lower(Ast.Program program) {
        Set<String> declared = classNames(program);
        boolean changed = false;
        List<Ast.ModuleDecl> modules = new ArrayList<>();
        for (Ast.ModuleDecl module : program.modules()) {
            List<Ast.Decl> declarations = new ArrayList<>();
            boolean moduleChanged = false;
            for (Ast.Decl declaration : module.declarations()) {
                Ast.Decl lowered = declaration instanceof Ast.ClassDecl klass ? lower(klass, declared) : declaration;
                moduleChanged |= lowered != declaration;
                declarations.add(lowered);
            }
            modules.add(moduleChanged ? new Ast.ModuleDecl(module.name(), module.annotations(),
                    module.contracts(), declarations, module.visibility()) : module);
            changed |= moduleChanged;
        }
        return changed ? new Ast.Program(program.namespace(), program.imports(), modules, program.exports(), program.constants())
                : program;
    }

    private static boolean declaresStateAuthority(Ast.ClassDecl actor) {
        return actor.methods().stream().flatMap(method -> method.annotations().stream()).anyMatch(a ->
                a.name().equals(dev.oreslang.runtime.SealedScalarState.READ_AUTHORITY)
                        || a.name().equals(dev.oreslang.runtime.SealedScalarState.WRITE_AUTHORITY));
    }

    public static Set<String> classNames(Ast.Program program) {
        return program.modules().stream().flatMap(module -> module.declarations().stream())
                .filter(Ast.ClassDecl.class::isInstance).map(klass -> ((Ast.ClassDecl) klass).name())
                .collect(Collectors.toSet());
    }

    /** {@code declared} names the classes of the program: a user's Map is not the built-in one. */
    public static Ast.ClassDecl lower(Ast.ClassDecl actor, Set<String> declared) {
        return checkCollectionCalls(lowerFields(actor), declared);
    }

    private static Ast.ClassDecl lowerFields(Ast.ClassDecl actor) {
        boolean lowered = actor.fields().stream().anyMatch(field -> field.name().startsWith(PREFIX));
        if (actor.sealedStateFields().isEmpty()) {
            return !lowered && usesGuard(code(actor), false) ? guardPlainFields(actor) : actor;
        }
        if (declaresStateAuthority(actor)) {
            if (usesGuard(actor.methods(), false)) {
                throw refused("every method of '" + actor.name()
                        + "' that uses handle_state must declare 'using state.read' or 'using state.write'");
            }
            return actor; // admitted and run by SealedScalarState
        }
        if (actor.actorKind() == Ast.ActorKind.NONE || !actor.fields().isEmpty()) {
            throw refused("'" + actor.name() + "' is not an actor whose only fields are its sealed state");
        }
        if (!actor.parents().isEmpty()) {
            throw refused("actor '" + actor.name() + "' cannot combine sealed state with a parent actor");
        }
        if (usesGuard(actor.methods(), true)) {
            throw refused("actor '" + actor.name() + "' uses handle_state inside a closure or task");
        }
        checkReferences(actor, actor.sealedStateFields().stream().map(Ast.ProtectedStateField::name)
                .collect(Collectors.toSet()), actor.methods());
        List<Ast.FieldDecl> fields = new ArrayList<>();
        for (Ast.ProtectedStateField field : actor.sealedStateFields()) {
            // A missing initializer is marked internally by a literal with no value.
            // A lowered private field instead uses an absent initializer. Never pass
            // this marker to the type checker as a guest null expression.
            Ast.Expr initial = field.initializer();
            if (initial instanceof Ast.LiteralExpr literal && literal.value() == null) initial = null;
            fields.add(new Ast.FieldDecl(hiddenField(field.name()), Ast.Visibility.PRIVATE,
                    field.bindingKind(), field.type(), List.of(), initial, false));
        }
        return new Ast.ClassDecl(actor.name(), actor.visibility(), actor.isAbstract(), actor.actorKind(),
                actor.genericParameters(), actor.parents(), actor.interfaces(), fields, actor.constructor(),
                actor.methods(), actor.actorConcurrency(), List.of(), actor.annotations(),
                actor.actorMessageContract(), actor.migrations());
    }

    /**
     * Guards over plain {@code let} fields. Only a guard may name an actor's
     * state, whether or not the actor is serial, so each guarded field takes its
     * hidden name and a direct access is refused like one to {@code state { ... }}.
     */
    private static Ast.ClassDecl guardPlainFields(Ast.ClassDecl actor) {
        if (actor.actorKind() == Ast.ActorKind.NONE || actor.fields().isEmpty()) {
            throw refused("'" + actor.name() + "' uses handle_state but is not an actor with state fields");
        }
        if (usesGuard(code(actor), true)) {
            throw refused("actor '" + actor.name() + "' uses handle_state inside a closure or task");
        }
        checkReferences(actor, actor.fields().stream().map(Ast.FieldDecl::name)
                .collect(Collectors.toSet()), code(actor));
        List<Ast.FieldDecl> fields = actor.fields();
        Set<String> guarded = new HashSet<>();
        collectGuarded(code(actor), guarded);
        fields = fields.stream().map(field -> !guarded.contains(field.name()) ? field
                : new Ast.FieldDecl(hiddenField(field.name()), Ast.Visibility.PRIVATE, field.bindingKind(),
                        field.type(), field.annotations(), field.initializer(), field.mutableReferent(),
                        field.finalDeclaration(), field.compileTimeRequired())).toList();
        return new Ast.ClassDecl(actor.name(), actor.visibility(), actor.isAbstract(), actor.actorKind(),
                actor.genericParameters(), actor.parents(), actor.interfaces(), fields, actor.constructor(),
                actor.methods(), actor.actorConcurrency(), List.of(), actor.annotations(),
                actor.actorMessageContract(), actor.migrations());
    }

    private static List<?> code(Ast.ClassDecl actor) {
        return Arrays.asList(actor.constructor(), actor.methods());
    }

    private static void collectGuarded(Object node, Set<String> fields) {
        if (node instanceof Ast.MemberExpr member && isHidden(member.member())) fields.add(sourceName(member.member()));
        for (Object child : children(node)) collectGuarded(child, fields);
    }

    /** Admits a guard's collection calls once the field's declared type is known. */
    private static Ast.ClassDecl checkCollectionCalls(Ast.ClassDecl actor, Set<String> declared) {
        if (!callsCollection(code(actor))) return actor;
        Set<String> collections = actor.fields().stream()
                .filter(field -> field.type() != null && COLLECTIONS.contains(field.type().name())
                        && !declared.contains(field.type().name()))
                .map(Ast.FieldDecl::name).collect(Collectors.toSet());
        return new Ast.ClassDecl(actor.name(), actor.visibility(), actor.isAbstract(), actor.actorKind(),
                actor.genericParameters(), actor.parents(), actor.interfaces(), actor.fields(),
                (Ast.ConstructorDecl) plainCalls(actor, collections, actor.constructor()),
                actor.methods().stream().map(m -> (Ast.MethodDecl) plainCalls(actor, collections, m)).toList(),
                actor.actorConcurrency(), actor.sealedStateFields(), actor.annotations(),
                actor.actorMessageContract(), actor.migrations());
    }

    private static boolean callsCollection(Object node) {
        if (node instanceof Ast.MemberExpr member && member.member().startsWith(GUARDED_CALL)) return true;
        for (Object child : children(node)) if (callsCollection(child)) return true;
        return false;
    }

    /** A copy of {@code node} with the call marks removed; parts without one are shared. */
    private static Object plainCalls(Ast.ClassDecl actor, Set<String> collections, Object node) {
        if (node instanceof List<?> list) return list.stream().map(part -> plainCalls(actor, collections, part)).toList();
        if (node == null || !callsCollection(node)) return node;
        if (node instanceof Ast.MemberExpr member && member.member().startsWith(GUARDED_CALL)) {
            String field = ((Ast.MemberExpr) member.receiver()).member();
            boolean reads = member.member().startsWith(GUARDED_READ);
            String method = member.member().substring((reads ? GUARDED_READ : GUARDED_CALL).length());
            if (reads && collections.contains(field) && COLLECTION_WRITES.contains(method)) {
                throw refused("critical-read cannot change state field '" + sourceName(field) + "' with '" + method + "'");
            }
            return new Ast.MemberExpr(member.receiver(), method);
        }
        RecordComponent[] components = node.getClass().getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        try {
            for (int i = 0; i < components.length; i++) {
                types[i] = components[i].getType();
                values[i] = plainCalls(actor, collections, components[i].getAccessor().invoke(node));
            }
            return node.getClass().getDeclaredConstructor(types).newInstance(values);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** Whether a guard body occurs in {@code node}; with {@code closuresOnly}, inside a closure or task. */
    private static boolean usesGuard(Object node, boolean closuresOnly) {
        if (node instanceof Ast.MemberExpr member && !closuresOnly && member.member().startsWith(PREFIX)) return true;
        boolean outside = closuresOnly && !(node instanceof Ast.LambdaExpr || node instanceof Ast.TaskExpr);
        for (Object child : children(node)) if (usesGuard(child, outside)) return true;
        return false;
    }

    /** Guards name declared fields, and no other handle_state call remains: it has no lowering. */
    private static void checkReferences(Ast.ClassDecl actor, Set<String> declared, Object node) {
        if (node instanceof Ast.MemberExpr member && member.member().startsWith(PREFIX)
                && !declared.contains(sourceName(member.member()))) {
            throw refused("actor '" + actor.name() + "' has no state field '"
                    + member.member().substring(PREFIX.length()) + "'");
        }
        if (node instanceof Ast.CallExpr call && call.callee() instanceof Ast.MemberExpr member
                && member.member().equals("handle_state")
                && !(member.receiver() instanceof Ast.NameExpr owner && owner.name().equals("$imports$"))) {
            throw new IllegalArgumentException("ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED: actor '" + actor.name()
                    + "' must call self.handle_state(critical-read |s| -> ...) or, as a statement, "
                    + "self.handle_state(critical-write |s| -> ...)");
        }
        for (Object child : children(node)) checkReferences(actor, declared, child);
    }

    /**
     * Fields of self that {@code method} may assign, itself or through the
     * actor's own methods it calls, under their source names.
     */
    public static Set<String> assignedFields(Ast.MethodDecl method, Collection<Ast.MethodDecl> own) {
        Set<String> fields = new HashSet<>();
        if (method != null) collectAssigned(method.body(), own, new HashSet<>(Set.of(method.name())), fields);
        return fields;
    }

    /** Every member name in {@code method} and in the actor's own methods it calls, under source names. */
    static Set<String> namedMembers(Ast.MethodDecl method, Collection<Ast.MethodDecl> own) {
        Set<String> names = new HashSet<>();
        collectMembers(method.body(), own, new HashSet<>(Set.of(method.name())), names);
        return names;
    }

    private static void collectMembers(Object node, Collection<Ast.MethodDecl> own, Set<String> seen, Set<String> names) {
        if (node instanceof Ast.MemberExpr member) names.add(sourceName(member.member()));
        String called = !(node instanceof Ast.CallExpr call) ? null : call.callee() instanceof Ast.MemberExpr member ? member.member()
                : call.callee() instanceof Ast.NameExpr direct ? direct.name() : null;
        if (called != null && seen.add(called)) {
            for (Ast.MethodDecl callee : own) if (callee.name().equals(called)) collectMembers(callee.body(), own, seen, names);
        }
        for (Object child : children(node)) collectMembers(child, own, seen, names);
    }

    private static void collectAssigned(Object node, Collection<Ast.MethodDecl> own, Set<String> seen, Set<String> fields) {
        if (node instanceof Ast.AssignExpr assign && assign.target() instanceof Ast.MemberExpr member
                && member.receiver() instanceof Ast.NameExpr owner && owner.name().equals("self")) {
            fields.add(sourceName(member.member()));
        }
        if (node instanceof Ast.RuntimeCallExpr guard
                && guard.operation().equals(dev.oreslang.runtime.SealedScalarState.WRITE)
                && guard.arguments().getFirst() instanceof Ast.LambdaExpr body) {
            collectGuardWrites(body, body.parameters().getFirst().name(), fields);
        }
        if (node instanceof Ast.CallExpr call) {
            String name = call.callee() instanceof Ast.MemberExpr member ? member.member()
                    : call.callee() instanceof Ast.NameExpr direct ? direct.name() : null;
            if (name != null && seen.add(name)) {
                for (Ast.MethodDecl callee : own) {
                    if (callee.name().equals(name)) collectAssigned(callee.body(), own, seen, fields);
                }
            }
        }
        for (Object child : children(node)) collectAssigned(child, own, seen, fields);
    }

    /** Fields a guard over the leased state region assigns, as {@code s.field}. */
    private static void collectGuardWrites(Object node, String binder, Set<String> fields) {
        if (node instanceof Ast.AssignExpr assign && assign.target() instanceof Ast.MemberExpr member
                && member.receiver() instanceof Ast.NameExpr owner && owner.name().equals(binder)) {
            fields.add(member.member());
        }
        for (Object child : children(node)) collectGuardWrites(child, binder, fields);
    }

    /** The AST nodes and lists directly inside {@code node}. */
    public static List<?> children(Object node) {
        if (node instanceof List<?> list) return list;
        if (!(node instanceof Record record) || !record.getClass().getName().startsWith("dev.oreslang.ast.")) {
            return List.of();
        }
        List<Object> out = new ArrayList<>();
        try {
            for (RecordComponent component : record.getClass().getRecordComponents()) {
                Class<?> type = component.getType();
                if (type.isPrimitive() || type == String.class || type.isEnum()) continue;
                Object child = component.getAccessor().invoke(record);
                if (child != null) out.add(child);
            }
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
        return out;
    }
}
