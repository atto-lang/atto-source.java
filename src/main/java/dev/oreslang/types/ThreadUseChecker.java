package dev.oreslang.types;

import dev.oreslang.ast.Ast;
import dev.oreslang.imports.ImportRules;

import java.lang.reflect.RecordComponent;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * No thread is forgotten (atto-spec chapter 30): a created thread is run and a
 * handle is joined on every path that leaves their scope normally. An exception
 * may take them away.
 *
 * <p>No source text can spell the type of a thread, so it cannot be a parameter,
 * a field or a result. Every use therefore goes through a local name that this
 * checker saw being bound, and any use that it does not know is refused. Using
 * a name twice is the business of {@link OwnershipChecker}.</p>
 */
public final class ThreadUseChecker {
    /** {@code thread.create(f, x) with { … }}; the parser writes its options as arguments three and four. */
    public static final String CREATE_WITH = "$create_with";
    private static final String STAYS =
            "E_THREAD: a created thread and its handle stay with the code that made them, which runs and joins them";

    private enum Kind {
        NONE, CREATED, HANDLE, JOIN,
        /** What {@code trap!} gives for {@code run()}. */
        HANDLE_RESULT;
        boolean pending() { return this == CREATED || this == HANDLE || this == HANDLE_RESULT; }
        String missing() {
            return this == CREATED ? "E_THREAD: a created thread must be run" : "E_THREAD: a thread handle must be joined";
        }
    }

    private static final class Binding {
        final String name;
        final Kind kind;
        final int function;
        Binding(String name, Kind kind, int function) {
            this.name = name;
            this.kind = kind;
            this.function = function;
        }
    }

    private static final class Loop {
        final int scopes;
        final Set<Binding> afterBreaks = identitySet();
        boolean broken;
        Loop(int scopes) { this.scopes = scopes; }
    }

    private final Deque<Map<String, Binding>> scopes = new ArrayDeque<>();
    /** Bindings that the current path has still to use up. */
    private Set<Binding> pending = identitySet();
    /** Every binding used up so far, on any path. */
    private final Set<Binding> used = identitySet();
    /** What enclosing finally blocks and defers of this function use up on every way out. */
    private Set<Binding> byCleanup = identitySet();
    private Loop loop;
    private int function;
    private boolean reachable = true;

    private ThreadUseChecker() { }

    /** True for the built-in {@code thread}, if the program does not declare that name itself. */
    public static boolean isNamespace(Ast.Expr receiver) {
        return receiver instanceof Ast.NameExpr name && name.name().equals("thread");
    }

    public static Ast.Program check(Ast.Program program) {
        if (program.imports().stream().anyMatch(ThreadUseChecker::importsThread)) return program;
        for (Ast.ModuleDecl module : program.modules()) {
            if (module.name().equals("thread") || module.declarations().stream().anyMatch(ThreadUseChecker::declaresThread))
                return program;
        }
        if (mentionsThread(program, Collections.newSetFromMap(new IdentityHashMap<>())))
            new ThreadUseChecker().scan(program.modules());
        return program;
    }

    private static boolean importsThread(Ast.ImportDecl imported) {
        return imported.names().stream().anyMatch(name -> ImportRules.localName(imported, name).equals("thread"));
    }

    private static boolean declaresThread(Ast.Decl declaration) {
        return switch (declaration) {
            case Ast.FunctionDecl function -> function.name().equals("thread");
            case Ast.ClassDecl klass -> klass.name().equals("thread");
            default -> false;
        };
    }

    private static boolean mentionsThread(Object node, Set<Object> seen) {
        if (node instanceof Ast.MemberExpr member && isNamespace(member.receiver())) return true;
        if (node instanceof Iterable<?> many) {
            for (Object one : many) if (mentionsThread(one, seen)) return true;
            return false;
        }
        if (!isNode(node) || !seen.add(node)) return false;
        for (Object child : children(node)) if (mentionsThread(child, seen)) return true;
        return false;
    }

    private static boolean isNode(Object value) {
        return value instanceof Record && value.getClass().getEnclosingClass() == Ast.class
                && !(value instanceof Ast.TypeRef);
    }

    private static List<Object> children(Object node) {
        List<Object> result = new ArrayList<>();
        for (RecordComponent component : node.getClass().getRecordComponents()) {
            try {
                Object value = component.getAccessor().invoke(node);
                if (value instanceof List<?> || isNode(value)) result.add(value);
            } catch (ReflectiveOperationException impossible) {
                throw new IllegalStateException("cannot read syntax tree", impossible);
            }
        }
        return result;
    }

    // ---- functions ------------------------------------------------------

