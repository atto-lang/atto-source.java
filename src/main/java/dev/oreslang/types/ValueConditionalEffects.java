package dev.oreslang.types;

import dev.oreslang.ast.Ast;
import dev.oreslang.ast.SealedActorState;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Refuses a value conditional that has an effect (atto-spec, chapter 27).
 *
 * <p>Every part of a value {@code if}, {@code elif} or ternary is checked: each
 * predicate and each arm, taken or not, and every function, method, override
 * and interface implementation that it can call. The message names the effect
 * and the calls that lead to it.
 *
 * <p>Calls are followed through the declarations the type checker resolved, not
 * through their spelling. A call whose body this compilation does not have, such
 * as a function value or an imported module, is not proved pure here and is
 * still accepted.
 */
final class ValueConditionalEffects {
    /** What the type checker learned about calls, by call identity. */
    static final class Calls {
        private final Map<Ast.CallExpr, Object> targets = new IdentityHashMap<>();
        private final Map<Ast.CallExpr, Dispatch> dispatches = new IdentityHashMap<>();
        private final Map<Ast.CallExpr, String> effects = new IdentityHashMap<>();

        void function(Ast.CallExpr call, Ast.FunctionDecl target) { targets.put(call, target); }
        void method(Ast.CallExpr call, String owner, Ast.MethodDecl target) {
            targets.put(call, target);
            if (!target.isStatic()) dispatched(call, owner, target.name());
        }
        void dispatched(Ast.CallExpr call, String owner, String method) {
            dispatches.put(call, new Dispatch(owner, method, call.arguments().size()));
        }
        void effect(Ast.CallExpr call, String what) { effects.put(call, what); }
    }
    private record Dispatch(String owner, String method, int arity) { }

    /** One callable body: its first effect and the callables it reaches. */
    private static final class Summary {
        String effect;
        final Set<Object> calls = Collections.newSetFromMap(new IdentityHashMap<>());
        final List<Object> ordered = new ArrayList<>();
        void mark(String what) { if (effect == null) effect = what; }
        void call(Object callee) { if (callee != null && calls.add(callee)) ordered.add(callee); }
    }

    private final Calls calls;
    private final Map<String, List<Ast.ClassDecl>> classes = new HashMap<>();
    private final Map<Object, Summary> summaries = new IdentityHashMap<>();

    private ValueConditionalEffects(Calls calls) { this.calls = calls; }

    static void check(Ast.Program program, Calls calls) {
        var pass = new ValueConditionalEffects(calls);
        for (var module : program.modules()) {
            for (var declaration : module.declarations()) {
                if (declaration instanceof Ast.ClassDecl klass) {
                    pass.classes.computeIfAbsent(klass.name(), ignored -> new ArrayList<>()).add(klass);
                }
            }
        }
        for (var module : program.modules()) {
            for (var declaration : module.declarations()) {
                if (declaration instanceof Ast.FunctionDecl fn) {
                    pass.conditionals(fn.body(), fn.name(), names(fn.parameters()));
                } else if (declaration instanceof Ast.ClassDecl klass) {
                    for (var field : klass.fields()) {
                        pass.conditionals(field.initializer(), klass.name() + "." + field.name(), Set.of());
                    }
                    if (klass.constructor() != null) {
                        pass.conditionals(klass.constructor().body(), klass.name() + ".constructor",
                                names(klass.constructor().parameters()));
                    }
                    for (var method : klass.methods()) {
                        pass.conditionals(method.body(), klass.name() + "." + method.name(), names(method.parameters()));
                    }
                } else if (declaration instanceof Ast.FieldDecl field) {
                    pass.conditionals(field.initializer(), field.name(), Set.of());
                }
            }
        }
    }

    private static Set<String> names(List<Ast.Param> parameters) {
        var names = new HashSet<String>();
        for (var parameter : parameters) names.add(parameter.name());
        return names;
    }

    /** Checks the outermost value conditionals in {@code node}; each covers those inside it. */
    private void conditionals(Object node, String owner, Set<String> parameters) {
        var pending = new ArrayDeque<Object>();
        if (node != null) pending.push(node);
        Set<String> locals = null;
        while (!pending.isEmpty()) {
            Object next = pending.pop();
            if (next instanceof Ast.ConditionalExpr conditional) {
                if (locals == null) locals = bound(node, parameters);
                verify(conditional, owner, locals);
                continue;
            }
            for (Object child : SealedActorState.children(next)) pending.push(child);
        }
    }

