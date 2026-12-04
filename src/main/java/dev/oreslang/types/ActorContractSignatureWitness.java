package dev.oreslang.types;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import java.util.*;

/**
 * Narrow source-set signature audit. Not a body check, ownership proof,
 * runtime capability, or authenticated package membership receipt.
 * Ordinary receiver/type admission does not consume these witnesses.
 */
public final class ActorContractSignatureWitness {
    private ActorContractSignatureWitness() { }

    public record ActorKey(String packageIdentity, String namespace, String actor) { }
    public record MethodProof(String actorUnit, String contractUnit, String methodUnit,
                              String contract, String method, int arity) { }
    public record Result(Map<ActorKey,List<MethodProof>> actors) {
        public Result {
            Map<ActorKey,List<MethodProof>> copy = new LinkedHashMap<>();
            actors.forEach((key, value) -> copy.put(key, List.copyOf(value)));
            actors = Collections.unmodifiableMap(copy);
        }
    }
    private record Located(String unit, Ast.Decl declaration) { }
    private static final Set<String> RESERVED = Set.of("init", "receive", "send", "end",
            "endWithCleanup", "tear_down", "handle_state", "on_panic", "on_throw",
            "on_throws", "on_raise", "on_recover", "on_start", "on_stop", "on_restart");
    private static IllegalArgumentException deny(String detail) {
        return new IllegalArgumentException("ACTOR_CONTRACT_SIGNATURE: " + detail);
    }
    private static boolean scalar(Ast.TypeRef type, boolean result) {
        return !type.inferArguments() && type.arguments().isEmpty()
                && (Set.of("int", "bool").contains(type.name())
                    || result && type.name().equals("void"));
    }
    private static void checkTypes(List<Ast.Param> params, Ast.TypeRef returns) {
        if (!scalar(returns, true)) throw deny("unsupported scalar return type");
        for (var p : params) {
            if (!scalar(p.type(), false) || p.structural() || p.consuming())
                throw deny("unsupported scalar parameter ownership or type");
        }
    }
    private static boolean same(Ast.InterfaceFunctionDecl required, Ast.ExternalActorMethodDecl method) {
        if (!required.returnType().equals(method.returnType())
                || required.parameters().size() != method.parameters().size()) return false;
        for (int i = 0; i < required.parameters().size(); i++) {
            var a = required.parameters().get(i);
            var b = method.parameters().get(i);
            if (!a.type().equals(b.type()) || a.mutable() != b.mutable()
                    || a.consuming() != b.consuming() || a.structural() != b.structural()) return false;
        }
        return true;
    }

    public static Result verify(String packageIdentity, Map<String,Ast.Program> units) {
        // Take one immutable snapshot for both passes; do not trust mutable
        // caller maps or a caller-provided binder result.
        Map<String,Ast.Program> snapshot = Map.copyOf(units);
        var bound = ActorReceiverBinder.bindForSignatureWitness(packageIdentity, snapshot);
        Map<String,List<Located>> namespaces = new TreeMap<>();
        for (var e : new TreeMap<>(snapshot).entrySet()) {
            var program = e.getValue();
            if (!program.imports().isEmpty()) throw deny("imports require a trusted dependency witness");
            for (var module : program.modules()) {
                for (var d : module.declarations()) {
                    if (!Parser.ROOT_MODULE.equals(module.name())) {
                        if (d instanceof Ast.StandaloneActorDecl || d instanceof Ast.ExternalActorMethodDecl
                                || d instanceof Ast.InterfaceDecl c && c.declarationKind() == Ast.InterfaceKind.ACTOR_CONTRACT)
                            throw deny("named module cannot supply actor contract constituents");
                        continue;
                    }
                    namespaces.computeIfAbsent(program.namespace(), ignored -> new ArrayList<>())
                            .add(new Located(e.getKey(), d));
                }
            }
        }
        Map<ActorKey,List<MethodProof>> proofs = new LinkedHashMap<>();
        for (var scope : namespaces.entrySet()) {
            Map<String,Located> contracts = new LinkedHashMap<>();
            for (var loc : scope.getValue()) {
                if (loc.declaration() instanceof Ast.InterfaceDecl c
                        && c.declarationKind() == Ast.InterfaceKind.ACTOR_CONTRACT)
                    if (contracts.putIfAbsent(c.name(),loc) != null) throw deny("duplicate contract: " + c.name());
            }
            for (var loc : scope.getValue()) {
                if (!(loc.declaration() instanceof Ast.StandaloneActorDecl actor)
                        || actor.implementedContracts().isEmpty()) continue;
                List<MethodProof> methods = new ArrayList<>();
                Set<String> slots = new HashSet<>();
                for (var ref : actor.implementedContracts()) {
                    Located owner = contracts.get(ref.name());
                    if (owner == null) throw deny("missing local actor-only contract: " + ref.name());
                    var contract = (Ast.InterfaceDecl) owner.declaration();
                    if (!contract.parents().isEmpty() || !contract.genericParameters().isEmpty()
                            || contract.members().isEmpty()) throw deny("unsupported contract shape: " + ref.name());
                    if (actor.visibility() == Ast.Visibility.PUBLIC && contract.visibility() != Ast.Visibility.PUBLIC)
                        throw deny("public actor exposes private contract: " + ref.name());
                    for (var member : contract.members()) {
                        if (!(member instanceof Ast.InterfaceFunctionDecl requirement)
                                || requirement.structural() || !requirement.effects().isEmpty()
                                || !requirement.genericParameters().isEmpty()
                                || RESERVED.contains(requirement.name()))
                            throw deny("unsupported actor contract member: " + ref.name());
                        checkTypes(requirement.parameters(),requirement.returnType());
                        int arity = requirement.parameters().size();
                        if (!slots.add(requirement.name() + "/" + arity))
                            throw deny("ambiguous contract slot: " + requirement.name() + "/" + arity);
                        var slot = new ActorReceiverBinder.SourceSlot(packageIdentity, scope.getKey(),
                                actor.name(), requirement.name(), arity);
                        var binding = bound.get(slot);
                        if (binding == null || binding.nominalBinding().nominalActor() != actor
                                || !binding.actorUnit().equals(loc.unit()))
                            throw deny("missing actor contract implementation: " + requirement.name());
                        var method = binding.nominalBinding().method();
                        if (method.visibility() != Ast.Visibility.PUBLIC)
                            throw deny("contract method must be public: " + requirement.name());
                        checkTypes(method.parameters(),method.returnType());
                        if (!same(requirement,method)) throw deny("signature mismatch: " + requirement.name());
                        methods.add(new MethodProof(loc.unit(),owner.unit(),binding.methodUnit(),
                                contract.name(),requirement.name(),arity));
                    }
                }
                proofs.put(new ActorKey(packageIdentity,scope.getKey(),actor.name()),methods);
            }
        }
        return new Result(proofs);
    }
}