    /** Finds every callable below a declaration and checks it by itself. */
    private void scan(Object node) {
        if (node instanceof List<?> many) {
            for (Object one : many) scan(one);
        } else if (node instanceof Ast.FunctionDecl declared) {
            function(declared.parameters(), declared.body(), null);
        } else if (node instanceof Ast.MethodDecl declared) {
            function(declared.parameters(), declared.body(), null);
        } else if (node instanceof Ast.ConstructorDecl declared) {
            function(declared.parameters(), declared.body(), null);
        } else if (node instanceof Ast.Expr initializer) {
            function(List.of(), null, initializer);
        } else if (isNode(node)) {
            for (Object child : children(node)) scan(child);
        }
    }

    private void function(List<Ast.Param> parameters, List<Ast.Stmt> body, Ast.Expr result) {
        Set<Binding> outerPending = pending, outerCleanup = byCleanup;
        Loop outerLoop = loop;
        boolean outerReachable = reachable;
        int outerFunction = function;
        pending = identitySet();
        byCleanup = identitySet();
        loop = null;
        reachable = true;
        function = outerFunction + 1;
        scopes.push(new HashMap<>());
        for (Ast.Param parameter : parameters) define(parameter.name(), Kind.NONE);
        if (body != null) block(body);
        else stays(expr(result));
        scopes.pop();
        pending = outerPending;
        byCleanup = outerCleanup;
        loop = outerLoop;
        reachable = outerReachable;
        function = outerFunction;
    }

    // ---- names ----------------------------------------------------------

    private void define(String name, Kind kind) {
        if (name == null) return;
        Binding binding = new Binding(name, kind, function);
        scopes.peek().put(name, binding);
        if (kind.pending()) pending.add(binding);
    }

    private Binding lookup(String name) {
        for (Map<String, Binding> scope : scopes) {
            Binding found = scope.get(name);
            if (found != null) return found;
        }
        return null;
    }

