package dev.oreslang.runtime;

import dev.oreslang.ast.Ast;
import java.lang.reflect.RecordComponent;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/** Bounded scalar critical-state source profile. No callback object or state
 * view escapes to guest code. The admitted AST executes under a physical
 * incarnation-bound lexical RW receipt. */
public final class SealedScalarState implements AutoCloseable {
    public static final String READ = "$sealed_state_read";
    public static final String WRITE = "$sealed_state_write";
    public static final String READ_AUTHORITY = "$StateRead";
    public static final String WRITE_AUTHORITY = "$StateWrite";
    private final Ast.ClassDecl actor;
    private final SealedActorStateRegion region;

    private SealedScalarState(Ast.ClassDecl actor, SealedActorStateRegion region) {
        this.actor = actor;
        this.region = region;
    }

    public static SealedScalarState allocate(Ast.ClassDecl actor) {
        validateActor(actor);
        return new SealedScalarState(actor, SealedActorStateRegion.allocateFromSealedDeclaration(actor));
    }

    /** State carried into {@code actor} by a hot upgrade or read back from a saved copy. */
    public static SealedScalarState restore(
            Ast.ClassDecl actor, ActorRuntime.ActorContext<?> context, Map<String, Object> values) {
        validateActor(actor);
        return new SealedScalarState(actor, SealedActorStateRegion.restoreFromSealedDeclaration(actor, context, values));
    }

    /**
     * Every field's value, in declaration order, read under one loan. Like a
     * guard it needs the owning actor's turn, and it fails while a write is open.
     */
    public Map<String, Object> values() {
        return region.read(view -> {
            Map<String, Object> values = new LinkedHashMap<>();
            for (var field : actor.sealedStateFields()) {
                values.put(field.name(), switch (normalize(field.type().name())) {
                    case "int" -> view.readInt(field.name());
                    case "bool" -> view.readBool(field.name());
                    case "String" -> view.readString(field.name());
                    default -> throw denied("unknown scalar slot");
                });
            }
            return values;
        });
    }
    SealedActorStateRegion region() { return region; }
    /** See {@link AttoSealedStateCells#trackSteps}. */
    public void trackSteps() { region.trackSteps(); }
    public boolean stepChanged() { return region.stepChanged(); }
    public void commitStep() { region.commitStep(); }
    public void rollbackStep() { region.rollbackStep(); }
    public void sealOnStop() { region.sealOnStop(); }
    @Override public void close() { region.close(); }
    public static boolean isGuard(String operation) { return READ.equals(operation) || WRITE.equals(operation); }

    private static IllegalArgumentException denied(String reason) {
        return new IllegalArgumentException("ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED: " + reason);
    }

    /** Verify direct authorization for every internal expression, before
     * macro expansion or code-image admission. */
    public static void validateActor(Ast.ClassDecl actor) {
        boolean schema = !actor.sealedStateFields().isEmpty();
        if (schema && (actor.actorKind() == Ast.ActorKind.NONE || actor.actorKind() == Ast.ActorKind.UNTRUSTED
                || !actor.fields().isEmpty() || !actor.parents().isEmpty() || !actor.genericParameters().isEmpty())) {
            throw denied("sealed scalar state requires a trusted concrete actor with no ordinary/inherited fields");
        }
        if (SealedOwnedState.selected(actor)) {
            SealedOwnedState.validateDeclaration(actor);
        } else if (schema) {
            if (actor.sealedStateFields().size() > 64) throw denied("sealed scalar field capacity");
            for (var field : actor.sealedStateFields()) {
                String type = checkedScalarRef(field.type());
                if (!(field.initializer() instanceof Ast.LiteralExpr literal)) throw denied("sealed initializer must be literal");
                require(scalarType(literal.value()), type);
                if (literal.value() instanceof String value && value.length() > 65536) throw denied("sealed String initializer exceeds bound");
            }
        }
        int guardedCalls = 0;
        java.util.Set<String> fieldNames = actor.sealedStateFields().stream().map(Ast.ProtectedStateField::name)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        if (fieldNames.size() != actor.sealedStateFields().size()) throw denied("duplicate sealed state field");
        for (Ast.MethodDecl method : actor.methods()) {
            boolean read = method.annotations().stream().anyMatch(a -> a.name().equals(READ_AUTHORITY));
            boolean write = method.annotations().stream().anyMatch(a -> a.name().equals(WRITE_AUTHORITY));
            if ((read || write) && (!schema || method.isStatic()))
                throw denied("state authority requires an owning instance method");
            if (schema) guardedCalls += verifySites(method.body(), read && !method.isStatic(), write && !method.isStatic(), fieldNames, 0);
        }
        if (schema && guardedCalls == 0) throw denied("sealed state requires a checked critical-state operation");
    }

