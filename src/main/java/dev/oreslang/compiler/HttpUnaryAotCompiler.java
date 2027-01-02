package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.runtime.LinkedProgramRunner;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/** Offline lowering for bounded stateless typed unary HTTP receive frames. */
final class HttpUnaryAotCompiler {
    private enum Type {
        TEXT("String"), INT("long"), BOOL("boolean");
        final String java;
        Type(String java) { this.java = java; }
    }
    private record Value(Type type, String java) { }
    private final String mail;
    private final Map<String, Value> locals = new LinkedHashMap<>();
    private final StringBuilder fields = new StringBuilder();
    private final StringBuilder cleanup = new StringBuilder();
    private final StringBuilder code = new StringBuilder();
    private int pc;

    private HttpUnaryAotCompiler(String mail) { this.mail = mail; }

    static HttpReceiveAotCompiler.Generated generate(LinkedProgramRunner.StaticSourceGraph graph,
                                                    String unit, Ast.ClassDecl actor) {
        if (!(actor.actorKind() == Ast.ActorKind.SHARED || actor.actorKind() == Ast.ActorKind.PRIVATE)
                || actor.isAbstract() || actor.constructor() != null || !actor.fields().isEmpty()
                || !actor.sealedStateFields().isEmpty() || !actor.parents().isEmpty()
                || !actor.interfaces().isEmpty() || !actor.genericParameters().isEmpty()
                || !actor.annotations().isEmpty() || actor.methods().size() != 1
                || actor.actorConcurrency().transport() != Ast.ActorTransport.HTTP
                || actor.actorConcurrency().messageConcurrency() != 1
                || actor.actorConcurrency().requestConcurrency() != 1
                || !type(actor.actorMessageContract().receives(), "HttpRequest")
                || !type(actor.actorMessageContract().sends(), "HttpResponse")
                || actor.actorMessageContract().emits() != null)
            throw unsupported("unsupported unary actor declaration");
        Ast.MethodDecl method = actor.methods().getFirst();
        if (!method.name().equals("receive") || method.isStatic() || method.isAbstract()
                || method.async() || !method.suspends() || method.critical() || method.structural()
                || method.explicitReceiverType() != null || !method.genericParameters().isEmpty()
                || !method.annotations().isEmpty() || !method.effects().equals(Ast.EffectSpec.none())
                || !type(method.returnType(), "HttpResponse") || method.parameters().size() != 1
                || method.parameters().stream().anyMatch(p -> p.structural() || p.mutable() || p.consuming())
                || !type(method.parameters().getFirst().type(), "ActorMail", "HttpRequest"))
            throw unsupported("expected susp receive(ActorMail<HttpRequest>) returning HttpResponse");
        String mail = method.parameters().getFirst().name();
        if (mail.equals("http") || mail.equals("self")) throw unsupported("ambiguous unary mail binding");
        HttpUnaryAotCompiler compiler = new HttpUnaryAotCompiler(mail);
        compiler.body(method.body());
        var checked = graph.build().units().get(unit);
        var digests = new TreeMap<String, String>();
        graph.build().units().forEach((id, checkedUnit) -> digests.put(id, checkedUnit.sourceDigest()));
        String hooks = HttpReceiveAotCompiler.upgradeHooks(actor, "HttpRequest", "HttpResponse");
        String identity = NamespaceArtifactIdentity.sourceDigest(actor.name() + TEMPLATE + hooks
                + digests.values().stream().sorted().toList() + compiler.code);
        String name = "HttpUnary_" + identity;
        boolean serial = actor.actorConcurrency().serialReceive();
        String source = TEMPLATE.formatted(name, name, name, name, identity, quote(actor.name()),
                serial, !serial, actor.actorKind().name(), compiler.fields, compiler.cleanup, compiler.code,
                hooks.replace(HttpReceiveAotCompiler.CODE_PLACEHOLDER, identity));
        return new HttpReceiveAotCompiler.Generated(source, "dev.oreslang.generated." + name, actor.name(),
                checked.sourceDigest(), Map.of(unit, checked.sourceDigest()), compiler.pc, 0, checked.program(), Map.of());
    }

