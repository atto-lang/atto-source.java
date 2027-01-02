package dev.oreslang.types;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Closed ordinary-object readonly selection. The named lifetime contract is
 * not a runtime type parameter. Every possible return origin must be a named
 * incoming loan constrained by the result region. Only a direct immediate
 * scalar projection or a fixed binding with one proven origin can use the result.
 */
final class NamedLifetimeSelectorProfile {
    private NamedLifetimeSelectorProfile() { }

    private static IllegalArgumentException reject(String reason) {
        return new IllegalArgumentException(OwnershipDiagnosticCode.PREFIX + "E_LIFETIME: " + reason);
    }

    static void check(Ast.Program program) {
        Map<String, Ast.FunctionDecl> selectors = new HashMap<>();
        Map<String, Ast.ClassDecl> classes = new HashMap<>();
        Map<String, Integer> functions = new HashMap<>();
        for (Ast.ModuleDecl module : program.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.FunctionDecl fn) {
                    functions.merge(fn.name(), 1, Integer::sum);
                    if (fn.namedLifetimes() != null) selectors.put(fn.name(), fn);
                } else if (declaration instanceof Ast.ClassDecl cls) classes.put(cls.name(), cls);
            }
        }
        if (selectors.isEmpty()) return;
        if (!program.imports().isEmpty() || program.modules().size() != 1
                || !Parser.ROOT_MODULE.equals(program.modules().getFirst().name())) {
            throw reject("named lifetime selectors require a single source file without imports or modules");
        }
        for (Ast.ExportDecl export : program.exports()) {
            if (selectors.containsKey(export.name())) throw reject("named lifetime selector cannot be exported");
        }
        for (Ast.FunctionDecl fn : selectors.values()) {
            if (functions.get(fn.name()) != 1) throw reject("named lifetime selector cannot be overloaded");
            checkSelector(fn, classes);
        }
        checkUses(program, selectors, classes);
    }

    static boolean scalar(Ast.TypeRef type, String name) {
        return Ast.TypeRef.simple(name).equals(type);
    }

    static boolean plainClass(Ast.ClassDecl cls) {
        return cls != null && cls.actorKind() == Ast.ActorKind.NONE && !cls.isAbstract()
                && cls.genericParameters().isEmpty() && cls.parents().isEmpty() && cls.interfaces().isEmpty()
                && cls.annotations().isEmpty() && cls.methods().isEmpty() && cls.constructor() == null
                && !cls.fields().isEmpty() && cls.fields().stream().allMatch(field ->
                        field.visibility() == Ast.Visibility.PUBLIC
                                && (scalar(field.type(), "int") || scalar(field.type(), "bool"))
                                && field.annotations().isEmpty() && (field.initializer() == null
                                    || field.initializer() instanceof Ast.LiteralExpr));
    }

    private static void checkSelector(Ast.FunctionDecl fn, Map<String, Ast.ClassDecl> classes) {
        Ast.NamedLifetimeContract contract = fn.namedLifetimes();
        if (fn.visibility() != Ast.Visibility.PRIVATE || fn.kind() != Ast.CallableKind.FNC
                || fn.actorKind() != Ast.ActorKind.NONE || fn.async() || fn.suspends() || fn.generator()
                || fn.structural() || fn.nonLexical() || fn.trapped() || !fn.effects().isEmpty()
                || !fn.annotations().isEmpty() || fn.genericParameters().size() > 1
                || fn.genericSpecs().stream().anyMatch(spec -> spec.defaultType() != null)
                || contract.binders().size() > 2 || fn.returnType() == null
                || !fn.returnType().isBorrow() || fn.returnType().mutableBorrow()) {
            throw reject("named lifetime selector must be a private synchronous fnc returning a shared loan");
        }
        Ast.TypeRef target = fn.returnType().borrowedTarget();
        boolean generic = !fn.genericParameters().isEmpty();
        if (!target.arguments().isEmpty() || (generic
                ? !fn.genericParameters().contains(target.name()) || classes.containsKey(target.name())
                : !plainClass(classes.get(target.name())))
                || classes.containsKey("int") || classes.containsKey("bool")) {
            throw reject("named lifetime selector requires a plain class with scalar fields");
        }
        Map<String, Ast.Param> parameters = new HashMap<>();
        for (Ast.Param param : fn.parameters()) {
            if (parameters.put(param.name(), param) != null || param.structural() || param.mutable()
                    || param.consuming()) throw reject("unsupported lifetime selector formal");
            if (scalar(param.type(), "bool") && !contract.parameterLifetimes().containsKey(param.name())) continue;
            if (!Ast.TypeRef.borrowed(target, false).equals(param.type())
                    || !contract.parameterLifetimes().containsKey(param.name())) {
                throw reject("lifetime selector formals must be boolean or same-class named readonly loans");
            }
        }
        if (!parameters.keySet().containsAll(contract.parameterLifetimes().keySet())
                || !contract.parameterLifetimes().containsValue(contract.resultLifetime())) {
            throw reject("result lifetime is not backed by a borrowed formal");
        }
        List<Ast.Stmt> body = fn.body();
        if (body.size() == 1) {
            checkReturn(body.getFirst(), contract);
        } else if (body.size() == 2 && body.getFirst() instanceof Ast.IfStmt selection
                && selection.branches().size() == 1 && selection.elseBody().isEmpty()) {
            Ast.IfBranch branch = selection.branches().getFirst();
            if (!(branch.condition() instanceof Ast.NameExpr condition)
                    || !parameters.containsKey(condition.name())
                    || !scalar(parameters.get(condition.name()).type(), "bool") || branch.body().size() != 1) {
                throw reject("named lifetime selector requires a boolean formal and direct returns");
            }
            checkReturn(branch.body().getFirst(), contract);
            checkReturn(body.getLast(), contract);
        } else throw reject("named lifetime selector requires direct returns, optionally selected by a boolean formal");
    }

    private static void checkReturn(Ast.Stmt statement, Ast.NamedLifetimeContract contract) {
        if (!(statement instanceof Ast.ReturnStmt ret) || !(ret.value() instanceof Ast.NameExpr named)
                || !contract.resultLifetime().equals(contract.parameterLifetimes().get(named.name()))) {
            throw reject("returned loan must originate from an incoming formal with the declared result lifetime");
        }
    }

    static boolean readonlyIntField(Ast.ClassDecl cls, String member) {
        return plainClass(cls) && cls.fields().stream().anyMatch(field -> field.name().equals(member)
                && scalar(field.type(), "int"));
    }

    private static Ast.FunctionDecl selector(Ast.Expr expression, Map<String, Ast.FunctionDecl> selectors) {
        if (expression instanceof Ast.CallExpr call && call.callee() instanceof Ast.NameExpr name) {
            return selectors.get(name.name());
        }
        return null;
    }

    /** The closed use profile rejects unsupported calls before any optimizer can erase them. */
    private static void checkUses(Ast.Program program, Map<String, Ast.FunctionDecl> selectors,
                                  Map<String, Ast.ClassDecl> classes) {
        List<Object> work = new ArrayList<>();
        work.add(program);
        int fuel = 100_000;
        while (!work.isEmpty()) {
            if (--fuel < 0) throw reject("named lifetime selector use proof exceeded its traversal budget");
            Object node = work.removeLast();
            if (node instanceof Ast.AssignExpr assignment && assignment.target() instanceof Ast.MemberExpr member
                    && selector(member.receiver(), selectors) != null) {
                throw reject("cannot mutate a named lifetime selector result");
            }
            if (node instanceof Ast.BindingStmt local && local.kind() == Ast.BindingKind.VAL
                    && local.declaredType() == null && selector(local.initializer(), selectors) != null) {
                Ast.CallExpr call = (Ast.CallExpr) local.initializer();
                Ast.FunctionDecl fn = selector(call, selectors);
                if (fn.body().size() != 1 || call.typeArgumentsPresent()
                        || call.origin() != Ast.CallOrigin.DIRECT || call.arguments().size() != fn.parameters().size())
                    throw reject("retained lifetime selector needs a single direct origin");
                work.addAll(call.arguments());
                continue;
            }
            if (node instanceof Ast.MemberExpr member && selector(member.receiver(), selectors) != null) {
                Ast.CallExpr call = (Ast.CallExpr) member.receiver();
                Ast.FunctionDecl fn = selector(call, selectors);
                if (call.typeArgumentsPresent() || call.origin() != Ast.CallOrigin.DIRECT
                        || call.arguments().size() != fn.parameters().size()
                        || (fn.genericParameters().isEmpty()
                            && !readonlyIntField(classes.get(fn.returnType().borrowedTarget().name()), member.member()))) {
                    throw reject("named lifetime selector requires an immediate readonly int field projection");
                }
                work.addAll(call.arguments());
                continue;
            }
            if (node instanceof Ast.NameExpr name && selectors.containsKey(name.name())) {
                throw reject("named lifetime selector result is immediate-field-read only; cannot retain or escape the loan");
            }
            if (node instanceof Ast.CallExpr call && call.callee() instanceof Ast.MemberExpr member
                    && selectors.containsKey(member.member())) {
                throw reject("named lifetime selector cannot be invoked through a qualified or indirect call");
            }
            if (node instanceof List<?> list) work.addAll(list);
            else if (node instanceof Map<?, ?> map) work.addAll(map.values());
            else if (node instanceof Record record) {
                for (var component : record.getClass().getRecordComponents()) {
                    try {
                        Object value = component.getAccessor().invoke(record);
                        if (value instanceof Record || value instanceof List<?> || value instanceof Map<?, ?>) work.add(value);
                    } catch (ReflectiveOperationException error) {
                        throw reject("unknown AST shape in named lifetime selector use proof");
                    }
                }
            }
        }
    }
}