    private void verify(Ast.ConditionalExpr conditional, String owner, Set<String> locals) {
        var direct = new Summary();
        new Scan(direct, locals, Set.of(), true).visit(conditional);
        if (direct.effect != null) throw refuse(owner, direct.effect, List.of());
        var seen = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        var pending = new ArrayDeque<List<Object>>();
        for (var callee : direct.ordered) pending.addLast(List.of(callee));
        // Breadth first, so the message shows a shortest call path.
        while (!pending.isEmpty()) {
            var path = pending.removeFirst();
            Object callee = path.getLast();
            if (!seen.add(callee)) continue;
            var summary = summary(callee);
            if (summary.effect != null) throw refuse(owner, summary.effect, path);
            for (var next : summary.ordered) {
                var longer = new ArrayList<>(path);
                longer.add(next);
                pending.addLast(longer);
            }
        }
    }

    private static IllegalArgumentException refuse(String owner, String effect, List<Object> path) {
        var message = new StringBuilder("E_IF_EFFECT: value conditional in ")
                .append(owner).append(" includes ").append(effect);
        for (int i = 0; i < path.size(); i++) {
            message.append(i == 0 ? " through " : " -> ").append(switch (path.get(i)) {
                case Ast.FunctionDecl fn -> fn.name();
                case Ast.MethodDecl method -> method.name();
                default -> "a constructor";
            });
        }
        return new IllegalArgumentException(message.append("; use an if statement").toString());
    }

    private Summary summary(Object callable) {
        var known = summaries.get(callable);
        if (known != null) return known;
        var summary = new Summary();
        summaries.put(callable, summary);
        switch (callable) {
            case Ast.FunctionDecl fn -> body(summary, fn.body(), fn.parameters(), false);
            case Ast.MethodDecl method -> body(summary, method.body(), method.parameters(), false);
            case Ast.ConstructorDecl made -> body(summary, made.body(), made.parameters(), true);
            default -> throw new IllegalStateException("not a callable: " + callable.getClass());
        }
        return summary;
    }

    private void body(Summary summary, List<Ast.Stmt> body, List<Ast.Param> parameters, boolean constructor) {
        var outside = names(parameters);
        var own = bound(body, Set.of());
        own.removeAll(outside);
        // A constructor fills in the object that it makes.
        if (constructor) own.add("self");
        outside.addAll(own);
        new Scan(summary, outside, own, false).visit(body);
    }

    /** Every name that a binding, pattern or parameter introduces in {@code node}. */
    private static Set<String> bound(Object node, Set<String> parameters) {
        var names = new HashSet<>(parameters);
        var pending = new ArrayDeque<Object>();
        if (node != null) pending.push(node);
        while (!pending.isEmpty()) {
            Object next = pending.pop();
            switch (next) {
                case Ast.BindingStmt binding -> names.add(binding.name());
                case Ast.DestructureBinding binding -> names.add(binding.name());
                case Ast.Param parameter -> names.add(parameter.name());
                case Ast.ForOfStmt loop -> names.add(loop.bindingName());
                case Ast.BindingPattern pattern -> names.add(pattern.name());
                case Ast.CaptureExpr capture -> names.add(capture.name());
                default -> { }
            }
            for (Object child : SealedActorState.children(next)) pending.push(child);
        }
        return names;
    }

    private final class Scan {
        private final Summary summary;
        /** Names that hide a namespace such as {@code stdio}. */
        private final Set<String> locals;
        /** Names whose storage nothing outside this body can see. */
        private final Set<String> own;
        /** True inside the conditional itself, where no assignment is allowed. */
        private final boolean strict;

        Scan(Summary summary, Set<String> locals, Set<String> own, boolean strict) {
            this.summary = summary;
            this.locals = locals;
            this.own = own;
            this.strict = strict;
        }

