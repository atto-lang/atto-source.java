package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.ast.SealedActorState;
import dev.oreslang.imports.ImportRules;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipDiagnosticCode;
import dev.oreslang.types.RuntimeParkingLoanGraph;
import dev.oreslang.types.TypeChecker;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Mandatory whole-source-graph proof for the linked typed request profile, for each call of a
 * function from another file while a loan is live: that function must not wait, and for each call inside
 * handle_state: nothing it reaches may wait, send, spawn or use the actor.
 * Every reachable ordinary callable is rechecked when any source body changes, including cached importers. */
public final class SourceRequestEffectVerifier {
    private record Checked(Ast.Program program, TypeChecker.RequestEffectFacts requestEffects) { }
    private final Map<String, Checked> units;
    private final Map<String, Map<String, String>> imports;
    private final Map<String, Set<Object>> visited = new HashMap<>();
    private record Declaration(String unit, Ast.Decl node) { }
    private boolean visit(String unit, Object bodyOwner) {
        return visited.computeIfAbsent(unit, ignored -> Collections.newSetFromMap(new IdentityHashMap<>())).add(bodyOwner);
    }

    /**
     * What a body may contain and still be proven not to wait, next to a loop over an array. Anything else is
     * refused: a for loop over a channel or a generator, a resource block, or an operator that can also send or receive.
     */
    private static final Set<Class<?>> NO_WAIT_NODES = Set.of(
            Ast.BindingStmt.class, Ast.ReturnStmt.class, Ast.ExprStmt.class, Ast.DeferStmt.class,
            Ast.BlockStmt.class, Ast.BreakStmt.class, Ast.ContinueStmt.class, Ast.IfStmt.class,
            Ast.MatchStmt.class, Ast.SwitchStmt.class, Ast.TryStmt.class, Ast.ForStmt.class,
            Ast.DoWhileStmt.class, Ast.LoopStmt.class,
            Ast.LiteralExpr.class, Ast.NameExpr.class, Ast.BinaryExpr.class, Ast.UnaryExpr.class,
            Ast.AssignExpr.class, Ast.ConditionalExpr.class, Ast.MatchExpr.class, Ast.TypeTestExpr.class,
            Ast.PatternTestExpr.class, Ast.CastExpr.class, Ast.NamedArgExpr.class, Ast.CallExpr.class,
            Ast.RuntimeCallExpr.class, Ast.MemberExpr.class, Ast.IndexExpr.class, Ast.NewExpr.class,
            Ast.TrapExpr.class, Ast.ListExpr.class, Ast.TupleExpr.class, Ast.ObjectExpr.class);
    private final boolean provesNoWait;
    /** Proves the calls of a state guard. */
    private final boolean inStateGuard;

    private SourceRequestEffectVerifier(Map<String, Checked> units, Map<String, Map<String, String>> imports,
                                        boolean provesNoWait, boolean inStateGuard) {
        this.units = units;
        this.imports = imports;
        this.provesNoWait = provesNoWait;
        this.inStateGuard = inStateGuard;
    }

    private SourceRequestEffectVerifier(Map<String, IncrementalCompiler.CompiledUnit> units,
                                        Map<String, Map<String, String>> imports, boolean provesNoWait) {
        this(checked(units), imports, provesNoWait, false);
    }

    private static Map<String, Checked> checked(Map<String, IncrementalCompiler.CompiledUnit> units) {
        Map<String, Checked> out = new java.util.LinkedHashMap<>();
        units.forEach((id, unit) -> out.put(id, new Checked(unit.program(), unit.requestEffects())));
        return out;
    }

    static void verify(Map<String, IncrementalCompiler.CompiledUnit> units, Map<String, Map<String, String>> imports) {
        verifyCallsUnderLoan(units, imports);
        verifyWaitingCalls(units, imports);
        var guards = new SourceRequestEffectVerifier(checked(units), imports, true, true);
        for (var unit : units.values()) {
            try { guards.guards(unit.unitId(), unit.program()); }
            catch (IllegalArgumentException unproved) { throw refused(unit, unproved); }
        }
        var proof = new SourceRequestEffectVerifier(units, imports, false);
        for (var unit : units.values()) {
            TypeChecker.RequestEffectFacts facts = unit.requestEffects();
            if (facts == null) continue;
            for (Ast.ClassDecl actor : facts.actors()) {
                try { proof.actor(unit.unitId(), actor); }
                catch (IllegalArgumentException failure) {
                    throw new IllegalArgumentException("E_TYPED_REQUEST_EFFECT: " + unit.unitId() + " actor "
                            + actor.name() + ": " + failure.getMessage(), failure);
                }
            }
        }
    }

