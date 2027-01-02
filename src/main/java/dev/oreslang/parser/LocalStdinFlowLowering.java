package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import dev.oreslang.imports.ImportRules;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Compiler-owned cold stdin Flow profile. The subscription is a real local
 * affine runtime capability, and subsequent source calls remain checked. */
final class LocalStdinFlowLowering {
    private static final String LIBRARY = "atto.std/flow";
    static final String SUBSCRIBE = "$stdin_flow_subscribe";
    private LocalStdinFlowLowering() { }

    static Ast.Program lower(Ast.Program program) {
        var imports = program.imports().stream()
                .filter(i -> i.path().equals(LIBRARY) || i.path().equals(LIBRARY + ".atto")).toList();
        if (imports.isEmpty()) return program;
        if (imports.size() != 1) throw invalid("one explicit flow namespace import required");
        Ast.ImportDecl imported = imports.getFirst();
        if (imported.kind() != Ast.ImportKind.MODULE || imported.wildcard()
                || !imported.names().equals(List.of("flow")) || ImportRules.isReexport(imported))
            throw invalid("std.flow requires a named namespace import");
        String alias = ImportRules.localName(imported, "flow");
        Set<String> names = new HashSet<>();
        for (Ast.ImportDecl other : program.imports())
            for (String name : ImportRules.exposedBindings(other))
                if (!names.add(name)) throw invalid("duplicate import binding " + name);
        if (names.contains("stdio")) throw invalid("stdio must be the canonical endpoint");
        List<Ast.ModuleDecl> modules = new ArrayList<>();
        int count = 0;
        for (var module : program.modules()) {
            List<Ast.Decl> declarations = new ArrayList<>();
            for (var declaration : module.declarations()) {
                if (declaration instanceof Ast.FunctionDecl fn) {
                    Ast.FunctionDecl result = lowerFunction(fn, alias);
                    if (result != fn) count++;
                    declarations.add(result);
                } else declarations.add(declaration);
            }
            modules.add(new Ast.ModuleDecl(module.name(), module.annotations(), module.contracts(),
                    declarations, module.visibility()));
        }
        if (count == 0) throw invalid("no admitted local stdin Flow subscription");
        Ast.Program result = new Ast.Program(program.namespace(), program.imports().stream()
                .filter(i -> i != imported).toList(), modules, program.exports(), program.constants());
        FunctionalLocalStreamLowering.walk(result, node -> {
            if (node instanceof Ast.NameExpr n && n.name().equals(alias)
                    || node instanceof Ast.TypeRef type && (type.name().equals(alias) || type.name().startsWith(alias + "."))
                    || node instanceof Ast.Param param && shadows(param.name(), alias)
                    || node instanceof Ast.BindingStmt binding && shadows(binding.name(), alias)
                    || node instanceof Ast.FunctionDecl fn && shadows(fn.name(), alias)
                    || node instanceof Ast.ClassDecl cls && shadows(cls.name(), alias)
                    || node instanceof Ast.ModuleDecl mod && shadows(mod.name(), alias)
                    || node instanceof Ast.ExportDecl exp && shadows(exp.name(), alias))
                throw invalid("flow namespace escaped or was shadowed");
        });
        return result;
    }

