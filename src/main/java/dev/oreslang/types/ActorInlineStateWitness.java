package dev.oreslang.types;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import java.util.*;
import static dev.oreslang.types.ActorSealedFieldObligation.*;

/**
 * Static inline-schema correspondence only. Caller supplies a parsed source
 * snapshot; PinnedNamespaceInventory authenticates the bytes before calling.
 * No standalone attached state, contract claim, body check or runtime grant.
 */
public final class ActorInlineStateWitness {
    private ActorInlineStateWitness() {}

    public record Key(String packageIdentity, String namespace, String actor) {}
    public record Slot(String name, String type, String binding) {}
    public record Schema(String sourceUnit, List<Slot> fields) {
        public Schema { fields = List.copyOf(fields); }
    }
    public record Result(Map<Key,Schema> schemas) {
        public Result { schemas = Map.copyOf(schemas); }
    }
    private static IllegalArgumentException deny(String detail) {
        return new IllegalArgumentException("ACTOR_INLINE_STATE_SCHEMA: " + detail);
    }
    public static Result verify(String identity, Map<String,Ast.Program> units) {
        var snapshot = Map.copyOf(units);
        // Reuse the namespace-wide nominal collision and receiver binder.
        // Its signature-only mode does not grant executable actor authority.
        var bindings = ActorReceiverBinder.bindForSignatureWitness(identity, snapshot);
        var schemas = new LinkedHashMap<Key,Schema>();
        for (var entry : new TreeMap<>(snapshot).entrySet()) {
            var program = entry.getValue();
            if (!program.imports().isEmpty()) throw deny("imports require a separate witness");
            for (var module : program.modules()) {
                for (var declaration : module.declarations()) {
                    if (!(declaration instanceof Ast.ClassDecl actor) || actor.sealedStateFields().isEmpty()) continue;
                    if (!Parser.ROOT_MODULE.equals(module.name())) throw deny("named-module state is unsupported");
                    if (actor.actorKind() == Ast.ActorKind.NONE || !actor.fields().isEmpty()
                            || !actor.parents().isEmpty() || !actor.interfaces().isEmpty()
                            || !actor.genericParameters().isEmpty() || actor.sealedStateFields().size() > 64)
                        throw deny("unsupported inline actor schema");
                    var owner = new Identity(identity, program.namespace(), actor.name());
                    var requirements = new ArrayList<Requirement>();
                    var fields = new ArrayList<Field>();
                    var slots = new ArrayList<Slot>();
                    var methods = new ArrayList<String>();
                    for (var method : actor.methods()) methods.add(method.name());
                    for (var binding : bindings.entrySet()) {
                        var key = binding.getKey();
                        if (key.packageIdentity().equals(identity) && key.namespace().equals(program.namespace())
                                && key.actor().equals(actor.name())) {
                            if (binding.getValue().nominalBinding().nominalActor() != actor
                                    || !binding.getValue().actorUnit().equals(entry.getKey()))
                                throw deny("external method origin mismatch");
                            methods.add(key.name());
                        }
                    }
                    for (var field : actor.sealedStateFields()) {
                        if (field.type().inferArguments() || !field.type().arguments().isEmpty()
                                || !(field.initializer() instanceof Ast.LiteralExpr literal))
                            throw deny("unsupported field type or initializer");
                        Scalar type = switch (field.type().name()) {
                            case "int" -> Scalar.INT;
                            case "bool" -> Scalar.BOOL;
                            default -> throw deny("unsupported field type");
                        };
                        if (type == Scalar.INT ? !(literal.value() instanceof Long)
                                : !(literal.value() instanceof Boolean)) throw deny("initializer type mismatch");
                        Binding binding = switch (field.bindingKind()) {
                            case LET -> Binding.LET;
                            case VAL -> Binding.VAL;
                            default -> throw deny("unsupported binding");
                        };
                        requirements.add(new Requirement(field.name(),type,binding,false,false,false));
                        fields.add(new Field(field.name(),type,binding,true));
                        slots.add(new Slot(field.name(),field.type().name(),
                                binding == Binding.LET ? "let" : "val"));
                    }
                    var proof = ActorSealedFieldBatch.verify(owner,owner,true,true,requirements,fields,methods);
                    if (proof.isEmpty() || !proof.orElseThrow().equals(slots.stream().map(Slot::name).toList()))
                        throw deny("invalid or conflicting schema: " + actor.name());
                    var key = new Key(identity,program.namespace(),actor.name());
                    if (schemas.putIfAbsent(key,new Schema(entry.getKey(),slots)) != null)
                        throw deny("duplicate inline actor schema");
                }
            }
        }
        return new Result(schemas);
    }
}