    private void body(java.util.List<Ast.Stmt> body) {
        if (body.isEmpty() || body.size() > 64) throw unsupported("unary receive statement budget");
        emit("case 0:");
        emit("exchange.enter();");
        for (int i = 0; i < body.size(); i++) {
            Ast.Stmt stmt = body.get(i);
            if (stmt instanceof Ast.BindingStmt binding) {
                if (binding.kind() == Ast.BindingKind.LET || binding.initializer() == null
                        || binding.inferredTypeName() != null || locals.containsKey(binding.name())
                        || binding.name().equals(mail) || binding.name().equals("http") || binding.name().equals("self"))
                    throw unsupported("unsupported unary local binding");
                Value value;
                if (binding.initializer() instanceof Ast.AwaitExpr await) {
                    if (await.coreAdapter() || !(await.expression() instanceof Ast.CallExpr call)
                            || !direct(call) || !(call.callee() instanceof Ast.MemberExpr member)
                            || !view(member.receiver()) || !member.member().equals("body_text") || !call.arguments().isEmpty())
                        throw unsupported("unary await requires body_text");
                    emit("pc = " + (++pc) + "; return OresScheduler.await(exchange.request().bodyText());");
                    emit("case " + pc + ":");
                    value = new Value(Type.TEXT, "(String) resume.value()");
                } else value = scalar(binding.initializer(), 0);
                String name = "v" + locals.size();
                fields.append("        private ").append(value.type.java).append(' ').append(name).append(";\n");
                if (value.type == Type.TEXT) cleanup.append("                ").append(name).append(" = null;\n");
                locals.put(binding.name(), new Value(value.type, name));
                emit(name + " = " + value.java + ";");
            } else if (stmt instanceof Ast.ExprStmt expr && expr.expression() instanceof Ast.RuntimeCallExpr runtime
                    && runtime.operation().equals("cooperate") && runtime.arguments().isEmpty()) {
                emit("pc = " + (++pc) + "; return OresScheduler.cooperate();");
                emit("case " + pc + ":");
            } else if (stmt instanceof Ast.ReturnStmt ret && i == body.size() - 1) {
                emit("{");
                response(ret.value());
                // Source lexical cleanup precedes response publication; the guest never
                // obtains the transport's write authority or the mailbox receipt.
                code.append(cleanup);
                emit("pc = " + (++pc) + "; return OresScheduler.await(exchange.respond(returned)); }");
                emit("case " + pc + ":");
                emit("pc = -1;");
                emit("if (exchange.dedicatedActor()) runtime.endCurrentActor();");
                emit("return OresScheduler.done(null);");
            } else throw unsupported("unsupported unary receive statement");
        }
        if (!(body.getLast() instanceof Ast.ReturnStmt)) throw unsupported("unary receive must return one response");
    }

    private void response(Ast.Expr value) {
        if (!(value instanceof Ast.CallExpr call) || !direct(call)
                || !(call.callee() instanceof Ast.MemberExpr member)
                || !(member.receiver() instanceof Ast.NameExpr receiver) || !receiver.name().equals("http"))
            throw unsupported("unary receive requires a direct owned HTTP response factory");
        var args = call.arguments();
        if (member.member().equals("response_empty") && args.size() == 1) {
            emit("HttpResponseDraft returned = HttpResponseDraft.empty(Math.toIntExact("
                    + scalar(args.getFirst(), Type.INT) + "), java.util.List.of());");
            return;
        }
        if (!member.member().equals("response") || args.size() != 3) throw unsupported("unsupported unary response factory");
        emit("long status = " + scalar(args.get(0), Type.INT) + ";");
        emit("String media = " + scalar(args.get(1), Type.TEXT) + ";");
        emit("String body = " + scalar(args.get(2), Type.TEXT) + ";");
        emit("HttpResponseDraft returned = HttpResponseDraft.text(body, Math.toIntExact(status), java.util.List.of(java.util.Map.entry(\"Content-Type\", media)));");
    }

    private String scalar(Ast.Expr expr, Type type) {
        Value value = scalar(expr, 0);
        if (value.type != type) throw unsupported("expected scalar " + type);
        return value.java;
    }
    private Value scalar(Ast.Expr expr, int depth) {
        if (depth >= 64) throw unsupported("unary expression nesting budget");
        if (expr instanceof Ast.NameExpr name && locals.containsKey(name.name())) return locals.get(name.name());
        if (expr instanceof Ast.LiteralExpr literal) {
            if (literal.value() instanceof String text) return new Value(Type.TEXT, quote(text));
            if (literal.value() instanceof Long number) return new Value(Type.INT, number + "L");
            if (literal.value() instanceof Boolean flag) return new Value(Type.BOOL, flag.toString());
        }
        if (expr instanceof Ast.MemberExpr member && view(member.receiver())) {
            String operation = switch (member.member()) {
                case "method" -> "method";
                case "target" -> "target";
                case "request_id" -> "requestId";
                default -> throw unsupported("unsupported unary request property");
            };
            return new Value(Type.TEXT, "exchange.request()." + operation + "()");
        }
        if (expr instanceof Ast.CallExpr call && direct(call) && call.callee() instanceof Ast.MemberExpr member
                && view(member.receiver()) && (member.member().equals("header") || member.member().equals("query"))
                && call.arguments().size() == 1) {
            Value argument = scalar(call.arguments().getFirst(), depth + 1);
            if (argument.type != Type.TEXT) throw unsupported("unary request lookup requires text");
            return new Value(Type.TEXT, "exchange.request()." + member.member() + "(" + argument.java + ")");
        }
        throw unsupported("unsupported unary scalar expression");
    }
    private boolean view(Ast.Expr expr) {
        return expr instanceof Ast.MemberExpr member && member.member().equals("value")
                && member.receiver() instanceof Ast.NameExpr name && name.name().equals(mail);
    }
    private static boolean direct(Ast.CallExpr call) {
        return !call.typeArgumentsPresent() && call.origin() == Ast.CallOrigin.DIRECT;
    }
    private void emit(String java) { code.append("                    ").append(java).append('\n'); }
    private static boolean type(Ast.TypeRef type, String name, String... arguments) {
        if (type == null || !type.name().equals(name) || type.inferArguments() || type.arguments().size() != arguments.length)
            return false;
        for (int i = 0; i < arguments.length; i++) if (!type(type.arguments().get(i), arguments[i])) return false;
        return true;
    }
    private static String quote(String value) { return StaticJavaAotSupport.quote(value); }
    private static IllegalArgumentException unsupported(String detail) {
        return new IllegalArgumentException("ATTO_HTTP_UNARY_AOT: " + detail);
    }