    private static int verifySites(Object value, boolean read, boolean write, java.util.Set<String> fields, int depth) {
        if (value == null) return 0;
        if (depth > 256) throw denied("critical source shape nesting limit");
        if (value instanceof Ast.RuntimeCallExpr call && isGuard(call.operation())) {
            if (!(call.operation().equals(WRITE) ? write : read)) throw denied("missing matching using state.read/write authority");
            return 1;
        }
        if (value instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr name
                && name.name().equals("self") && fields.contains(member.member())) {
            throw denied("unknown ordinary actor field: sealed state requires a guarded projection");
        }
        int count = 0;
        if (value instanceof List<?> list) {
            for (Object item : list) count += verifySites(item, read, write, fields, depth + 1);
        } else if (value instanceof Ast.LambdaExpr lambda) {
            // Ordinary callbacks are independent invocation identities and do
            // not inherit the enclosing method's sealed state authority.
            count += verifySites(lambda.expressionBody(), false, false, fields, depth + 1);
            count += verifySites(lambda.blockBody(), false, false, fields, depth + 1);
        } else if (value instanceof Ast.TaskExpr task) {
            count += verifySites(task.body(), false, false, fields, depth + 1);
        } else if (value instanceof Ast.Expr || value instanceof Ast.Stmt || value instanceof Ast.IfBranch
                || value.getClass().getEnclosingClass() == Ast.class && value.getClass().isRecord()) {
            if (value.getClass().isRecord()) {
                for (RecordComponent part : value.getClass().getRecordComponents()) {
                    try { count += verifySites(part.getAccessor().invoke(value), read, write, fields, depth + 1); }
                    catch (ReflectiveOperationException failure) { throw denied("cannot inspect sealed method source shape"); }
                }
            }
        }
        return count;
    }

    public static String resultType(Ast.ClassDecl actor, Ast.RuntimeCallExpr call,
                                    Function<String, String> outerType) {
        if (actor == null || actor.sealedStateFields().isEmpty() || !isGuard(call.operation())) throw denied("guard requires actor schema");
        Ast.LambdaExpr lambda = checkedLambda(call);
        Map<String, Ast.ProtectedStateField> fields = new LinkedHashMap<>();
        for (var field : actor.sealedStateFields()) fields.put(field.name(), field);
        var verifier = new Verifier(lambda.parameters().getFirst().name(), fields, call.operation().equals(WRITE), outerType);
        String result = lambda.expressionBody() != null ? verifier.type(lambda.expressionBody(), new HashMap<>(), 0)
                : verifier.block(lambda.blockBody(), new HashMap<>(), true, 0);
        if (lambda.declaredReturnType() != null) {
            Ast.TypeRef declared = lambda.declaredReturnType();
            if (declared.isBorrow() || declared.inferArguments() || !declared.arguments().isEmpty()
                    || !normalize(declared.name()).equals(result)) throw denied("critical callback return type mismatch");
        }
        return result;
    }

    private static Ast.LambdaExpr checkedLambda(Ast.RuntimeCallExpr call) {
        if (call.arguments().size() != 1 || !(call.arguments().getFirst() instanceof Ast.LambdaExpr lambda)
                || lambda.nonLexical() || lambda.parameters().size() != 1
                || lambda.parameters().getFirst().mutable()
                || !lambda.parameters().getFirst().type().name().equals("$infer$"))
            throw denied("guard requires one inline state binder");
        return lambda;
    }

