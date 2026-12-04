package dev.oreslang.types;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import java.util.*;
import static dev.oreslang.types.ActorSealedFieldObligation.*;

/** Static attachment correspondence only. PinnedNamespaceInventory authenticates the source bytes. */
public final class ActorAttachedStateWitness {
    private ActorAttachedStateWitness() {}
    public record Key(String packageIdentity,String namespace,String actor) {}
    public record Slot(String name,String type,String binding) {}
    public record Schema(String actorUnit,String stateUnit,List<Slot> fields) {
        public Schema { fields=List.copyOf(fields); }
    }
    public record Result(Map<Key,Schema> schemas) {
        public Result { schemas=Map.copyOf(schemas); }
    }
    private record Owner(String unit,Ast.StandaloneActorDecl actor) {}
    private record Attachment(String unit,Ast.AttachedActorStateDecl state) {}
    private static IllegalArgumentException deny(String reason) {
        return new IllegalArgumentException("ATTACHED_STATE_WITNESS: "+reason);
    }
    public static Result verify(String identity,Map<String,Ast.Program> units) {
        var snapshot=Map.copyOf(units);
        var bound=ActorReceiverBinder.bindForSignatureWitness(identity,snapshot);
        var owners=new HashMap<Key,Owner>();
        var attachments=new LinkedHashMap<Key,Attachment>();
        for(var entry:new TreeMap<>(snapshot).entrySet()) {
            var program=entry.getValue();
            if(!program.imports().isEmpty())throw deny("imports require a separate witness");
            for(var module:program.modules()) for(var declaration:module.declarations()) {
                if(declaration instanceof Ast.AttachedActorStateDecl state) {
                    if(!Parser.ROOT_MODULE.equals(module.name()))throw deny("named module attachment");
                    var key=new Key(identity,program.namespace(),state.actorName());
                    if(attachments.putIfAbsent(key,new Attachment(entry.getKey(),state))!=null)
                        throw deny("duplicate actor attachment: "+key.actor());
                } else if(declaration instanceof Ast.StandaloneActorDecl actor && Parser.ROOT_MODULE.equals(module.name())) {
                    var key=new Key(identity,program.namespace(),actor.name());
                    if(owners.putIfAbsent(key,new Owner(entry.getKey(),actor))!=null)
                        throw deny("duplicate actor identity");
                }
            }
        }
        var result=new LinkedHashMap<Key,Schema>();
        for(var entry:attachments.entrySet()) {
            var key=entry.getKey();
            var attachment=entry.getValue();
            var owner=owners.get(key);
            if(owner==null || owner.actor().receiverName()!=null)
                throw deny("missing canonical local declare actor: "+key.actor());
            var nominal=new Identity(identity,key.namespace(),key.actor());
            var methods=new ArrayList<String>();
            for(var binding:bound.entrySet()) {
                var slot=binding.getKey();
                if(slot.packageIdentity().equals(identity)&&slot.namespace().equals(key.namespace())&&slot.actor().equals(key.actor())) {
                    if(binding.getValue().nominalBinding().nominalActor()!=owner.actor()
                            || !binding.getValue().actorUnit().equals(owner.unit()))
                        throw deny("receiver origin mismatch");
                    methods.add(slot.name());
                }
            }
            var requirements=new ArrayList<Requirement>();
            var fields=new ArrayList<Field>();
            var slots=new ArrayList<Slot>();
            for(var field:attachment.state().fields()) {
                if(field.type().inferArguments()||!field.type().arguments().isEmpty()
                        || !(field.initializer() instanceof Ast.LiteralExpr literal))throw deny("invalid field type or initializer");
                Scalar type=switch(field.type().name()) {
                    case "int" -> Scalar.INT;
                    case "bool" -> Scalar.BOOL;
                    default -> throw deny("invalid scalar type");
                };
                if(type==Scalar.INT ? !(literal.value() instanceof Long) : !(literal.value() instanceof Boolean))
                    throw deny("initializer type mismatch");
                Binding binding=switch(field.bindingKind()) {
                    case LET -> Binding.LET;
                    case VAL -> Binding.VAL;
                    default -> throw deny("invalid binding");
                };
                requirements.add(new Requirement(field.name(),type,binding,false,false,false));
                fields.add(new Field(field.name(),type,binding,true));
                slots.add(new Slot(field.name(),field.type().name(),binding==Binding.LET?"let":"val"));
            }
            var proof=ActorSealedFieldBatch.verify(nominal,nominal,true,true,requirements,fields,methods);
            if(proof.isEmpty()||!proof.orElseThrow().equals(slots.stream().map(Slot::name).toList()))
                throw deny("invalid or conflicting schema: "+key.actor());
            result.put(key,new Schema(owner.unit(),attachment.unit(),slots));
        }
        return new Result(result);
    }
}