        void visit(Object node) {
            if (summary.effect != null) return;
            switch (node) {
                // Making a closure runs nothing. Calling one is handled at the call.
                case Ast.LambdaExpr ignored -> { return; }
                case Ast.CallExpr call -> call(call);
                case Ast.NewExpr made -> constructor(made);
                case Ast.AssignExpr assign -> {
                    if (strict || !own.contains(root(assign.target()))) summary.mark("assignment");
                }
                case Ast.UnaryExpr unary -> {
                    if ((unary.operator().equals("++") || unary.operator().equals("--"))
                            && (strict || !own.contains(root(unary.operand())))) summary.mark("assignment");
                }
                case Ast.RuntimeCallExpr runtime -> {
                    switch (runtime.operation()) {
                        case "spawn" -> summary.mark("actor creation");
                        case "workflow_request", "detach", "cooperate" -> summary.mark("a scheduler operation");
                        default -> { }
                    }
                }
                case Ast.AwaitExpr await -> {
                    // `await 1` is the identity on an integer. No Future is used.
                    if (!(await.expression() instanceof Ast.LiteralExpr)) summary.mark("await");
                }
                case Ast.TaskExpr ignored -> summary.mark("task creation");
                case Ast.TaskScopeStmt ignored -> summary.mark("task creation");
                case Ast.ChannelOpExpr ignored -> summary.mark("a channel operation");
                case Ast.SelectExpr ignored -> summary.mark("channel selection");
                case Ast.SelectStmt ignored -> summary.mark("channel selection");
                case Ast.DynamicSelectExpr ignored -> summary.mark("channel selection");
                default -> { }
            }
            for (Object child : SealedActorState.children(node)) visit(child);
        }

        private void call(Ast.CallExpr call) {
            String known = calls.effects.get(call);
            if (known == null && call.callee() instanceof Ast.MemberExpr member) known = namespace(member);
            if (known != null) {
                summary.mark(known);
                return;
            }
            summary.call(calls.targets.get(call));
            var dispatch = calls.dispatches.get(call);
            if (dispatch != null) overrides(dispatch);
            // A closure that is called, or passed to a call, may run.
            if (call.callee() instanceof Ast.LambdaExpr lambda) closure(lambda);
            for (var argument : DirectNamedCallV1.sourceArguments(call.arguments())) {
                if (argument instanceof Ast.LambdaExpr lambda) closure(lambda);
            }
        }

        private void closure(Ast.LambdaExpr lambda) {
            for (Object child : SealedActorState.children(lambda)) visit(child);
        }

        private String namespace(Ast.MemberExpr member) {
            Ast.Expr receiver = member.receiver();
            while (receiver instanceof Ast.MemberExpr inner) receiver = inner.receiver();
            if (!(receiver instanceof Ast.NameExpr root) || locals.contains(root.name())) return null;
            return root.name().equals("stdio") && !classes.containsKey("stdio") ? "stdio output" : null;
        }

        private void constructor(Ast.NewExpr made) {
            var found = classes.get(made.type().name());
            if (found != null && found.size() == 1) summary.call(found.getFirst().constructor());
        }

        private void overrides(Dispatch dispatch) {
            for (var group : classes.values()) {
                for (var klass : group) {
                    if (!descends(klass, dispatch.owner(), new HashSet<>())) continue;
                    for (var method : klass.methods()) {
                        if (!method.isStatic() && method.name().equals(dispatch.method())
                                && method.parameters().size() == dispatch.arity()) summary.call(method);
                    }
                }
            }
        }

        private boolean descends(Ast.ClassDecl klass, String ancestor, Set<String> seen) {
            if (!seen.add(klass.name())) return false;
            for (var parents : List.of(klass.parents(), klass.interfaces())) {
                for (var parent : parents) {
                    if (parent.name().equals(ancestor)) return true;
                    for (var next : classes.getOrDefault(parent.name(), List.of())) {
                        if (descends(next, ancestor, seen)) return true;
                    }
                }
            }
            return false;
        }

        /** The name that an assigned place starts from, or "" when it has none. */
        private static String root(Ast.Expr place) {
            while (true) {
                switch (place) {
                    case Ast.MemberExpr member -> place = member.receiver();
                    case Ast.IndexExpr index -> place = index.receiver();
                    case Ast.NameExpr name -> { return name.name(); }
                    default -> { return ""; }
                }
            }
        }
    }
}