    public Object execute(Ast.RuntimeCallExpr call, Function<String, Object> outerValue) {
        // Snapshot the authenticated immutable scalar captures before entering
        // the lease. No dynamic/guest call is permitted in the body.
        Map<String, Object> captures = new HashMap<>();
        String type = resultType(actor, call, name -> {
            Object value = captures.computeIfAbsent(name, outerValue);
            return scalarType(value);
        });
        Ast.LambdaExpr lambda = checkedLambda(call);
        Function<SealedActorStateRegion.LoanView, Object> body = view -> {
            var machine = new Interpreter(lambda.parameters().getFirst().name(), view, captures, actor);
            Object result = lambda.expressionBody() != null ? machine.eval(lambda.expressionBody(), new HashMap<>())
                    : machine.block(lambda.blockBody(), new HashMap<>()).value;
            if (!type.equals(scalarType(result))) throw new IllegalStateException("critical scalar result mismatch");
            if (call.operation().equals(WRITE)) view.commitScalars(machine.staged);
            return result;
        };
        return call.operation().equals(WRITE) ? region.write(body) : region.read(body);
    }

    private static String normalize(String type) { return "string".equals(type) ? "String" : type; }
    private static String scalarType(Object value) {
        if (value == null) return "void";
        if (value instanceof Long) return "int";
        if (value instanceof Boolean) return "bool";
        if (value instanceof String) return "String";
        throw denied("critical callback values must be intrinsic scalar int/bool/String");
    }
    private static String checkedScalarRef(Ast.TypeRef ref) {
        String type = normalize(ref.name());
        if (ref.isBorrow() || ref.inferArguments() || !ref.arguments().isEmpty() || !scalar(type))
            throw denied("critical scalar type required");
        return type;
    }
    private static boolean scalar(String type) { return type != null && List.of("int", "bool", "String").contains(type); }
    private static void require(String actual, String expected) {
        if (!Objects.equals(actual, expected)) throw denied("critical scalar type mismatch: " + actual + " versus " + expected);
    }
    private static boolean isField(Ast.Expr expression, String binder) {
        return expression instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr name && name.name().equals(binder);
    }

    /** The value of a received mail, captured before the guard runs as {@code NAME.value}; null for anything else. */
    public static String mailValue(Ast.Expr expression, String binder, java.util.Set<String> locals) {
        return expression instanceof Ast.MemberExpr member && member.member().equals("value")
                && member.receiver() instanceof Ast.NameExpr mail && !mail.name().equals(binder)
                && !mail.name().equals("self") && !locals.contains(mail.name()) ? mail.name() + ".value" : null;
    }

    /** The mail that a capture named {@code NAME.value} reads, or null for a plain name. */
    public static String mailName(String capture) {
        return capture.endsWith(".value") ? capture.substring(0, capture.length() - ".value".length()) : null;
    }

    /** Whole-number division, the one library call a critical body may make. */
    private static boolean isDivTrunc(Ast.Expr expression, String binder, java.util.Set<String> locals) {
        return expression instanceof Ast.CallExpr call && call.origin() == Ast.CallOrigin.DIRECT
                && !call.typeArgumentsPresent() && call.arguments().size() == 2
                && call.arguments().stream().noneMatch(a -> a instanceof Ast.SpreadExpr || a instanceof Ast.NamedArgExpr)
                && call.callee() instanceof Ast.MemberExpr member && member.member().equals("div_trunc")
                && member.receiver() instanceof Ast.NameExpr owner && owner.name().equals("Integer")
                && !binder.equals("Integer") && !locals.contains("Integer");
    }

    private static final class Verifier {
        private final String binder;
        private final Map<String, Ast.ProtectedStateField> fields;
        private final boolean writable;
        private final Function<String, String> outer;
        private int remainingNodes = 4096;

        Verifier(String binder, Map<String, Ast.ProtectedStateField> fields, boolean writable,
                 Function<String, String> outer) {
            this.binder = binder;
            this.fields = fields;
            this.writable = writable;
            this.outer = outer;
        }

        private void visitNode(int depth) {
            if (depth > 64 || --remainingNodes < 0) throw denied("critical body complexity bound");
        }

