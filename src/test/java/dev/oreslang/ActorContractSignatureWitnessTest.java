package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.ActorContractSignatureWitness;
import dev.oreslang.types.ActorReceiverBinder;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

final class ActorContractSignatureWitnessTest {
    private static final String ACTOR = "declare pub actor Worker implements WorkerApi;";
    private static final String CONTRACT = "define pub contract WorkerApi for actor as mtd ping(int x): int; end";
    private static final String METHOD = "pub mtd (Worker self) ping(int y): int { return y; }";
    private static Ast.Program unit(String ns, String code) { return Parser.parse("use namespace " + ns + "; " + code); }
    private static Map<String,Ast.Program> sources(String actor, String contract, String method) {
        return Map.of("actor.atto",unit("billing",actor),"contract.atto",unit("billing",contract),
                "method.atto",unit("billing",method));
    }
    private static void reject(String contract, String method, String expected) {
        var error = assertThrows(IllegalArgumentException.class,
                () -> ActorContractSignatureWitness.verify("pkg",sources(ACTOR,contract,method)));
        assertTrue(error.getMessage().contains(expected),error.getMessage());
    }
    @Test void signatureProofRetainsThreeExactSourceOrigins() {
        var units = sources(ACTOR,CONTRACT,METHOD);
        var proof = ActorContractSignatureWitness.verify("pkg",units);
        var methods = proof.actors().get(new ActorContractSignatureWitness.ActorKey("pkg","billing","Worker"));
        assertEquals(1,methods.size());
        assertEquals(new ActorContractSignatureWitness.MethodProof("actor.atto","contract.atto","method.atto",
                "WorkerApi","ping",1),methods.getFirst());
        assertThrows(UnsupportedOperationException.class,methods::clear);
        assertThrows(IllegalArgumentException.class,()->ActorReceiverBinder.bindSourceSet("pkg",units));
    }
    @Test void ordinaryInterfaceAndModuleContractCannotWitnessActorClaim() {
        reject("define pub interface WorkerApi as fnc ping(int x): int; end",METHOD,"missing local actor-only contract");
        reject("define pub contract WorkerApi as actor Worker; end",METHOD,"missing local actor-only contract");
    }
    @Test void wrongParameterAndReturnTypesFailClosed() {
        reject(CONTRACT,"pub mtd (Worker self) ping(bool y): int { return 1; }","signature mismatch");
        reject(CONTRACT,"pub mtd (Worker self) ping(int y): bool { return true; }","signature mismatch");
    }
    @Test void missingMethodAndPrivateMethodFailClosed() {
        reject(CONTRACT,"pub mtd (Worker self) other(int y): int { return y; }","missing actor contract implementation");
        reject(CONTRACT,"define private mtd (Worker self) ping(int y): int { return y; }","contract method must be public");
    }
    @Test void publicActorCannotExposePrivateContract() {
        reject(CONTRACT.replace("define pub","define"),METHOD,"public actor exposes private contract");
    }
    @Test void foreignNamespaceCannotSupplyContract() {
        var units = new HashMap<>(sources(ACTOR,CONTRACT,METHOD));
        units.put("contract.atto",unit("foreign",CONTRACT));
        var error = assertThrows(IllegalArgumentException.class,()->ActorContractSignatureWitness.verify("pkg",units));
        assertTrue(error.getMessage().contains("missing local actor-only contract"),error.getMessage());
    }
    @Test void actorClaimCannotUseGenericOrBorrowPayloadAsScalarProof() {
        reject("define pub contract WorkerApi for actor as mtd ping(List<int> x): int; end",METHOD,"unsupported scalar parameter");
    }
    @Test void repeatedContractSlotAcrossContractsFailsClosed() {
        var units = new HashMap<>(sources("declare pub actor Worker implements WorkerApi, OtherApi;",CONTRACT,METHOD));
        units.put("other.atto",unit("billing",CONTRACT.replace("WorkerApi","OtherApi")));
        var error = assertThrows(IllegalArgumentException.class,()->ActorContractSignatureWitness.verify("pkg",units));
        assertTrue(error.getMessage().contains("ambiguous contract slot"),error.getMessage());
    }
    @Test void exactSignatureProofIsNotBodyChecking() {
        // A wrong body still has the same signature; the audit does not claim
        // executable type safety. The ordinary compiler must remain closed.
        var units = sources(ACTOR,CONTRACT,"pub mtd (Worker self) ping(int y): int { return true; }");
        assertEquals(1,ActorContractSignatureWitness.verify("pkg",units).actors().size());
        assertThrows(IllegalArgumentException.class,()->ActorReceiverBinder.bindSourceSet("pkg",units));
    }