    /** The same proof for the guards of one program that is checked without the files it imports. */
    public static void verifyGuards(Ast.Program program, TypeChecker.RequestEffectFacts facts) {
        new SourceRequestEffectVerifier(Map.of("", new Checked(program, facts)), Map.of(), true, true).guards("", program);
    }

    private void guards(String unit, Ast.Program program) {
        for (Ast.ModuleDecl module : program.modules()) for (Ast.Decl declaration : module.declarations()) {
            if (!(declaration instanceof Ast.ClassDecl actor) || actor.actorKind() == Ast.ActorKind.NONE) continue;
            try { guards(unit, (Object) Arrays.asList(actor.constructor(), actor.methods())); }
            catch (IllegalArgumentException unproved) {
                throw new IllegalArgumentException("ACTOR_STATE_GUARD: actor '" + actor.name()
                        + "' calls something inside handle_state that is not proven to finish at once without"
                        + " reaching the actor: " + unproved.getMessage(), unproved);
            }
        }
    }

    private void guards(String unit, Object node) {
        if (node instanceof Ast.BlockStmt block && block.stateGuard()) {
            scan(unit, block.body());
        } else if (node instanceof Ast.MatchValueArm arm && SealedActorState.guardOf(arm) != null) {
            scan(unit, arm.prefixStatements().subList(1, arm.prefixStatements().size()).stream()
                    .map(stmt -> stmt instanceof Ast.BlockStmt block && block.stateGuard() ? block.body() : stmt).toList());
            scan(unit, arm.value());
        } else {
            for (Object child : SealedActorState.children(node)) guards(unit, child);
        }
    }

    private static void verifyCallsUnderLoan(Map<String, IncrementalCompiler.CompiledUnit> units,
                                             Map<String, Map<String, String>> imports) {
        var proof = new SourceRequestEffectVerifier(units, imports, true);
        for (var unit : units.values()) {
            for (var call : unit.importedCallsUnderLoan()) {
                try {
                    Declaration target = proof.resolve(unit.unitId(), Parser.IMPORTS_NAMESPACE + "." + call.name(),
                            Ast.FunctionDecl.class, call.arity());
                    proof.function(target.unit(), (Ast.FunctionDecl) target.node());
                } catch (IllegalArgumentException unproved) {
                    throw refused(unit, new IllegalArgumentException(call.violation() + "; '" + call.name()
                                    + "' is not proven to return without waiting: " + unproved.getMessage(), unproved));
                }
            }
        }
    }

    /**
     * A file's own check finds a wait only in that file. This follows the calls into the other files: through an
     * imported module or class, or through a function here that calls a waiting import.
     */
    private static void verifyWaitingCalls(Map<String, IncrementalCompiler.CompiledUnit> units,
                                           Map<String, Map<String, String>> imports) {
        var names = new SourceRequestEffectVerifier(units, imports, true);
        var graphs = new java.util.LinkedHashMap<String, RuntimeParkingLoanGraph>();
        units.forEach((id, unit) -> { if (unit.waitingCalls() != null) graphs.put(id, unit.waitingCalls()); });
        var violations = RuntimeParkingLoanGraph.violations(graphs, names::declaration);
        for (var found : violations.entrySet())
            throw refused(units.get(found.getKey()), new IllegalArgumentException(
                    OwnershipDiagnosticCode.PREFIX + OwnershipDiagnosticCode.E_LOAN_SUSPEND + ": " + found.getValue()
                            + "; it reaches a wait in another file"));
    }

    private Object declaration(String unit, RuntimeParkingLoanGraph.Foreign name) {
        try {
            if (name.method() == null) return resolve(unit, name.symbol(), Ast.FunctionDecl.class, name.arity()).node();
            var klass = (Ast.ClassDecl) resolve(unit, name.symbol(), Ast.ClassDecl.class, -1).node();
            List<Ast.MethodDecl> methods = klass.methods().stream()
                    .filter(m -> m.name().equals(name.method()) && m.arity() == name.arity()).toList();
            return methods.size() == 1 ? methods.getFirst() : null;
        } catch (IllegalArgumentException unresolved) { return null; }
    }

    private static SourceUnitDiagnosticException refused(
            IncrementalCompiler.CompiledUnit unit, IllegalArgumentException reason) {
        List<Ast.ModuleDecl> modules = unit.program().modules();
        return new SourceUnitDiagnosticException(unit.unitId(),
                modules.size() == 1 ? modules.getFirst().name() : "", unit.namespace(), reason);
    }

    private void actor(String unit, Ast.ClassDecl klass) {
        for (Ast.FieldDecl field : klass.fields()) scan(unit, field.initializer());
        for (Ast.ProtectedStateField field : klass.sealedStateFields()) scan(unit, field.initializer());
        if (klass.constructor() != null) scan(unit, klass.constructor().body());
        for (Ast.MethodDecl method : klass.methods()) method(unit, method);
    }