        String type(Ast.Expr expression, Map<String, String> locals, int depth) {
            visitNode(depth);
            if (expression instanceof Ast.LiteralExpr literal) {
                String type = scalarType(literal.value());
                if (!scalar(type)) throw denied("invalid scalar literal");
                return type;
            }
            if (expression instanceof Ast.NameExpr name) {
                if (name.name().equals(binder) || name.name().equals("self")) throw denied("state view cannot escape");
                String type = locals.get(name.name());
                if (type == null) type = normalize(outer.apply(name.name()));
                if (!scalar(type)) throw denied("critical capture must be a proven owned scalar: " + name.name());
                return type;
            }
            String mail = mailValue(expression, binder, locals.keySet());
            if (mail != null) {
                String type = normalize(outer.apply(mail));
                if (!scalar(type)) throw denied("critical capture must be a proven owned scalar: " + mail);
                return type;
            }
            if (isField(expression, binder)) {
                var field = fields.get(((Ast.MemberExpr) expression).member());
                if (field == null) throw denied("unknown sealed state field");
                return checkedScalarRef(field.type());
            }
            if (expression instanceof Ast.RuntimeCallExpr copy && copy.arguments().size() == 1
                    && (copy.operation().equals("copy!!") || copy.operation().equals("$binding_transfer"))) {
                return type(copy.arguments().getFirst(), locals, depth + 1);
            }
            if (isDivTrunc(expression, binder, locals.keySet())) {
                for (Ast.Expr argument : ((Ast.CallExpr) expression).arguments())
                    require(type(argument, locals, depth + 1), "int");
                return "int";
            }
            if (expression instanceof Ast.BinaryExpr binary) {
                String left = type(binary.left(), locals, depth + 1);
                String right = type(binary.right(), locals, depth + 1);
                require(left, right);
                return switch (binary.valueOperator()) {
                    case "/" -> throw denied("int / int gives a double, which critical state cannot hold");
                    // `+` joins two Strings, as it does outside a guard.
                    case "+" -> {
                        if (!left.equals("String")) require(left, "int");
                        yield left;
                    }
                    case "-", "*", "%" -> { require(left, "int"); yield left; }
                    case "<", "<=", ">", ">=" -> { require(left, "int"); yield "bool"; }
                    case "eq", "neq" -> "bool";
                    case "&&", "||" -> { require(left, "bool"); yield "bool"; }
                    default -> throw denied("unverified critical binary operator");
                };
            }
            if (expression instanceof Ast.UnaryExpr unary) {
                String operand = type(unary.operand(), locals, depth + 1);
                if (unary.operator().equals("!")) { require(operand, "bool"); return operand; }
                if (unary.operator().equals("-")) { require(operand, "int"); return operand; }
            }
            throw denied("critical-state body admits only bounded scalar expressions and local operations");
        }

        String block(List<Ast.Stmt> body, Map<String, String> locals, boolean resultAllowed, int depth) {
            visitNode(depth);
            for (int i = 0; i < body.size(); i++) {
                visitNode(depth);
                Ast.Stmt statement = body.get(i);
                if (statement instanceof Ast.BindingStmt binding && binding.kind() != Ast.BindingKind.LET) {
                    if (binding.name().equals(binder) || locals.containsKey(binding.name()))
                        throw denied("duplicate critical local");
                    String type = type(binding.initializer(), locals, depth + 1);
                    if (binding.declaredType() != null) require(type, checkedScalarRef(binding.declaredType()));
                    locals.put(binding.name(), type);
                } else if (statement instanceof Ast.ExprStmt expr && expr.expression() instanceof Ast.AssignExpr assignment
                        && isField(assignment.target(), binder)) {
                    var field = fields.get(((Ast.MemberExpr) assignment.target()).member());
                    if (!writable || field == null || !field.rebindable()) throw denied("read-only or immutable state assignment");
                    require(type(assignment.value(), locals, depth + 1), checkedScalarRef(field.type()));
                } else if (statement instanceof Ast.IfStmt branch) {
                    for (var arm : branch.branches()) {
                        require(type(arm.condition(), locals, depth + 1), "bool");
                        block(arm.body(), new HashMap<>(locals), false, depth + 1);
                    }
                    if (branch.elseBody() != null) block(branch.elseBody(), new HashMap<>(locals), false, depth + 1);
                } else if (statement instanceof Ast.ReturnStmt returned && resultAllowed && i == body.size() - 1) {
                    return returned.value() == null ? "void" : type(returned.value(), locals, depth + 1);
                } else throw denied("unverified guarded statement or nonterminal return");
            }
            return "void";
        }
    }

