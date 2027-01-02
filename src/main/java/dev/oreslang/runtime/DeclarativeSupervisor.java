package dev.oreslang.runtime;

import dev.oreslang.parser.Lexer;
import dev.oreslang.ast.Ast;
import dev.oreslang.ast.Ast.SupervisorDecl;
import dev.oreslang.parser.SupervisorParser;
import dev.oreslang.parser.Parser;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Compiler and host linker for a closed tree of declarative supervisors. No arbitrary
 * hook evaluation. The embedding host controls both the available linked
 * actors and the isolation policy. Parsing never starts or publishes a child.
 */
public final class DeclarativeSupervisor {
    private DeclarativeSupervisor() { }

    /** Trusted host observation of a linked code unit. Never exposed to DATA. */
    public interface Owner {
        java.util.Optional<Tree> supervision();
    }

    public record Tree(ActorRuntime.ActorRef<Object> root, SupervisorStrategy.Children children,
                       Ast.ShutdownPolicy policy) {
        public Tree {
            if (policy != null) root.shutdownPolicy(policy);
        }
        public Tree(ActorRuntime.ActorRef<Object> root, SupervisorStrategy.Children children) {
            this(root, children, null);
        }
        /** Host only. Timeout leaves the tree sealed and never reports physical retirement. */
        public void shutdown(Duration limit) throws InterruptedException, java.util.concurrent.TimeoutException {
            if (policy != null && limit.compareTo(Duration.ofMillis(policy.timeoutMs())) > 0)
                limit = Duration.ofMillis(policy.timeoutMs());
            root.shutdownTree(limit, policy == null || policy.reverse(), policy == null || policy.drain());
        }
    }

    /** Immutable source plan. Compilation needs no actor handles or runtime. */
    public static final class Program {
        private final Map<String, SupervisorDecl> declarations;
        private final String root;

        private Program(LinkedHashMap<String, SupervisorDecl> declarations) {
            this.declarations = Map.copyOf(declarations);
            Set<String> roots = new HashSet<>(declarations.keySet());
            for (var d : declarations.values()) {
                for (var c : d.children()) {
                    if (c.supervisor() && !roots.remove(c.name())) {
                        throw new IllegalArgumentException("missing or multiply owned supervisor " + c.name());
                    }
                    if (!c.supervisor() && declarations.containsKey(c.name())) {
                        throw new IllegalArgumentException("supervisor used as actor " + c.name());
                    }
                }
            }
            if (roots.size() != 1) throw new IllegalArgumentException("expected one supervisor root");
            root = roots.iterator().next();
            for (var declaration : declarations.values())
                if (declaration.shutdown() != null && !declaration.name().equals(root))
                    throw new IllegalArgumentException("shutdown policy belongs to the supervisor root");
            if (count(root, 1) != declarations.size()) throw new IllegalArgumentException("disconnected cycle");
        }

        private int count(String name, int depth) {
            if (depth > 32) throw new IllegalArgumentException("supervisor depth exceeds 32");
            int total = 1;
            for (var child : declarations.get(name).children()) {
                if (child.supervisor()) total += count(child.name(), depth + 1);
            }
            return total;
        }

        public String rootName() { return root; }
        public Ast.ShutdownPolicy shutdownPolicy() { return declarations.get(root).shutdown(); }

        public Set<String> requiredActors() {
            var names = new HashSet<String>();
            for (var declaration : declarations.values()) {
                for (var child : declaration.children()) {
                    if (!child.supervisor()) names.add(child.name());
                }
            }
            return Set.copyOf(names);
        }

        public Set<String> supervisorNames() { return declarations.keySet(); }

        /** Host bounds override source policy. With zero host bounds each
         * director chooses its own source policy or immediate recovery. */
        public SupervisorStrategy.SupervisorFactory<Object> link(
                Map<String, ActorRuntime.ActorCodeExecutor> allowed, IsolatePolicy isolation,
                SupervisorStrategy.Children children, Duration base, Duration cap) {
            if (base.isNegative() || cap.compareTo(base) < 0 || cap.compareTo(Duration.ofDays(1)) > 0) {
                throw new IllegalArgumentException("expected 0 <= base <= cap <= 1 day");
            }
            return bind(root, Map.copyOf(allowed), isolation, children, System::nanoTime,
                    base.toNanos(), cap.toNanos());
        }

