package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.runtime.SealedScalarState;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Emits ordinary typed Java operations for the existing verified scalar critical-state profile. */
final class HttpScalarGuardAotCompiler {
    record Scalar(String type, String java) {
        String accessor() { return switch (type) {
            case "int" -> "Int";
            case "bool" -> "Bool";
            case "String" -> "String";
            default -> throw denied("unknown scalar type");
        }; }
    }
    private final Map<String, String> types = new LinkedHashMap<>();
    private final String binder;
    private final Function<String, Scalar> outer;
    private final StringBuilder body = new StringBuilder();
    private int localIndex;

    private HttpScalarGuardAotCompiler(Ast.ClassDecl actor, Ast.LambdaExpr lambda, Function<String, Scalar> outer) {
        for (var field : actor.sealedStateFields()) types.put(field.name(), normalize(field.type().name()));
        this.binder = lambda.parameters().getFirst().name();
        this.outer = outer;
    }

    static Scalar lower(Ast.ClassDecl actor, Ast.RuntimeCallExpr call, Function<String, Scalar> outer) {
        String result = SealedScalarState.resultType(actor, call, name -> {
            Scalar scalar = outer.apply(name);
            return scalar == null ? null : scalar.type;
        });
        Ast.LambdaExpr lambda = (Ast.LambdaExpr) call.arguments().getFirst();
        HttpScalarGuardAotCompiler emitter = new HttpScalarGuardAotCompiler(actor, lambda, outer);
        boolean writable = call.operation().equals(SealedScalarState.WRITE);
        if (lambda.expressionBody() != null)
            emitter.body.append("return ").append(emitter.expression(lambda.expressionBody(), Map.of()).java).append(';');
        else {
            emitter.block(lambda.blockBody(), new HashMap<>());
            if (lambda.blockBody().isEmpty() || !(lambda.blockBody().getLast() instanceof Ast.ReturnStmt))
                emitter.body.append("return null;");
        }
        return new Scalar(result, "state." + (writable ? "write" : "read") + "(loan -> { " + emitter.body + " })");
    }

    private void block(List<Ast.Stmt> statements, Map<String, Scalar> locals) {
        for (Ast.Stmt stmt : statements) {
            if (stmt instanceof Ast.BindingStmt binding) {
                Scalar value = expression(binding.initializer(), locals);
                String name = "g" + localIndex++;
                body.append("var ").append(name).append(" = ").append(value.java).append(';');
                locals.put(binding.name(), new Scalar(value.type, name));
            } else if (stmt instanceof Ast.ExprStmt expression && expression.expression() instanceof Ast.AssignExpr assignment) {
                var member = (Ast.MemberExpr) assignment.target();
                Scalar value = expression(assignment.value(), locals);
                body.append("loan.write").append(value.accessor()).append('(').append(quote(member.member()))
                        .append(", ").append(value.java).append(");");
            } else if (stmt instanceof Ast.IfStmt branch) {
                boolean first = true;
                for (Ast.IfBranch arm : branch.branches()) {
                    body.append(first ? "if (" : "else if (").append(expression(arm.condition(), locals).java).append(") {");
                    block(arm.body(), new HashMap<>(locals));
                    body.append('}');
                    first = false;
                }
                if (branch.elseBody() != null && !branch.elseBody().isEmpty()) {
                    body.append("else {");
                    block(branch.elseBody(), new HashMap<>(locals));
                    body.append('}');
                }
            } else if (stmt instanceof Ast.ReturnStmt ret) {
                body.append("return ").append(ret.value() == null ? "null" : expression(ret.value(), locals).java).append(';');
            } else throw denied("unimplemented critical statement");
        }
    }

    private Scalar expression(Ast.Expr expression, Map<String, Scalar> locals) {
        String mail = SealedScalarState.mailValue(expression, binder, locals.keySet());
        if (mail != null) return outer.apply(mail);
        if (expression instanceof Ast.LiteralExpr literal) {
            if (literal.value() instanceof Long integer) return new Scalar("int", integer + "L");
            if (literal.value() instanceof Boolean flag) return new Scalar("bool", flag.toString());
            if (literal.value() instanceof String text) return new Scalar("String", quote(text));
        }
        if (expression instanceof Ast.NameExpr name) {
            Scalar value = locals.get(name.name());
            if (value == null) value = outer.apply(name.name());
            if (value != null) return value;
        }
        if (expression instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr name
                && name.name().equals(binder) && types.containsKey(member.member())) {
            Scalar value = new Scalar(types.get(member.member()), "");
            return new Scalar(value.type, "loan.read" + value.accessor() + "(" + quote(member.member()) + ")");
        }
        // `set a <- b` of a scalar is a copy.
        if (expression instanceof Ast.RuntimeCallExpr copy && copy.arguments().size() == 1
                && (copy.operation().equals("copy!!") || copy.operation().equals("$binding_transfer")))
            return expression(copy.arguments().getFirst(), locals);
        // SealedScalarState has checked that this is the predeclared Integer.
        if (expression instanceof Ast.CallExpr call && call.arguments().size() == 2
                && call.callee() instanceof Ast.MemberExpr member && member.member().equals("div_trunc"))
            return new Scalar("int", "StrictIntegerArithmetic.div(" + expression(call.arguments().get(0), locals).java + ", "
                    + expression(call.arguments().get(1), locals).java + ")");
        if (expression instanceof Ast.UnaryExpr unary) {
            Scalar operand = expression(unary.operand(), locals);
            return switch (unary.operator()) {
                case "-" -> new Scalar("int", "StrictIntegerArithmetic.neg(" + operand.java + ")");
                case "!" -> new Scalar("bool", "!(" + operand.java + ")");
                default -> throw denied("unsupported critical unary operation");
            };
        }
        if (expression instanceof Ast.BinaryExpr binary) {
            Scalar left = expression(binary.left(), locals), right = expression(binary.right(), locals);
            String args = left.java + ", " + right.java;
            return switch (binary.valueOperator()) {
                case "+" -> left.type.equals("String") ? new Scalar("String", "(" + left.java + " + " + right.java + ")")
                        : new Scalar("int", "Math.addExact(" + args + ")");
                case "-" -> new Scalar("int", "Math.subtractExact(" + args + ")");
                case "*" -> new Scalar("int", "Math.multiplyExact(" + args + ")");
                case "/" -> throw denied("int / int gives a double, which this compiler does not lower");
                case "%" -> new Scalar("int", "StrictIntegerArithmetic.rem(" + args + ")");
                case "<", "<=", ">", ">=", "&&", "||" -> new Scalar("bool", "(" + left.java + " " + binary.operator() + " " + right.java + ")");
                case "eq", "neq" -> {
                    String equal = left.type.equals("String") ? "(" + left.java + ").equals(" + right.java + ")"
                            : "(" + left.java + " == " + right.java + ")";
                    yield new Scalar("bool", binary.valueOperator().equals("eq") ? equal : "!(" + equal + ")");
                }
                default -> throw denied("unsupported critical binary operation");
            };
        }
        throw denied("unimplemented critical scalar expression");
    }
    private static String normalize(String type) { return type.equals("string") ? "String" : type; }
    private static String quote(String text) { return StaticJavaAotSupport.quote(text); }
    private static IllegalArgumentException denied(String why) { return new IllegalArgumentException("ATTO_HTTP_RECEIVE_AOT: " + why); }
}