    private static final class Interpreter {
        private final String binder;
        private final SealedActorStateRegion.LoanView view;
        private final Map<String, Object> captures;
        private final Map<String, String> fields = new HashMap<>();
        private final Map<String, Object> staged = new LinkedHashMap<>();

        Interpreter(String binder, SealedActorStateRegion.LoanView view, Map<String, Object> captures,
                    Ast.ClassDecl actor) {
            this.binder = binder;
            this.view = view;
            this.captures = captures;
            for (var field : actor.sealedStateFields()) fields.put(field.name(), normalize(field.type().name()));
        }

        Object eval(Ast.Expr expression, Map<String, Object> locals) {
            if (expression instanceof Ast.LiteralExpr literal) return literal.value();
            if (expression instanceof Ast.NameExpr name)
                return locals.containsKey(name.name()) ? locals.get(name.name()) : captures.get(name.name());
            String mail = mailValue(expression, binder, locals.keySet());
            if (mail != null) return captures.get(mail);
            if (isField(expression, binder)) {
                String name = ((Ast.MemberExpr) expression).member();
                if (staged.containsKey(name)) return staged.get(name);
                return switch (fields.get(name)) {
                    case "int" -> view.readInt(name);
                    case "bool" -> view.readBool(name);
                    case "String" -> view.readString(name);
                    default -> throw denied("unknown scalar slot");
                };
            }
            if (expression instanceof Ast.RuntimeCallExpr copy) return eval(copy.arguments().getFirst(), locals);
            if (expression instanceof Ast.UnaryExpr unary) {
                Object value = eval(unary.operand(), locals);
                return unary.operator().equals("!") ? !(Boolean) value : StrictIntegerArithmetic.neg((Long) value);
            }
            if (isDivTrunc(expression, binder, locals.keySet())) {
                var arguments = ((Ast.CallExpr) expression).arguments();
                Long dividend = (Long) eval(arguments.get(0), locals);
                return StrictIntegerArithmetic.div(dividend, (Long) eval(arguments.get(1), locals));
            }
            Ast.BinaryExpr binary = (Ast.BinaryExpr) expression;
            Object left = eval(binary.left(), locals);
            if (binary.operator().equals("&&") && !(Boolean) left) return false;
            if (binary.operator().equals("||") && (Boolean) left) return true;
            Object right = eval(binary.right(), locals);
            return switch (binary.valueOperator()) {
                case "+" -> left instanceof String text ? text.concat((String) right)
                        : Math.addExact((Long) left, (Long) right);
                case "-" -> Math.subtractExact((Long) left, (Long) right);
                case "*" -> Math.multiplyExact((Long) left, (Long) right);
                case "%" -> StrictIntegerArithmetic.rem((Long) left, (Long) right);
                case "<" -> (Long) left < (Long) right;
                case "<=" -> (Long) left <= (Long) right;
                case ">" -> (Long) left > (Long) right;
                case ">=" -> (Long) left >= (Long) right;
                case "eq" -> left.equals(right);
                case "neq" -> !left.equals(right);
                case "&&", "||" -> right;
                default -> throw denied("unknown critical scalar operator");
            };
        }

        private record Result(Object value) { }

        Result block(List<Ast.Stmt> body, Map<String, Object> locals) {
            for (Ast.Stmt statement : body) {
                if (statement instanceof Ast.BindingStmt binding) {
                    locals.put(binding.name(), eval(binding.initializer(), locals));
                } else if (statement instanceof Ast.ExprStmt expr) {
                    Ast.AssignExpr assignment = (Ast.AssignExpr) expr.expression();
                    String name = ((Ast.MemberExpr) assignment.target()).member();
                    staged.put(name, eval(assignment.value(), locals));
                } else if (statement instanceof Ast.IfStmt branch) {
                    boolean selected = false;
                    for (var arm : branch.branches()) {
                        if ((Boolean) eval(arm.condition(), locals)) {
                            block(arm.body(), new HashMap<>(locals));
                            selected = true;
                            break;
                        }
                    }
                    if (!selected && branch.elseBody() != null) block(branch.elseBody(), new HashMap<>(locals));
                } else if (statement instanceof Ast.ReturnStmt returned) {
                    return new Result(returned.value() == null ? null : eval(returned.value(), locals));
                }
            }
            return new Result(null);
        }
    }
}