    private void function(String unit, Ast.FunctionDecl function) {
        if (function.actorKind() != Ast.ActorKind.NONE || function.async() || function.suspends()
                || function.generator() || function.nonLexical() || !function.genericParameters().isEmpty())
            throw denied("non-synchronous or opaque helper " + function.name());
        if (visit(unit, function)) scan(unit, function.body());
    }

    private void method(String unit, Ast.MethodDecl method) {
        if (method.isAbstract() || method.async() || method.suspends() || !method.genericParameters().isEmpty())
            throw denied("non-synchronous or opaque method " + method.name());
        if (visit(unit, method)) scan(unit, method.body());
    }

    private void constructor(String unit, Ast.ClassDecl klass) {
        if (klass.actorKind() != Ast.ActorKind.NONE || klass.isAbstract() || !klass.parents().isEmpty()
                || !klass.genericParameters().isEmpty()) throw denied("unproved constructor " + klass.name());
        if (!visit(unit, klass)) return;
        for (Ast.FieldDecl field : klass.fields()) scan(unit, field.initializer());
        if (klass.constructor() != null) scan(unit, klass.constructor().body());
    }

    private void scan(String unit, Object node) {
        if (node == null) return;
        if (inStateGuard && node instanceof Ast.BlockStmt block && block.stateGuard()) throw denied("another handle_state");
        if (node instanceof Ast.RuntimeCallExpr guard
                && dev.oreslang.runtime.SealedScalarState.isGuard(guard.operation())
                && units.get(unit).requestEffects() != null && units.get(unit).requestEffects().site(guard) != null) {
            // Closed plans admit only checked captures. Guarded source calls
            // contribute their resolved target to this same traversal.
            checkCall(unit, guard);
            return;
        }
        if (provesNoWait && (node instanceof Ast.Stmt || node instanceof Ast.Expr)
                && (!NO_WAIT_NODES.contains(node.getClass()) && !overSequence(unit, node)
                        || node instanceof Ast.BlockStmt block && block.localStreamTerminal()
                        || node instanceof Ast.BinaryExpr binary && Set.of("<<", ">>").contains(binary.operator())))
            throw denied("unproved " + node.getClass().getSimpleName());
        if (node instanceof Ast.CallExpr call) checkCall(unit, call);
        if (node instanceof Ast.NewExpr created) checkCall(unit, created);
        if (node instanceof Ast.AwaitExpr || node instanceof Ast.TaskExpr || node instanceof Ast.ChannelOpExpr
                || node instanceof Ast.SelectExpr || node instanceof Ast.SelectStmt || node instanceof Ast.DynamicSelectExpr)
            throw denied("helper has independent concurrent work");
        if (node instanceof Ast.BinaryExpr binary && binary.operator().equals("pipe"))
            throw denied("helper has a pipeline effect");
        if (node instanceof Ast.RuntimeCallExpr operation && !Set.of("borrow", "take", "copy", "copy!!",
                "$binding_transfer", "$sort_keys", "$sort_key", "fail", "throw", "raise", "panic", "$sealed_state_read", "$sealed_state_write", "$caught_rethrow").contains(operation.operation()))
            throw denied("unproved runtime effect " + operation.operation());
        if (node instanceof java.util.Collection<?> values) {
            for (Object item : values) scan(unit, item);
        } else if (node instanceof java.lang.Record record && node.getClass().getEnclosingClass() == Ast.class) {
            for (var component : record.getClass().getRecordComponents()) {
                if (component.getType().isPrimitive() || component.getType().isEnum() || component.getType() == String.class) continue;
                try { scan(unit, component.getAccessor().invoke(record)); }
                catch (ReflectiveOperationException failure) { throw denied("unreadable source effect node"); }
            }
        }
    }

    private boolean overSequence(String unit, Object node) {
        var facts = units.get(unit).requestEffects();
        return node instanceof Ast.ForOfStmt loop && facts != null && facts.overSequence(loop);
    }

