package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import dev.oreslang.imports.ImportRules;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Closed compiler-fusion profile for a local std.stream or reliable std.rx line plan. Descriptors
 * have no guest effects until their one terminal operation. A two-binding
 * plan and its immediately awaited sink become one source-task loop, using
 * the ordinary checked stdio operations and normal callback ownership checks.
 * First-class streams, arbitrary captures, observation of intermediate plans
 * and retention across another operation remain outside this profile.
 */
final class FunctionalLocalStreamLowering {
    private static final String LIBRARY = "atto.std/stream";
    private static final String RX_LIBRARY = "atto.std/rx";
    private static final int MAX_STAGES = 128;
    private static final int MAX_WALK = 100_000;

    private FunctionalLocalStreamLowering() { }

    private record Stage(String operation, Ast.LambdaExpr callback, Ast.Expr result, boolean consumes) { }

    static Ast.Program lower(Ast.Program program) {
        List<Ast.ImportDecl> streamImports = program.imports().stream()
                .filter(i -> Set.of(LIBRARY, LIBRARY + ".atto", RX_LIBRARY, RX_LIBRARY + ".atto").contains(i.path())).toList();
        if (streamImports.isEmpty()) return program;
        if (streamImports.size() != 1) throw unsupported("one explicit stream namespace import required");
        Ast.ImportDecl imported = streamImports.getFirst();
        boolean rx = imported.path().equals(RX_LIBRARY) || imported.path().equals(RX_LIBRARY + ".atto");
        String namespace = rx ? "rx" : "stream";
        if (imported.kind() != Ast.ImportKind.MODULE || imported.wildcard()
                || !imported.names().equals(List.of(namespace)) || ImportRules.isReexport(imported)) {
            throw unsupported("std." + namespace + " requires a named namespace import");
        }
        String alias = ImportRules.localName(imported, namespace);
        Set<String> aliases = new HashSet<>();
        for (Ast.ImportDecl other : program.imports()) {
            for (String binding : ImportRules.exposedBindings(other)) {
                if (!aliases.add(binding)) throw unsupported("duplicate import binding " + binding);
            }
        }
        if (aliases.contains("stdio") || alias.equals("stdio")) {
            throw unsupported("local stream source requires the canonical stdio endpoint");
        }

        List<Ast.ModuleDecl> modules = new ArrayList<>();
        int plans = 0;
        for (Ast.ModuleDecl module : program.modules()) {
            List<Ast.Decl> declarations = new ArrayList<>();
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.FunctionDecl fn) {
                    Ast.FunctionDecl lowered = lowerFunction(fn, alias, aliases, rx);
                    if (lowered != fn) plans++;
                    declarations.add(lowered);
                } else declarations.add(declaration);
            }
            modules.add(new Ast.ModuleDecl(module.name(), module.annotations(), module.contracts(),
                    declarations, module.visibility()));
        }
        if (plans == 0) {
            // Without a stdio line source there is nothing to fuse, and the import
            // names the shared library module. `write_lines` exists only here.
            if (!rx && !usesLinePlan(program, alias)) return program;
            throw unsupported("std." + namespace + " has no admitted local terminal plan");
        }
        List<Ast.ImportDecl> retained = program.imports().stream().filter(i -> i != imported).toList();
        Ast.Program lowered = new Ast.Program(program.namespace(), retained, modules, program.exports(), program.constants());
        // The import is discharged only when ALL uses of its capability have
        // been checked by the fusion pass; no fabricated runtime namespace.
        walk(lowered, node -> {
            if (node instanceof Ast.NameExpr name && name.name().equals(alias)
                    || node instanceof Ast.Param param && param.name().equals(alias)
                    || node instanceof Ast.BindingStmt binding && binding.name().equals(alias)
                    || node instanceof Ast.FunctionDecl fn && fn.name().equals(alias)
                    || node instanceof Ast.ClassDecl cls && cls.name().equals(alias)
                    || node instanceof Ast.ModuleDecl module && module.name().equals(alias)
                    || node instanceof Ast.ExportDecl export && export.name().equals(alias)
                    || node instanceof Ast.TypeRef type
                        && (type.name().equals(alias) || type.name().startsWith(alias + "."))) {
                throw unsupported("stream namespace escapes the fused local plan or is shadowed");
            }
            if (node instanceof Ast.CallExpr call && stdinSource(call))
                throw unsupported("stdio.in.stream requires the admitted local terminal plan");
        });
        return lowered;
    }

    private static Ast.FunctionDecl lowerFunction(Ast.FunctionDecl fn, String alias,
            Set<String> namespaces, boolean rx) {
        List<Ast.Stmt> body = fn.body();
        int sourceIndex = -1;
        for (int i = 0; i < body.size(); i++) {
            if (body.get(i) instanceof Ast.BindingStmt source
                    && (rx ? rxSource(source.initializer(), alias) : stdinSource(source.initializer()))) {
                if (sourceIndex != -1) throw unsupported("one local stream source per callable");
                sourceIndex = i;
            }
        }
        if (sourceIndex == -1) return fn;
        if (!fn.suspends() || fn.async() || fn.generator() || fn.actorKind() != Ast.ActorKind.NONE
                || fn.structural() || fn.nonLexical() || !fn.genericParameters().isEmpty()) {
            throw unsupported("terminal requires an ordinary suspending callable");
        }
        if (sourceIndex + 2 >= body.size()
                || !(body.get(sourceIndex) instanceof Ast.BindingStmt source)
                || !ordinaryLocal(source)
                || !(body.get(sourceIndex + 1) instanceof Ast.BindingStmt plan)
                || !ordinaryLocal(plan)
                || source.name().equals(plan.name())
                || !(rx ? rxTerminal(body.get(sourceIndex + 2), plan.name())
                        : terminal(body.get(sourceIndex + 2), alias, plan.name()))) {
            throw unsupported("expected local input, local composed plan, then its immediate awaited write_lines");
        }
        if (Set.of("stdio", alias).contains(source.name()) || Set.of("stdio", alias).contains(plan.name())) {
            throw unsupported("plan cannot shadow its namespace or source");
        }
        for (Ast.Param param : fn.parameters()) {
            if (Set.of("stdio", alias, source.name(), plan.name()).contains(param.name()))
                throw unsupported("stream plan shadows a callable parameter");
        }
        Set<String> planNames = Set.of(source.name(), plan.name());
        List<Ast.Stmt> outside = new ArrayList<>(body.subList(0, sourceIndex));
        outside.addAll(body.subList(sourceIndex + 3, body.size()));
        walk(outside, node -> {
            if (node instanceof Ast.NameExpr name && planNames.contains(name.name())
                    || node instanceof Ast.BindingStmt binding
                        && (planNames.contains(binding.name()) || binding.name().equals("stdio"))) {
                throw unsupported("local stream plan cannot escape, be rebound, or share a shadowed stdin");
            }
        });

        Set<String> stableCaptures = new HashSet<>();
        for (Ast.Param param : fn.parameters()) {
            if (!param.mutable() && !param.consuming() && !param.structural()
                    && !param.type().isBorrow()
                    && (param.type().arguments().isEmpty()
                        && Set.of("int", "bool", "String", "string").contains(param.type().name())
                        || Set.of("ActorRef", "Channel").contains(param.type().name())
                        && param.type().arguments().size() == 1)) {
                stableCaptures.add(param.name());
            }
        }

        List<Stage> stages = new ArrayList<>();
        Ast.Expr upstream = plan.initializer();
        while (upstream instanceof Ast.CallExpr stage && stage.callee() instanceof Ast.MemberExpr member) {
            if (stages.size() >= MAX_STAGES || stage.typeArgumentsPresent())
                throw unsupported("bounded stage count and no type arguments required");
            if (rx) {
                String operation = member.member();
                boolean async = operation.equals("concat_map_async");
                if (!Set.of("map", "filter", "concat_map_async").contains(operation)
                        || stage.origin() != Ast.CallOrigin.DIRECT || stage.arguments().size() != (async ? 2 : 1)
                        || !(stage.arguments().getFirst() instanceof Ast.LambdaExpr callback)
                        || async && !namedLiteral(stage.arguments().get(1), "max_in_flight", 1L))
                    throw unsupported("Rx requires one callback and concat_map_async max_in_flight: 1");
                stages.addFirst(checkStage(async ? "map_async" : operation, callback, stableCaptures, namespaces));
                upstream = member.receiver();
            } else {
                if (stage.origin() != Ast.CallOrigin.VALUE_PIPE_ARGUMENT
                        || !member.receiver().equals(new Ast.NameExpr(alias)) || stage.arguments().size() != 2
                        || !(stage.arguments().get(1) instanceof Ast.LambdaExpr callback)) {
                    throw unsupported("each bounded stage requires one literal callback and no type arguments");
                }
                stages.addFirst(checkStage(member.member(), callback, stableCaptures, namespaces));
                upstream = stage.arguments().getFirst();
            }
        }
        if (stages.isEmpty() || !upstream.equals(new Ast.NameExpr(source.name()))) {
            throw unsupported("stream stages must consume the one local upstream plan");
        }

        List<Ast.Stmt> rewritten = new ArrayList<>(body.subList(0, sourceIndex));
        // Compiler-only block flag is the runtime authority to acquire and
        // retire the stdin stream lease around the entire source-task loop.
        if (rx) {
            // The reliable cold terminal acquires the same exclusive one-credit
            // subscription as Flow. Each callback completes before the next
            // credit; output uses checked raw stdout and an awaited flush barrier.
            String subscription = "$local_rx_subscription_" + sourceIndex;
            rewritten.add(new Ast.BlockStmt(List.of(
                    local(subscription, new Ast.RuntimeCallExpr(LocalStdinFlowLowering.SUBSCRIBE,
                            List.of(new Ast.LiteralExpr(rxMaxBytes(source.initializer()))))),
                    new Ast.LoopStmt(terminalLoop(stages, sourceIndex, subscription)),
                    new Ast.ExprStmt(new Ast.AwaitExpr(invoke(new Ast.NameExpr(subscription), "close"), false)),
                    new Ast.ExprStmt(new Ast.AwaitExpr(new Ast.CallExpr(
                            new Ast.MemberExpr(new Ast.NameExpr("stdio"), "flush_async_logs"), List.of()), false))
            ), false));
        } else {
            rewritten.add(new Ast.BlockStmt(List.of(new Ast.LoopStmt(terminalLoop(stages, sourceIndex, null))), true));
        }
        rewritten.addAll(body.subList(sourceIndex + 3, body.size()));
        return new Ast.FunctionDecl(fn.name(), fn.kind(), fn.visibility(), fn.async(), fn.suspends(),
                fn.generator(), fn.structural(), fn.nonLexical(), fn.trapped(), fn.actorKind(),
                fn.genericParameters(), fn.parameters(), fn.returnType(), fn.annotations(), rewritten,
                fn.genericSpecs(), fn.effects(), fn.namedLifetimes());
    }

    private static boolean ordinaryLocal(Ast.BindingStmt binding) {
        return binding.kind() == Ast.BindingKind.VAL && binding.declaredType() == null
                && binding.inferredTypeName() == null;
    }

    private static Ast.Expr endpoint(String name) {
        return new Ast.MemberExpr(new Ast.NameExpr("stdio"), name);
    }

    private static boolean usesLinePlan(Ast.Program program, String alias) {
        boolean[] found = {false};
        walk(program, node -> {
            if (node instanceof Ast.CallExpr call && (stdinSource(call)
                    || call.callee().equals(new Ast.MemberExpr(new Ast.NameExpr(alias), "write_lines"))))
                found[0] = true;
        });
        return found[0];
    }

    private static boolean stdinSource(Ast.Expr expression) {
        return expression instanceof Ast.CallExpr call
                && call.origin() == Ast.CallOrigin.DIRECT && !call.typeArgumentsPresent()
                && call.arguments().isEmpty()
                && call.callee().equals(new Ast.MemberExpr(endpoint("in"), "stream"));
    }

    private static boolean terminal(Ast.Stmt statement, String alias, String plan) {
        return statement instanceof Ast.ExprStmt expr && expr.expression() instanceof Ast.AwaitExpr await
                && !await.coreAdapter() && await.expression() instanceof Ast.CallExpr call
                && call.origin() == Ast.CallOrigin.DIRECT && !call.typeArgumentsPresent()
                && call.callee().equals(new Ast.MemberExpr(new Ast.NameExpr(alias), "write_lines"))
                && call.arguments().equals(List.of(new Ast.NameExpr(plan), endpoint("out")));
    }

    private static boolean rxSource(Ast.Expr expression, String alias) {
        return expression instanceof Ast.CallExpr call && !call.typeArgumentsPresent()
                && call.origin() == Ast.CallOrigin.DIRECT
                && call.callee().equals(new Ast.MemberExpr(new Ast.MemberExpr(new Ast.NameExpr(alias), "Observable"), "from_ch"));
    }

    private static boolean namedLiteral(Ast.Expr expression, String name, Object value) {
        return expression instanceof Ast.NamedArgExpr named && !named.pun() && named.name().equals(name)
                && named.value() instanceof Ast.LiteralExpr literal && value.equals(literal.value());
    }

    private static long rxMaxBytes(Ast.Expr expression) {
        var call = (Ast.CallExpr) expression;
        if (call.arguments().size() != 4 || !call.arguments().getFirst().equals(endpoint("in")))
            throw unsupported("Rx requires the canonical stdin endpoint and bounded reliable strategy");
        Long maxBytes = null;
        boolean reliable = false, capacity = false;
        for (Ast.Expr argument : call.arguments().subList(1, 4)) {
            if (!(argument instanceof Ast.NamedArgExpr named) || named.pun()
                    || !(named.value() instanceof Ast.LiteralExpr literal))
                throw unsupported("Rx bounds and strategy require explicit literals");
            if (named.name().equals("strategy") && !reliable
                    && literal.value() instanceof dev.oreslang.runtime.OresSymbol symbol
                    && symbol.kind() == dev.oreslang.runtime.OresSymbol.Kind.PROCESS
                    && symbol.name().equals("reliable")) reliable = true;
            else if (named.name().equals("capacity") && !capacity && Long.valueOf(1).equals(literal.value())) capacity = true;
            else if (named.name().equals("max_bytes") && maxBytes == null && literal.value() instanceof Long bytes) maxBytes = bytes;
            else throw unsupported("Rx supports one-credit reliable bounded input");
        }
        if (!reliable || !capacity || maxBytes == null || maxBytes < 1 || maxBytes > 65536)
            throw unsupported("Rx max_bytes must be in 1..65536");
        return maxBytes;
    }

    private static boolean rxTerminal(Ast.Stmt statement, String plan) {
        if (!(statement instanceof Ast.ExprStmt expr) || !(expr.expression() instanceof Ast.AwaitExpr await)
                || await.coreAdapter() || !(await.expression() instanceof Ast.CallExpr call)
                || call.origin() != Ast.CallOrigin.DIRECT || call.typeArgumentsPresent()
                || !call.callee().equals(new Ast.MemberExpr(new Ast.NameExpr(plan), "write_to"))
                || call.arguments().size() != 3 || !call.arguments().getFirst().equals(endpoint("out"))) return false;
        return call.arguments().subList(1, 3).stream().anyMatch(arg -> namedLiteral(arg, "demand", 1L))
                && call.arguments().subList(1, 3).stream().anyMatch(arg -> namedLiteral(arg, "flush_on_complete", true));
    }

    private static Stage checkStage(String operation, Ast.LambdaExpr argument, Set<String> captures,
            Set<String> namespaces) {
        Ast.LambdaExpr lambda = Parser.suspendingWorkerAsWritten(argument);
        if (!Set.of("map", "filter", "map_async").contains(operation) || lambda.nonLexical()
                || lambda.parameters().size() != 1 || lambda.declaredReturnType() != null
                || lambda.parameters().getFirst().mutable() || lambda.parameters().getFirst().structural()
                || lambda.parameters().getFirst().consuming()
                || !lambda.parameters().getFirst().type().equals(Ast.TypeRef.inferred())) {
            throw unsupported("stage requires a single inferred readonly callback input");
        }
        Ast.Expr result = lambda.expressionBody();
        if (result == null && lambda.blockBody().size() == 1
                && lambda.blockBody().getFirst() instanceof Ast.ReturnStmt returned) result = returned.value();
        if (result == null) throw unsupported("stage callback must return one expression");
        boolean async = operation.equals("map_async");
        if (async != lambda.suspends() || async != (result instanceof Ast.AwaitExpr)) {
            throw unsupported("map_async requires an explicit susp callback returning one awaited value");
        }
        String parameter = lambda.parameters().getFirst().name();
        if (namespaces.contains(parameter) || parameter.equals("stdio"))
            throw unsupported("callback parameter cannot shadow a provider namespace");
        int moves = callbackExpression(result, parameter, captures, namespaces, operation, true, 0);
        if (moves > 1 || operation.equals("filter") && moves != 0 || async && moves != 1) {
            throw unsupported("filter retains its owner; a suspended map must transfer its input once");
        }
        // Synchronous stages use an expression-bodied lambda to leverage the
        // existing typed callback checker. No statement effects are erased.
        Ast.LambdaExpr callback = new Ast.LambdaExpr(lambda.parameters(), result, null, false);
        return new Stage(operation, callback, result, moves == 1);
    }

    /**
     * Source before typechecking: enumerate the bounded callback shape and
     * check that captures are stable declared scalar or synchronized handle parameters.
     * The normal checker independently validates every actual call and loan.
     */
    private static int callbackExpression(Ast.Expr expression, String param, Set<String> captures,
            Set<String> namespaces, String operation, boolean root, int depth) {
        if (depth > 128) throw unsupported("callback expression nesting exceeds bound");
        if (expression instanceof Ast.LiteralExpr) return 0;
        if (expression instanceof Ast.NameExpr name) {
            if (!name.name().equals(param) && !captures.contains(name.name()))
                throw unsupported("callback capture is not a stable declared scalar, ActorRef or Channel: " + name.name());
            return 0;
        }
        if (expression instanceof Ast.MemberExpr member) {
            return callbackExpression(member.receiver(), param, captures, namespaces, operation, false, depth + 1);
        }
        if (expression instanceof Ast.BinaryExpr binary) {
            return callbackExpression(binary.left(), param, captures, namespaces, operation, false, depth + 1)
                    + callbackExpression(binary.right(), param, captures, namespaces, operation, false, depth + 1);
        }
        if (expression instanceof Ast.UnaryExpr unary) {
            return callbackExpression(unary.operand(), param, captures, namespaces, operation, false, depth + 1);
        }
        if (expression instanceof Ast.RuntimeCallExpr transfer && transfer.operation().equals("take")
                && transfer.arguments().equals(List.of(new Ast.NameExpr(param)))) {
            return 1;
        }
        if (expression instanceof Ast.AwaitExpr awaited && root && operation.equals("map_async")
                && !awaited.coreAdapter() && awaited.expression() instanceof Ast.CallExpr) {
            return callbackExpression(awaited.expression(), param, captures, namespaces, operation, false, depth + 1);
        }
        if (expression instanceof Ast.CallExpr call && call.origin() == Ast.CallOrigin.DIRECT) {
            if (!(call.callee() instanceof Ast.MemberExpr target
                    && target.receiver() instanceof Ast.NameExpr ns && namespaces.contains(ns.name()))) {
                throw unsupported("callback calls must name a declared imported module function");
            }
            int moves = 0;
            for (Ast.Expr argument : call.arguments())
                moves += callbackExpression(argument, param, captures, namespaces, operation, false, depth + 1);
            return moves;
        }
        throw unsupported("callback expression is outside the closed pipeline effect profile");
    }

    private static List<Ast.Stmt> terminalLoop(List<Stage> stages, int index, String subscription) {
        String prefix = "$local_stream_" + index + "_";
        Ast.TypeRef string = Ast.TypeRef.simple("String");
        Ast.TypeRef option = new Ast.TypeRef("Option", List.of(string), false);
        Ast.TypeRef checked = new Ast.TypeRef("Result", List.of(option, Ast.TypeRef.simple("IoError")), false);
        String lineResult = prefix + "read";
        String next = prefix + "next";
        String current = prefix + "0";
        List<Ast.Stmt> body = new ArrayList<>();
        Ast.Expr pull;
        if (subscription != null) {
            String credit = prefix + "credit";
            body.add(local(credit, new Ast.CallExpr(new Ast.MemberExpr(new Ast.NameExpr(subscription), "request"),
                    List.of(new Ast.LiteralExpr(1L)))));
            body.add(local(prefix + "granted", invoke(take(credit), "unwrap")));
            pull = new Ast.AwaitExpr(invoke(new Ast.NameExpr(subscription), "next"), false);
        } else {
            pull = new Ast.ChannelOpExpr(Ast.ChannelOperation.READ, Ast.WaitMode.BLOCKING,
                    endpoint("in"), null, false, List.of());
        }
        body.add(new Ast.BindingStmt(Ast.BindingKind.VAL, checked, lineResult, pull));
        // Result.unwrap raises an ordinary guest failure carrying the original
        // error payload. It never treats Err or an empty String as EOF.
        body.add(local(next, invoke(take(lineResult), "unwrap")));
        body.add(branch(invoke(new Ast.NameExpr(next), "is_none"), new Ast.BreakStmt()));
        body.add(local(current, invoke(take(next), "unwrap")));
        int n = 0;
        for (Stage stage : stages) {
            if (stage.operation().equals("filter")) {
                Ast.CallExpr predicate = callback(stage.callback(), current, Ast.CallOrigin.STREAM_FILTER_CALLBACK);
                body.add(branch(new Ast.UnaryExpr("!", predicate), new Ast.ContinueStmt()));
                continue;
            }
            String destination = prefix + (++n);
            Ast.Expr mapped;
            if (stage.operation().equals("map_async")) {
                mapped = substitute(stage.result(), stage.callback().parameters().getFirst().name(), current);
            } else {
                mapped = callback(stage.callback(), current, stage.consumes()
                        ? Ast.CallOrigin.STREAM_MOVE_MAP_CALLBACK : Ast.CallOrigin.STREAM_COPY_MAP_CALLBACK);
            }
            body.add(local(destination, mapped));
            current = destination;
        }
        body.add(new Ast.BindingStmt(Ast.BindingKind.VAL, string, prefix + "line", new Ast.NameExpr(current)));
        body.add(new Ast.ExprStmt(new Ast.CallExpr(
                new Ast.MemberExpr(endpoint("out"), subscription == null ? "write_line" : "write"),
                List.of(new Ast.NameExpr(prefix + "line")))));
        return List.copyOf(body);
    }

    private static Ast.BindingStmt local(String name, Ast.Expr initializer) {
        return new Ast.BindingStmt(Ast.BindingKind.VAL, null, name, initializer);
    }

    private static Ast.Expr take(String name) {
        return new Ast.RuntimeCallExpr("take", List.of(new Ast.NameExpr(name)));
    }

    private static Ast.CallExpr invoke(Ast.Expr receiver, String method) {
        return new Ast.CallExpr(new Ast.MemberExpr(receiver, method), List.of());
    }

    private static Ast.CallExpr callback(Ast.LambdaExpr lambda, String value, Ast.CallOrigin origin) {
        return new Ast.CallExpr(lambda, List.of(), false, List.of(new Ast.NameExpr(value)), origin);
    }

    private static Ast.IfStmt branch(Ast.Expr condition, Ast.Stmt statement) {
        return new Ast.IfStmt(List.of(new Ast.IfBranch(condition, List.of(statement))), List.of());
    }

    /** Only called after the closed callback-expression census. */
    private static Ast.Expr substitute(Ast.Expr expression, String from, String to) {
        if (expression instanceof Ast.NameExpr name)
            return name.name().equals(from) ? new Ast.NameExpr(to) : name;
        if (expression instanceof Ast.LiteralExpr) return expression;
        if (expression instanceof Ast.MemberExpr member)
            return new Ast.MemberExpr(substitute(member.receiver(), from, to), member.member());
        if (expression instanceof Ast.BinaryExpr binary)
            return new Ast.BinaryExpr(binary.operator(), substitute(binary.left(), from, to),
                    substitute(binary.right(), from, to));
        if (expression instanceof Ast.UnaryExpr unary)
            return new Ast.UnaryExpr(unary.operator(), substitute(unary.operand(), from, to));
        if (expression instanceof Ast.AwaitExpr awaited)
            return new Ast.AwaitExpr(substitute(awaited.expression(), from, to), awaited.coreAdapter());
        if (expression instanceof Ast.RuntimeCallExpr runtime)
            return new Ast.RuntimeCallExpr(runtime.operation(),
                    runtime.arguments().stream().map(arg -> substitute(arg, from, to)).toList());
        if (expression instanceof Ast.CallExpr call)
            return call.rewrite(substitute(call.callee(), from, to), call.typeArguments(),
                    call.typeArgumentsPresent(), call.arguments().stream()
                            .map(arg -> substitute(arg, from, to)).toList());
        throw unsupported("unknown async map expression during checked substitution");
    }

    static void walk(Object root, java.util.function.Consumer<Object> visitor) {
        ArrayDeque<Object> pending = new ArrayDeque<>();
        pending.add(root);
        int fuel = MAX_WALK;
        while (!pending.isEmpty()) {
            if (--fuel < 0) throw unsupported("stream local source census exceeded bound");
            Object node = pending.removeLast();
            visitor.accept(node);
            if (node instanceof List<?> list) {
                for (Object entry : list) if (entry != null) pending.add(entry);
            } else if (node instanceof java.util.Map<?, ?> map) {
                for (Object entry : map.values()) if (entry != null) pending.add(entry);
            } else if (node instanceof Record record) {
                for (var component : record.getClass().getRecordComponents()) {
                    try {
                        Object value = component.getAccessor().invoke(record);
                        if (value instanceof Record || value instanceof List<?> || value instanceof java.util.Map<?, ?>)
                            pending.add(value);
                    } catch (ReflectiveOperationException error) {
                        throw unsupported("unreadable stream source node");
                    }
                }
            }
        }
    }

    private static IllegalArgumentException unsupported(String reason) {
        return new IllegalArgumentException("E_STREAM_LOCAL_PROFILE: " + reason);
    }
}