    @Test void scalarParameterMutabilityMustMatchExactly() {
        reject(CONTRACT.replace("int x","int mut x"),METHOD,"signature mismatch");
        var mutable = sources(ACTOR,CONTRACT.replace("int x","int mut x"),
                METHOD.replace("int y","int mut y"));
        assertEquals(1,ActorContractSignatureWitness.verify("pkg",mutable).actors().size());
    }
    @Test void consumingScalarParameterStillRequiresOwnershipProof() {
        reject(CONTRACT.replace("int x","take! int x"),METHOD,"unsupported scalar parameter");
    }

    // Independent finite source-signature oracle against the real parser and
    // nominal witness implementation. No claim of body/runtime verification.
    private record ScalarSignature(java.util.List<String> args, String returns) {}
    private static String signatureParams(ScalarSignature sig) {
        var params = new ArrayList<String>();
        for (int i=0;i<sig.args().size();i++) params.add(sig.args().get(i)+" p"+i);
        return String.join(", ",params);
    }
    @Test void differentialScalarSignaturesThroughProductionParserAndWitness() {
        var shapes = new ArrayList<ScalarSignature>();
        var args = List.of("int","bool","int mut","bool mut");
        for (String ret : List.of("int","bool","void")) {
            shapes.add(new ScalarSignature(List.of(),ret));
            for (String a:args) {
                shapes.add(new ScalarSignature(List.of(a),ret));
                for(String b:args) shapes.add(new ScalarSignature(List.of(a,b),ret));
            }
        }
        int compared=0, accepted=0, rejected=0;
        for(var required:shapes) {
            var contract = "define pub contract WorkerApi for actor as mtd ping("
                    + signatureParams(required)+"): "+required.returns()+"; end";
            for(var actual:shapes) {
                var body = switch(actual.returns()) {
                    case "void" -> "return;";
                    case "bool" -> "return true;";
                    default -> "return 1;";
                };
                var method = "pub mtd (Worker self) ping("+signatureParams(actual)
                        +"): "+actual.returns()+" { "+body+" }";
                var units = sources(ACTOR,contract,method);
                boolean expected = required.equals(actual);
                if(expected) {
                    var proof = ActorContractSignatureWitness.verify("pkg",units);
                    assertEquals(1,proof.actors().size());
                    assertEquals(required.args().size(),proof.actors().values().iterator().next().getFirst().arity());
                    accepted++;
                } else {
                    assertThrows(IllegalArgumentException.class,
                            () -> ActorContractSignatureWitness.verify("pkg",units),
                            required+" != "+actual);
                    rejected++;
                }
                compared++;
            }
        }
        assertEquals(3969,compared);
        assertEquals(63,accepted);
        assertEquals(3906,rejected);
        System.out.println("ACTOR_SIGNATURE_DIFFERENTIAL cases="+compared+" accepted="+accepted+" rejected="+rejected);
    }

    @Test void everyOrderedParameterMustMatchBeyondTwoSlots() {
        String contract = CONTRACT.replace("int x", "int x, bool flag, int mut z");
        String method = METHOD.replace("int y", "int y, bool enabled, int mut w");
        var proof = ActorContractSignatureWitness.verify("pkg", sources(ACTOR, contract, method));
        assertEquals(3, proof.actors().values().iterator().next().getFirst().arity());
        reject(contract, method.replace("int mut w", "int w"), "signature mismatch");
        reject(contract, method.replace("bool enabled", "int enabled"), "signature mismatch");
        reject(contract, method.replace("int y, bool enabled", "bool enabled, int y"), "signature mismatch");
        reject(contract, method.replace(", int mut w", ""), "missing actor contract implementation");
    }
}