        private SupervisorStrategy.SupervisorFactory<Object> bind(
                String name, Map<String, ActorRuntime.ActorCodeExecutor> allowed, IsolatePolicy isolation,
                SupervisorStrategy.Children children, LongSupplier clock, long base, long cap) {
            var d = declarations.get(name);
            var specs = new ArrayList<SupervisorStrategy.ChildSpec<?>>();
            for (var c : d.children()) {
                if (c.supervisor()) {
                    var nested = bind(c.name(), allowed, isolation, new SupervisorStrategy.Children(), clock, base, cap);
                    specs.add(new SupervisorStrategy.ChildSpec<>(c.name(), ActorRuntime.ActorKind.SHARED,
                            isolation, SupervisorStrategy.Restart.valueOf(c.restart().name()), nested));
                } else {
                    var executor = allowed.get(c.name());
                    if (executor == null) throw new IllegalArgumentException("unavailable child " + c.name());
                    specs.add(SupervisorStrategy.ChildSpec.positional(c.name(), ActorRuntime.ActorKind.SHARED,
                            isolation, SupervisorStrategy.Restart.valueOf(c.restart().name()), executor, c.name(), c.arguments()));
                }
            }
            int jitter = 0;
            if (d.backoff() != null && base == 0 && cap == 0) {
                base = Duration.ofMillis(d.backoff().initialMs()).toNanos();
                cap = Duration.ofMillis(d.backoff().maxMs()).toNanos();
                jitter = d.backoff().jitterPct();
            }
            return SupervisorStrategy.declarative(SupervisorStrategy.Mode.valueOf(d.mode().name()), d.limit(), Duration.ofMillis(d.millis()),
                    specs, clock, children, new SupervisorStrategy.Recovery(SupervisorStrategy.Decision.valueOf(d.failure().name()),
                            SupervisorStrategy.Decision.valueOf(d.quota().name()), base, cap, jitter));
        }
    }

    /** Check the complete tree after collecting all declarations, including forward references. */
    public static java.util.Optional<Program> checkedTree(Ast.Program unit) {
        var declarations = new LinkedHashMap<String, SupervisorDecl>();
        for (var module : unit.modules()) {
            for (var decl : module.declarations()) {
                if (!(decl instanceof SupervisorDecl supervisor)) continue;
                if (!module.name().equals(Parser.ROOT_MODULE) || !unit.imports().isEmpty())
                    throw new IllegalArgumentException("supervisors require a local source unit");
                if (declarations.putIfAbsent(supervisor.name(), supervisor) != null)
                    throw new IllegalArgumentException("duplicate supervisor " + supervisor.name());
            }
        }
        if (declarations.isEmpty()) return java.util.Optional.empty();
        var program = new Program(declarations);
        var actors = new LinkedHashMap<String, Ast.ClassDecl>();
        for (var module : unit.modules()) {
            if (!module.name().equals(Parser.ROOT_MODULE)) continue;
            for (var decl : module.declarations()) {
                if (decl instanceof Ast.ClassDecl type) {
                    if (declarations.containsKey(type.name())) throw new IllegalArgumentException("duplicate supervisor type " + type.name());
                    actors.put(type.name(), type);
                }
            }
        }
        for (var supervisor : declarations.values()) {
            for (var child : supervisor.children()) {
                if (child.supervisor()) continue;
                var type = actors.get(child.name());
                if (type == null || type.actorKind() != Ast.ActorKind.SHARED || type.isAbstract()
                        || !type.genericParameters().isEmpty() || type.constructor() != null
                        || !type.actorMessageContract().initInts().isEmpty()
                        || type.methods().stream().noneMatch(m -> m.name().equals("receive")))
                    throw new IllegalArgumentException("expected a concrete local shared actor " + child.name());
                var params = ActorStartupProfile.requireArity(type, child.arguments().size(), ignored -> false);
                for (int index = 0; index < params.size(); index++) {
                    var param = params.get(index);
                    if (!SealedOwnedState.scalar(param.type())
                            || !SealedOwnedState.scalarValue(param.type(), child.arguments().get(index)))
                        throw new IllegalArgumentException("wrong supervisor startup argument " + (index + 1) + " for " + child.name());
                }
            }
        }
        return java.util.Optional.of(program);
    }

    public static Program compile(String source) {
        if (source.isEmpty() || source.length() > 65536) throw new IllegalArgumentException("expected 1..65536 source units");
        var parser = new SupervisorParser(new Lexer(source).scan(), 0);
        var declarations = new LinkedHashMap<String, SupervisorDecl>();
        while (!parser.atEnd()) {
            var d = parser.declaration();
            if (d.children().stream().anyMatch(child -> !child.arguments().isEmpty()))
                throw new IllegalArgumentException("startup arguments require checked local actors");
            if (declarations.putIfAbsent(d.name(), d) != null) {
                throw new IllegalArgumentException("duplicate supervisor " + d.name());
            }
        }
        return new Program(declarations);
    }

    public static SupervisorStrategy.SupervisorFactory<Object> link(
            String source, Map<String, ActorRuntime.ActorCodeExecutor> allowed,
            IsolatePolicy isolation, SupervisorStrategy.Children children) {
        return compile(source).link(allowed, isolation, children, Duration.ZERO, Duration.ZERO);
    }

    static SupervisorStrategy.SupervisorFactory<Object> link(
            String source, Map<String, ActorRuntime.ActorCodeExecutor> allowed,
            IsolatePolicy isolation, SupervisorStrategy.Children children, LongSupplier clock) {
        var program = compile(source);
        return program.bind(program.root, Map.copyOf(allowed), isolation, children, clock, 0, 0);
    }

}
