package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.ActorContractSignatureWitness;
import dev.oreslang.types.ActorReceiverBinder;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Finite differential against actual parsed AST and production signature admission.
 * No executable-body, runtime, or backend certification is claimed. */
final class ActorContractSignatureDifferentialTest {
    private record Arg(String type, boolean mutable) {
        String source(String name) { return type + (mutable ? " mut " : " ") + name; }
    }
    private record Signature(List<Arg> args, String result) {
        Signature { args = List.copyOf(args); }
        String params(String prefix) {
            var pieces = new ArrayList<String>();
            for (int i = 0; i < args.size(); i++) pieces.add(args.get(i).source(prefix + i));
            return String.join(", ", pieces);
        }
    }
    private static final List<Arg> DOMAIN = List.of(
            new Arg("int", false), new Arg("int", true),
            new Arg("bool", false), new Arg("bool", true));
    private static final Ast.Program ACTOR = unit("declare pub actor Worker implements WorkerApi;");
    private static Ast.Program unit(String source) {
        return Parser.parse("use namespace billing; " + source);
    }
    private static Ast.Program contract(Signature s) {
        return unit("define pub contract WorkerApi for actor as mtd ping("
                + s.params("x") + "): " + s.result() + "; end");
    }
    private static Ast.Program method(Signature s) {
        // Body is intentionally not a typed witness. No runtime authority follows.
        return unit("pub mtd (Worker self) ping(" + s.params("y")
                + "): " + s.result() + " { return; }");
    }
    private static Map<String,Ast.Program> sources(Ast.Program c, Ast.Program m) {
        return Map.of("actor.atto", ACTOR, "contract.atto", c, "method.atto", m);
    }
    private static void compare(Signature requirement, Signature offered,
                                Ast.Program c, Ast.Program m) {
        var units = sources(c,m);
        String diagnostic = requirement + " versus " + offered;
        // Oracle uses ordered typed parameter tuples plus exact result type.
        // Parameter *names* are not part of a contract signature.
        if (requirement.equals(offered)) {
            var proof = assertDoesNotThrow(
                    () -> ActorContractSignatureWitness.verify("pkg", units), diagnostic);
            var methods = proof.actors().get(
                    new ActorContractSignatureWitness.ActorKey("pkg","billing","Worker"));
            assertEquals(List.of(new ActorContractSignatureWitness.MethodProof(
                    "actor.atto","contract.atto","method.atto","WorkerApi","ping",
                    requirement.args().size())), methods, diagnostic);
        } else {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> ActorContractSignatureWitness.verify("pkg", units), diagnostic);
            assertTrue(failure.getMessage().contains("signature mismatch")
                    || failure.getMessage().contains("missing actor contract implementation"),
                    failure::getMessage);
        }
    }
    @Test void exhaustiveOrderedScalarParametersZeroOneAndTwo() {
        List<Signature> signatures = new ArrayList<>();
        signatures.add(new Signature(List.of(),"int"));
        for (Arg a : DOMAIN) {
            signatures.add(new Signature(List.of(a),"int"));
            for (Arg b : DOMAIN) signatures.add(new Signature(List.of(a,b),"int"));
        }
        var contracts = signatures.stream().map(ActorContractSignatureDifferentialTest::contract).toList();
        var methods = signatures.stream().map(ActorContractSignatureDifferentialTest::method).toList();
        int pairs = 0, matches = 0;
        for (int i = 0; i < signatures.size(); i++) {
            for (int j = 0; j < signatures.size(); j++) {
                compare(signatures.get(i), signatures.get(j), contracts.get(i), methods.get(j));
                pairs++;
                if (i == j) matches++;
            }
        }
        assertEquals(441,pairs);
        assertEquals(21,matches);
    }
    @Test void exhaustiveReturnTypesAtZeroAndTwoParameters() {
        int pairs = 0;
        for (var args : List.of(List.<Arg>of(), List.of(DOMAIN.get(0), DOMAIN.get(3)))) {
            for (String expected : List.of("int","bool","void")) {
                for (String actual : List.of("int","bool","void")) {
                    var r = new Signature(args, expected);
                    var m = new Signature(args, actual);
                    compare(r,m,contract(r),method(m));
                    pairs++;
                }
            }
        }
        assertEquals(18,pairs);
    }
    @Test void validSignatureCannotUnlockPublicBinderOrTypeChecker() {
        var s = new Signature(List.of(),"int");
        var c = contract(s);
        var m = method(s);
        var units = sources(c,m);
        assertEquals(1,ActorContractSignatureWitness.verify("pkg",units).actors().size());
        var failure = assertThrows(IllegalArgumentException.class,
                () -> ActorReceiverBinder.bindSourceSet("pkg",units));
        assertTrue(failure.getMessage().contains("ACTOR_CONTRACT_WITNESS_UNSUPPORTED"));
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(c));
    }
}