    private static Set<Binding> identitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }

    private static Set<Binding> copy(Set<Binding> source) {
        Set<Binding> result = identitySet();
        result.addAll(source);
        return result;
    }

    private void requireUsed(Iterable<Binding> leaving) {
        for (Binding binding : leaving)
            if (pending.contains(binding) && !byCleanup.contains(binding))
                throw new IllegalArgumentException(binding.kind.missing() + " on every path, and `" + binding.name + "` is not");
    }

    private static void stays(Kind kind) {
        if (kind == Kind.JOIN) throw new IllegalArgumentException("E_THREAD: join() must be awaited immediately");
        if (kind != Kind.NONE) throw new IllegalArgumentException(STAYS);
    }

    // ---- statements -----------------------------------------------------

    private void block(List<Ast.Stmt> body) {
        scopes.push(new HashMap<>());
        for (Ast.Stmt statement : body) statement(statement);
        if (reachable) requireUsed(scopes.peek().values());
        pending.removeAll(scopes.peek().values());
        scopes.pop();
    }

    /** One of several ways on. Afterwards {@code join} merges where they meet. */
    private final class Branches {
        private final Set<Binding> entry = copy(pending);
        private final boolean entered = reachable;
        private final Set<Binding> out = identitySet();
        private boolean any;

        void begin() {
            pending = copy(entry);
            reachable = entered;
        }

        void end() {
            if (!reachable) return;
            out.addAll(pending);
            any = true;
        }

        void run(Runnable branch) {
            begin();
            branch.run();
            end();
        }

        void join() {
            pending = copy(out);
            reachable = any;
        }
    }

    private void maybe(Runnable branch) {
        Branches ways = new Branches();
        ways.run(() -> { });
        ways.run(branch);
        ways.join();
    }

    private void statement(Ast.Stmt statement) {
        switch (statement) {
            case Ast.BindingStmt binding -> {
                Kind kind = binding.initializer() == null ? Kind.NONE : expr(binding.initializer());
                if (kind == Kind.JOIN) stays(kind);
                define(binding.name(), kind);
            }
            case Ast.ExprStmt effect -> {
                Kind kind = expr(effect.expression());
                if (kind == Kind.JOIN) stays(kind);
                if (kind.pending())
                    throw new IllegalArgumentException(kind.missing() + " on every path, and this one has no name");
                if (effect.expression() instanceof Ast.RuntimeCallExpr runtime && TypeChecker.isExceptionalEffect(runtime))
                    reachable = false;
            }
            case Ast.ReturnStmt returned -> {
                if (returned.value() != null) stays(expr(returned.value()));
                if (reachable) requireUsed(pending.stream().filter(binding -> binding.function == function).toList());
                reachable = false;
            }
            case Ast.BreakStmt ignored -> {
                leaveLoop();
                if (loop != null && reachable) {
                    loop.afterBreaks.addAll(pending);
                    loop.broken = true;
                }
                reachable = false;
            }
            case Ast.ContinueStmt ignored -> {
                leaveLoop();
                reachable = false;
            }
            case Ast.BlockStmt inner -> block(inner.body());
            case Ast.TaskScopeStmt scope -> {
                if (scope.deadlineMillis() != null) stays(expr(scope.deadlineMillis()));
                block(scope.body());
            }
            case Ast.UsingTelemetrySpanStmt span -> {
                stays(expr(span.name()));
                block(span.body());
            }
            case Ast.DeferStmt deferred -> {
                // It runs on every way out from here on.
                Set<Binding> before = copy(pending);
                if (deferred.expression() instanceof Ast.LambdaExpr cleanup && cleanup.parameters().isEmpty())
                    inline(cleanup);
                else drop(expr(deferred.expression()));
                before.removeAll(pending);
                byCleanup.addAll(before);
            }
            case Ast.IfStmt conditional -> {
                Branches ways = new Branches();
                Set<Binding> untilHere = copy(pending);
                for (Ast.IfBranch branch : conditional.branches()) {
                    pending = copy(untilHere);
                    stays(expr(branch.condition()));
                    untilHere = copy(pending);
                    block(branch.body());
                    ways.end();
                    reachable = ways.entered;
                }
                pending = untilHere;
                block(conditional.elseBody());
                ways.end();
                ways.join();
            }
            case Ast.MatchStmt match -> {
                Kind subject = expr(match.subject());
                if (subject != Kind.HANDLE_RESULT) stays(subject);
                Branches ways = new Branches();
                boolean handleTaken = false;
                for (Ast.MatchArm arm : match.arms()) {
                    boolean taken = handleTaken;
                    ways.run(() -> arm(subject, arm.pattern(), taken, arm.guard(), () -> block(arm.body())));
                    handleTaken |= takesHandle(arm.pattern()) && arm.guard() == null;
                }
                ways.join();
            }
            case Ast.SwitchStmt choice -> {
                stays(expr(choice.subject()));
                Branches ways = new Branches();
                for (Ast.SwitchCase one : choice.cases()) ways.run(() -> block(one.body()));
                ways.run(() -> block(choice.defaultBody()));
                ways.join();
            }
            case Ast.TryStmt attempted -> attempt(attempted);
            case Ast.LoopStmt endless -> repeat(null, () -> block(endless.body()), false);
            case Ast.DoWhileStmt loop -> repeat(null, () -> { block(loop.body()); stays(expr(loop.condition())); }, true);
            case Ast.ForStmt counted -> {
                scopes.push(new HashMap<>());
                if (counted.initializer() != null) statement(counted.initializer());
                if (counted.condition() != null) stays(expr(counted.condition()));
                repeat(null, () -> {
                    block(counted.body());
                    if (counted.update() != null) stays(expr(counted.update()));
                }, counted.condition() != null);
                if (reachable) requireUsed(scopes.peek().values());
                pending.removeAll(scopes.peek().values());
                scopes.pop();
            }
            case Ast.ForOfStmt each -> {
                stays(expr(each.iterable()));
                repeat(each.bindingName(), () -> block(each.body()), true);
            }
            default -> unknown(statement);
        }
    }

    /** A deferred block, which runs in this function but not now. */
    private void inline(Ast.LambdaExpr cleanup) {
        boolean before = reachable;
        Set<Binding> covered = byCleanup;
        byCleanup = copy(pending);
        if (cleanup.blockBody() != null) block(cleanup.blockBody());
        else drop(expr(cleanup.expressionBody()));
        byCleanup = covered;
        reachable = before;
    }

    private static void drop(Kind kind) {
        if (kind == Kind.JOIN) stays(kind);
        if (kind.pending()) throw new IllegalArgumentException(kind.missing() + " on every path");
    }

    private void leaveLoop() {
        if (loop == null || !reachable) return;
        List<Binding> leaving = new ArrayList<>();
        int inside = scopes.size() - loop.scopes;
        for (Map<String, Binding> scope : scopes) {
            if (inside-- <= 0) break;
            leaving.addAll(scope.values());
        }
        requireUsed(leaving);
    }

    /** A body that runs any number of times; what it uses up of the code around it does not count, except by break. */
    private void repeat(String name, Runnable body, boolean endsByItself) {
        Loop outer = loop;
        loop = new Loop(scopes.size());
        Set<Binding> entry = copy(pending);
        boolean entered = reachable;
        scopes.push(new HashMap<>());
        define(name, Kind.NONE);
        body.run();
        scopes.pop();
        Loop ended = loop;
        loop = outer;
        pending = endsByItself ? entry : identitySet();
        pending.addAll(ended.afterBreaks);
        reachable = entered && (endsByItself || ended.broken);
    }

    private void attempt(Ast.TryStmt attempted) {
        Set<Binding> outer = byCleanup;
        if (!attempted.finallyBody().isEmpty()) byCleanup = usedUpBy(attempted.finallyBody(), outer);
        Branches ways = new Branches();
        Set<Binding> usedBefore = copy(used);
        used.clear();
        ways.run(() -> block(attempted.body()));
        // What the body had used up may be gone when an exception arrives.
        Set<Binding> gone = copy(used);
        used.addAll(usedBefore);
        if (attempted.hasCatch()) {
            ways.run(() -> {
                pending.removeAll(gone);
                scopes.push(new HashMap<>());
                define(attempted.errorName(), Kind.NONE);
                block(attempted.catchBody());
                scopes.pop();
            });
        }
        byCleanup = outer;
        ways.join();
        if (!attempted.finallyBody().isEmpty()) {
            boolean after = reachable;
            reachable = true;
            block(attempted.finallyBody());
            reachable &= after;
        }
    }

    /** The bindings that this cleanup uses up whenever it runs, and those that an outer one does. */
    private Set<Binding> usedUpBy(List<Ast.Stmt> cleanup, Set<Binding> outer) {
        Set<Binding> before = copy(pending), usedBefore = copy(used);
        boolean entered = reachable;
        reachable = true;
        block(cleanup);
        Set<Binding> result = copy(before);
        result.removeAll(pending);
        result.addAll(outer);
        pending = before;
        used.clear();
        used.addAll(usedBefore);
        reachable = entered;
        return result;
    }

    /** {@code Ok(name)}, which takes the handle out of a trapped {@code run()}. */
    private static boolean takesHandle(Ast.Pattern pattern) {
        return pattern instanceof Ast.ConstructorPattern constructor && constructor.constructor().equals("Ok")
                && constructor.arguments().size() == 1
                && constructor.arguments().getFirst() instanceof Ast.BindingPattern;
    }

    private void arm(Kind subject, Ast.Pattern pattern, boolean handleTaken, Ast.Expr guard, Runnable body) {
        scopes.push(new HashMap<>());
        patternNames(pattern);
        if (subject == Kind.HANDLE_RESULT) {
            if (takesHandle(pattern)) {
                define(((Ast.BindingPattern) ((Ast.ConstructorPattern) pattern).arguments().getFirst()).name(), Kind.HANDLE);
            } else if (!handleTaken && !(pattern instanceof Ast.ConstructorPattern error && error.constructor().equals("Err"))) {
                throw new IllegalArgumentException(Kind.HANDLE.missing() + ", and this arm can drop it; take it with `on Ok(handle)`");
            }
        }
        if (guard != null) stays(expr(guard));
        body.run();
        if (reachable) requireUsed(scopes.peek().values());
        pending.removeAll(scopes.peek().values());
        scopes.pop();
    }

    private void patternNames(Object pattern) {
        if (pattern instanceof Ast.BindingPattern name) define(name.name(), Kind.NONE);
        else if (pattern instanceof Ast.TypePattern typed) define(typed.binding(), Kind.NONE);
        else if (pattern instanceof List<?> many) many.forEach(this::patternNames);
        else if (isNode(pattern)) children(pattern).forEach(this::patternNames);
    }

    // ---- expressions ----------------------------------------------------

    private Kind expr(Ast.Expr expression) {
        switch (expression) {
            case Ast.NameExpr name -> {
                Binding binding = lookup(name.name());
                if (binding == null || binding.kind == Kind.NONE) return Kind.NONE;
                if (binding.function != function)
                    throw new IllegalArgumentException("E_THREAD: a task or a lambda cannot take `" + name.name()
                            + "`; the code that made a thread also runs and joins it");
                pending.remove(binding);
                used.add(binding);
                return binding.kind;
            }
            case Ast.AwaitExpr awaited -> {
                Kind kind = expr(awaited.expression());
                if (kind != Kind.JOIN) stays(kind);
                return Kind.NONE;
            }
            case Ast.TrapExpr trapped -> {
                Kind kind = expr(trapped.expression());
                if (kind == Kind.HANDLE) return Kind.HANDLE_RESULT;
                stays(kind);
                return Kind.NONE;
            }
            case Ast.RuntimeCallExpr runtime when runtime.operation().equals("propagate") -> {
                for (Ast.Expr argument : runtime.arguments()) stays(expr(argument));
                if (reachable) requireUsed(pending.stream().filter(binding -> binding.function == function).toList());
                return Kind.NONE;
            }
            case Ast.CallExpr call -> {
                return call(call);
            }
            case Ast.ConditionalExpr choice -> {
                stays(expr(choice.condition()));
                Branches ways = new Branches();
                ways.run(() -> stays(expr(choice.whenTrue())));
                ways.run(() -> stays(expr(choice.whenFalse())));
                ways.join();
                return Kind.NONE;
            }
            case Ast.BinaryExpr binary -> {
                stays(expr(binary.left()));
                if (Set.of("&&", "||", "and", "or", "??").contains(binary.operator()))
                    maybe(() -> stays(expr(binary.right())));
                else stays(expr(binary.right()));
                return Kind.NONE;
            }
            case Ast.LambdaExpr lambda -> {
                function(lambda.parameters(), lambda.blockBody(), lambda.expressionBody());
                return Kind.NONE;
            }
            case Ast.TaskExpr task -> {
                function(List.of(), task.body(), null);
                return Kind.NONE;
            }
            case Ast.TryExpr tried -> {
                attempt(tried.attempt());
                return Kind.NONE;
            }
            case Ast.MatchExpr match -> {
                Kind subject = expr(match.subject());
                if (subject != Kind.HANDLE_RESULT) stays(subject);
                Branches ways = new Branches();
                boolean handleTaken = false;
                for (Ast.MatchValueArm arm : match.arms()) {
                    boolean taken = handleTaken;
                    ways.run(() -> arm(subject, arm.pattern(), taken, arm.guard(), () -> {
                        for (Ast.Stmt statement : arm.prefixStatements()) statement(statement);
                        stays(expr(arm.value()));
                    }));
                    handleTaken |= takesHandle(arm.pattern()) && arm.guard() == null;
                }
                ways.join();
                return Kind.NONE;
            }
            default -> {
                unknown(expression);
                return Kind.NONE;
            }
        }
    }

    private Kind call(Ast.CallExpr call) {
        if (call.callee() instanceof Ast.MemberExpr member) {
            if (isNamespace(member.receiver()) && lookup("thread") == null) {
                for (Ast.Expr argument : call.arguments()) stays(expr(argument));
                return member.member().equals("create") || member.member().equals(CREATE_WITH) ? Kind.CREATED : Kind.NONE;
            }
            Kind receiver = expr(member.receiver());
            if (receiver != Kind.NONE) {
                if (!call.arguments().isEmpty()) stays(receiver);
                if (receiver == Kind.CREATED && member.member().equals("run")) return Kind.HANDLE;
                if (receiver == Kind.HANDLE && member.member().equals("join")) return Kind.JOIN;
                if (receiver == Kind.HANDLE_RESULT && member.member().equals("unwrap")) return Kind.HANDLE;
                if (receiver == Kind.JOIN) stays(receiver);
                throw new IllegalArgumentException(switch (receiver) {
                    case CREATED -> "E_THREAD: a created thread only has run";
                    case HANDLE -> "E_THREAD: a thread handle only has join";
                    default -> STAYS;
                });
            }
        } else {
            stays(expr(call.callee()));
        }
        for (Ast.Expr argument : call.arguments()) stays(expr(argument));
        return Kind.NONE;
    }

    /** Any other syntax: its expressions run in order, and each of its blocks may or may not run. */
    private void unknown(Object node) {
        if (node instanceof Ast.Expr expression && !isLeaf(expression)) {
            for (Object child : children(expression)) visit(child);
        } else if (!(node instanceof Ast.Expr)) {
            for (Object child : children(node)) visit(child);
        }
    }

    private static boolean isLeaf(Ast.Expr expression) {
        return expression instanceof Ast.LiteralExpr;
    }

    private void visit(Object child) {
        switch (child) {
            case List<?> many when !many.isEmpty() && many.getFirst() instanceof Ast.Stmt -> {
                @SuppressWarnings("unchecked")
                List<Ast.Stmt> body = (List<Ast.Stmt>) many;
                maybe(() -> block(body));
            }
            case List<?> many -> many.forEach(this::visit);
            case Ast.Expr expression -> stays(expr(expression));
            case Ast.Stmt statement -> statement(statement);
            case Ast.Pattern ignored -> { }
            case null -> { }
            default -> {
                if (child instanceof Ast.FunctionDecl || child instanceof Ast.MethodDecl || child instanceof Ast.ConstructorDecl) scan(child);
                else if (isNode(child)) for (Object inner : children(child)) visit(inner);
            }
        }
    }
}