    private void checkCall(String unit, Ast.Expr call) {
        var compiled = units.get(unit);
        var facts = compiled.requestEffects();
        if (facts == null || !facts.belongsTo(compiled.program())) throw denied("missing checked call metadata for " + unit);
        var fact = facts.site(call);
        if (fact == null || fact.kind() == TypeChecker.RequestCallKind.UNKNOWN)
            throw denied(fact == null ? "missing checked effect for " + call : fact.detail());
        switch (fact.kind()) {
            case SAFE -> {
                if (inStateGuard && fact.detail().equals(TypeChecker.REPLY_EFFECT)) throw denied("it answers a message");
            }
            case NO_WAIT -> {
                if (!provesNoWait || inStateGuard) throw denied("unproved member " + fact.detail());
            }
            case FUNCTION -> {
                Declaration resolved = resolve(unit, fact.symbol(), Ast.FunctionDecl.class, fact.arity());
                function(resolved.unit(), (Ast.FunctionDecl) resolved.node());
            }
            case CONSTRUCTOR -> {
                Declaration resolved = resolve(unit, fact.symbol(), Ast.ClassDecl.class, -1);
                constructor(resolved.unit(), (Ast.ClassDecl) resolved.node());
            }
            case METHOD -> {
                Declaration resolved = resolve(unit, fact.symbol(), Ast.ClassDecl.class, -1);
                Ast.ClassDecl klass = (Ast.ClassDecl) resolved.node();
                if (inStateGuard && klass.actorKind() != Ast.ActorKind.NONE)
                    throw denied("method " + klass.name() + "." + fact.detail() + " of an actor");
                // Conservatively deny a possible overriding class anywhere in this closed graph.
                for (var other : units.values()) for (Ast.ModuleDecl module : other.program().modules())
                    for (Ast.Decl declaration : module.declarations()) if (declaration instanceof Ast.ClassDecl candidate
                            && candidate.parents().stream().anyMatch(parent -> parent.name().equals(klass.name())
                                    || parent.name().endsWith("." + klass.name())))
                        throw denied("unproved virtual method family " + klass.name());
                List<Ast.MethodDecl> methods = klass.methods().stream().filter(m -> m.name().equals(fact.detail())
                        && m.arity() == fact.arity()).toList();
                if (methods.size() != 1) throw denied("unknown method " + fact.symbol() + "." + fact.detail());
                method(resolved.unit(), methods.getFirst());
            }
            default -> throw denied("unproved call effect");
        }
    }

    private Declaration resolve(String source, String symbol, Class<? extends Ast.Decl> kind, int arity) {
        int dot = symbol.lastIndexOf('.');
        String namespace = dot < 0 ? null : symbol.substring(0, dot);
        String name = dot < 0 ? symbol : symbol.substring(dot + 1);
        Ast.Program program = units.get(source).program();
        ArrayList<Declaration> matches = new ArrayList<>();
        collect(source, namespace, name, kind, arity, false, matches);
        for (Ast.ImportDecl edge : program.imports()) {
            if (ImportRules.isJavaPath(edge.path())) continue;
            String targetUnit = ImportGraph.resolveImportUnitId(source, edge, units.keySet(), imports);
            if (targetUnit == null) continue;
            if (namespace != null && edge.kind() == Ast.ImportKind.MODULE) {
                for (String imported : edge.names()) if (namespace.equals(ImportRules.localName(edge, imported)))
                    collect(targetUnit, imported, name, kind, arity, true, matches);
            } else if (namespace != null && edge.wildcard() && namespace.equals(edge.namespace())) {
                collect(targetUnit, Parser.ROOT_MODULE, name, kind, arity, true, matches);
            } else if (namespace == null && kind == Ast.ClassDecl.class && edge.kind().isClass()) {
                for (String imported : edge.names()) if (name.equals(ImportRules.localName(edge, imported)))
                    collect(targetUnit, null, imported, kind, arity, true, matches);
            } else if (namespace != null && namespace.equals(Parser.IMPORTS_NAMESPACE)
                    && edge.kind() == Ast.ImportKind.FUNCTION && kind == Ast.FunctionDecl.class) {
                for (String imported : edge.names()) if (name.equals(ImportRules.localName(edge, imported)))
                    collect(targetUnit, null, imported, kind, arity, true, matches);
            }
        }
        if (matches.size() != 1) throw denied("unresolved or ambiguous effect target " + symbol + " from " + source);
        return matches.getFirst();
    }

    private void collect(String unit, String namespace, String name, Class<? extends Ast.Decl> kind,
                         int arity, boolean external, List<Declaration> matches) {
        for (Ast.ModuleDecl module : units.get(unit).program().modules()) {
            if (namespace != null && !namespace.equals(module.name())) continue;
            for (Ast.Decl declaration : module.declarations()) {
                if (!kind.isInstance(declaration)) continue;
                if (declaration instanceof Ast.FunctionDecl fn && fn.name().equals(name) && fn.parameters().size() == arity
                        && (!external || fn.visibility() == Ast.Visibility.PUBLIC)) matches.add(new Declaration(unit, fn));
                else if (declaration instanceof Ast.ClassDecl klass && klass.name().equals(name)
                        && (!external || klass.visibility() == Ast.Visibility.PUBLIC)) matches.add(new Declaration(unit, klass));
            }
        }
    }

    private static IllegalArgumentException denied(String message) { return new IllegalArgumentException(message); }
}