    private static Ast.FunctionDecl lowerFunction(Ast.FunctionDecl fn, String alias) {
        List<Ast.Stmt> body = fn.body();
        int index = -1;
        for (int i = 0; i < body.size(); i++) {
            if (body.get(i) instanceof Ast.BindingStmt bind && flowFactory(bind.initializer(), alias)) {
                if (index != -1) throw invalid("one local stdin Flow per callable");
                index = i;
            }
        }
        if (index == -1) return fn;
        if (!fn.suspends() || fn.async() || fn.generator() || fn.structural() || fn.nonLexical()
                || fn.actorKind() != Ast.ActorKind.NONE || !fn.genericParameters().isEmpty())
            throw invalid("requires an ordinary suspending callable");
        if (!(body.get(index) instanceof Ast.BindingStmt source) || !fixed(source)
                || index + 1 >= body.size() || !(body.get(index + 1) instanceof Ast.BindingStmt subscription)
                || !fixed(subscription) || !method(subscription.initializer(), source.name(), "subscribe", 0)
                || subscription.name().equals(source.name()))
            throw invalid("requires a fixed source and its immediate fixed subscription");
        Set<String> protectedNames = Set.of(source.name(), subscription.name(), alias, "stdio");
        for (Ast.Param param : fn.parameters()) if (protectedNames.contains(param.name()))
            throw invalid("Flow binding shadows parameter");
        var factory = (Ast.CallExpr) source.initializer();
        if (factory.arguments().size() != 3 || !stdin(factory.arguments().getFirst()))
            throw invalid("Flow.from_stream requires stdio.in.stream(), capacity and max_bytes");
        Long capacity = null, bytes = null;
        for (var arg : factory.arguments().subList(1, 3)) {
            if (!(arg instanceof Ast.NamedArgExpr named) || named.pun()
                    || !(named.value() instanceof Ast.LiteralExpr literal) || !(literal.value() instanceof Long value))
                throw invalid("Flow bounds require explicit integer literals");
            if (named.name().equals("capacity") && capacity == null) capacity = value;
            else if (named.name().equals("max_bytes") && bytes == null) bytes = value;
            else throw invalid("duplicate or unknown Flow bound");
        }
        if (capacity == null || capacity != 1 || bytes == null || bytes < 1 || bytes > 65536)
            throw invalid("one-credit stdin Flow requires capacity 1 and max_bytes in 1..65536");
        List<Ast.Stmt> outside = new ArrayList<>(body.subList(0, index));
        outside.addAll(body.subList(index + 2, body.size()));
        Set<Ast.CallExpr> awaited = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Ast.NameExpr> receivers = Collections.newSetFromMap(new IdentityHashMap<>());
        FunctionalLocalStreamLowering.walk(outside, node -> {
            if (node instanceof Ast.AwaitExpr await && await.expression() instanceof Ast.CallExpr call)
                awaited.add(call);
            if (node instanceof Ast.BindingStmt bind && protectedNames.contains(bind.name()))
                throw invalid("Flow local or stdin shadowed");
        });
        FunctionalLocalStreamLowering.walk(outside, node -> {
            if (node instanceof Ast.CallExpr call && call.callee() instanceof Ast.MemberExpr member
                    && member.receiver() instanceof Ast.NameExpr name && name.name().equals(subscription.name())) {
                receivers.add(name);
                if (call.typeArgumentsPresent() || call.origin() != Ast.CallOrigin.DIRECT
                        || !(member.member().equals("request") && call.arguments().size() == 1
                        && !awaited.contains(call) || Set.of("next", "close").contains(member.member())
                        && call.arguments().isEmpty() && awaited.contains(call)))
                    throw invalid("Flow request takes one credit; next and close require immediate await");
            }
        });
        FunctionalLocalStreamLowering.walk(outside, node -> {
            if (node instanceof Ast.NameExpr name && (name.name().equals(source.name())
                    || name.name().equals(subscription.name()) && !receivers.contains(name)))
                throw invalid("Flow source or subscription cannot escape its local binding");
        });
        List<Ast.Stmt> lowered = new ArrayList<>(body.subList(0, index));
        lowered.add(new Ast.BindingStmt(subscription.kind(), null, subscription.name(),
                new Ast.RuntimeCallExpr(SUBSCRIBE, List.of(new Ast.LiteralExpr(bytes))),
                subscription.mutableReferent()));
        lowered.addAll(body.subList(index + 2, body.size()));
        return new Ast.FunctionDecl(fn.name(), fn.kind(), fn.visibility(), fn.async(), fn.suspends(),
                fn.generator(), fn.structural(), fn.nonLexical(), fn.trapped(), fn.actorKind(),
                fn.genericParameters(), fn.parameters(), fn.returnType(), fn.annotations(), lowered,
                fn.genericSpecs(), fn.effects(), fn.namedLifetimes());
    }

    private static boolean shadows(String name, String alias) {
        return name.equals(alias) || name.equals("stdio");
    }

    private static boolean fixed(Ast.BindingStmt binding) {
        return binding.kind() == Ast.BindingKind.VAL && binding.declaredType() == null
                && binding.inferredTypeName() == null;
    }
    private static boolean flowFactory(Ast.Expr expr, String alias) {
        return expr instanceof Ast.CallExpr call && !call.typeArgumentsPresent()
                && call.origin() == Ast.CallOrigin.DIRECT
                && call.callee().equals(new Ast.MemberExpr(
                        new Ast.MemberExpr(new Ast.NameExpr(alias), "Flow"), "from_stream"));
    }
    private static boolean method(Ast.Expr expr, String name, String method, int arity) {
        return expr instanceof Ast.CallExpr call && !call.typeArgumentsPresent()
                && call.origin() == Ast.CallOrigin.DIRECT && call.arguments().size() == arity
                && call.callee().equals(new Ast.MemberExpr(new Ast.NameExpr(name), method));
    }
    private static boolean stdin(Ast.Expr expr) {
        return expr instanceof Ast.CallExpr call && !call.typeArgumentsPresent()
                && call.origin() == Ast.CallOrigin.DIRECT && call.arguments().isEmpty()
                && call.callee().equals(new Ast.MemberExpr(new Ast.MemberExpr(new Ast.NameExpr("stdio"), "in"), "stream"));
    }
    private static IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException("E_FLOW_LOCAL_PROFILE: " + reason);
    }
}