    private static final String TEMPLATE = """
            package dev.oreslang.generated;
            import dev.oreslang.runtime.*;
            public final class %s implements ActorRuntime.ActorCodeExecutor {
                private final SharedCodeImageStore.CodeImage image;
                private final NativeHttp http;
                public %s(SharedCodeImageStore.CodeImage image, NativeHttp http) {
                    this.image = java.util.Objects.requireNonNull(image);
                    this.http = java.util.Objects.requireNonNull(http);
                }
                public static ActorRuntime.ActorCodeExecutor install(SharedCodeImageStore store, NativeHttp http) {
                    return new %s(store.publishCompiled(%s.class.getName(), "%s"), http);
                }
                @Override public SharedCodeImageStore.CodeImage codeImage() { return image; }
                @Override public boolean servesUnaryHttp(String type) { return type.equals(%s); }
                private record State(ActorRuntime.ActorId ownerActorId)
                        implements ActorRuntime.ActorOwnedGuestState {
                    @Override public boolean serialReceive() { return %s; }
                    @Override public boolean reentrantSourceReceive() { return %s; }
                }
                @Override public ActorRuntime.ActorOwnedGuestState initializeActor(String type,
                        ActorRuntime.ActorContext<Object> context) {
                    if (!servesUnaryHttp(type) || context.kind() != ActorRuntime.ActorKind.%s
                            || context.codeImage().orElse(null) != image)
                        throw new SecurityException("compiled unary actor identity mismatch");
                    return new State(context.self().id());
                }
                @Override public void receiveActor(String type, ActorRuntime.ActorOwnedGuestState raw,
                        ActorRuntime.ActorInboxMail<Object> mail, ActorRuntime.ActorContext<Object> context) {
                    if (!servesUnaryHttp(type) || !(raw instanceof State state)
                            || !state.ownerActorId().equals(context.self().id())
                            || !mail.recipient().equals(context.self().id())
                            || !(mail.value() instanceof String receipt))
                        throw new SecurityException("compiled unary actor authority mismatch");
                    var exchange = http.claimUnary(receipt, type);
                    if (exchange == null) return;
                    ActorRuntime runtime = context.runtime();
                    var result = runtime.startActorReceiveTask(new Receive(exchange, runtime));
                    runtime.ownCurrentActorFuture(result);
                    runtime.suspendCurrentUserMailboxUntil(exchange.mailboxCompletion(result));
                }
                private static final class Receive implements OresScheduler.CleanupAwareTask<Object> {
                    private final NativeHttp.UnaryExchange exchange;
                    private final ActorRuntime runtime;
                    private int pc;
                    private final int logicalQuota = LogicalStackQuota.heapCallQuota();
                    private final int logicalDepth = LogicalStackQuota.chargeHeapCall();
                    private final TaskContext taskContext = TaskContext.current();
                    Receive(NativeHttp.UnaryExchange exchange, ActorRuntime runtime) {
                        this.exchange = exchange; this.runtime = runtime;
                    }
            %s
                    @Override public OresScheduler.Step<Object> resume(OresScheduler.Resume resume) throws Exception {
                        var previous = TaskContext.install(taskContext);
                        var quota = LogicalStackQuota.enterHeapTurn(logicalDepth, logicalQuota);
                        try {
                            return resumeTurn(resume);
                        } finally {
                            LogicalStackQuota.exitHeapTurn(quota);
                            TaskContext.install(previous);
                        }
                    }
                    private OresScheduler.Step<Object> resumeTurn(OresScheduler.Resume resume) throws Exception {
                        if (OresScheduler.cancellationCleanupTurn()) {
            %s
                            pc = -1;
                            return OresScheduler.done(null);
                        }
                        if (resume.failure() != null) {
                            Throwable failure = OresFuture.unwrap(resume.failure());
                            if (failure instanceof Exception exception) throw exception;
                            if (failure instanceof Error error) throw error;
                            throw new IllegalStateException("compiled unary receive failed", failure);
                        }
                        if (resume.initial() != (pc == 0))
                            throw new IllegalStateException("compiled unary continuation phase mismatch");
                        switch (pc) {
            %s
                            default: throw new IllegalStateException("compiled unary continuation already retired");
                        }
                    }
                }
            %s
            }
            """;
}
