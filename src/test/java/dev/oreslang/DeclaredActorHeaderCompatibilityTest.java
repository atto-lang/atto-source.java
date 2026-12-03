package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.ActorContractSignatureWitness;
import dev.oreslang.types.ActorReceiverBinder;
import dev.oreslang.types.TypeChecker;
import java.util.Map;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class DeclaredActorHeaderCompatibilityTest {
    private static Ast.Program strict(String source) {
        return Parser.parseStrictAtto("use namespace workers; " + source);
    }
    private static Ast.Decl first(Ast.Program p) {
        return p.modules().getFirst().declarations().getFirst();
    }
    @Test void canonicalVisibilityAndNominalContract() {
        for (String prefix : List.of("declare actor", "declare private actor", "declare pub actor")) {
            var node = assertInstanceOf(Ast.StandaloneActorDecl.class,
                    first(strict(prefix + " Worker implements WorkerApi;")));
            assertEquals(prefix.contains("pub") ? Ast.Visibility.PUBLIC : Ast.Visibility.PRIVATE,
                    node.visibility());
            assertEquals("Worker", node.name());
            assertNull(node.receiverName());
            assertEquals(List.of("WorkerApi"), node.implementedContracts().stream().map(Ast.TypeRef::name).toList());
        }
    }
    @Test void legacyBodyFreeDefineIsStrictlyRejectedButLegacyParserRetained() {
        for (String source : List.of("define actor Worker;", "pub define actor Worker implements WorkerApi;",
                "define actor Worker as worker;")) {
            var err = assertThrows(IllegalArgumentException.class, () -> strict(source), source);
            assertTrue(err.getMessage().contains("ACTOR_BODY_FREE_USE_DECLARE"), err::getMessage);
            assertInstanceOf(Ast.StandaloneActorDecl.class, first(Parser.parse(source)));
        }
    }
    @Test void malformedAndUnsupportedHeadersFailClosed() {
        for (String source : List.of("pub declare actor Worker;", "declare pub actor Worker",
                "declare actor Worker<T>;", "declare actor Worker extends Parent;",
                "declare actor Worker implements Api<int>;", "declare actor Worker implements Api, Api;",
                "declare actor Worker receives int;", "declare actor Worker as end")) {
            assertThrows(IllegalArgumentException.class, () -> strict(source), source);
        }
    }
    @Test void inlineDefinitionRemainsDistinct() {
        assertInstanceOf(Ast.ClassDecl.class, first(strict("define actor Worker as end")));
    }
    @Test void ordinaryForwardTypeStillWorks() {
        assertDoesNotThrow(() -> Parser.parse("declare type Count; define type Count = int;"));
    }
    @Test void canonicalHeaderBindsStaticSignatureButNeverExecutableAuthority() {
        var actor = strict("declare pub actor Worker implements WorkerApi;");
        var contract = strict("define pub contract WorkerApi for actor as mtd ping(int x): int; end");
        var method = strict("pub mtd (Worker self) ping(int y): int { return y; }");
        var units = Map.of("actor.atto",actor,"contract.atto",contract,"method.atto",method);
        assertEquals(1,ActorContractSignatureWitness.verify("pkg",units).actors().size());
        assertThrows(IllegalArgumentException.class, () -> ActorReceiverBinder.bindSourceSet("pkg",units));
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(actor));
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(method));
    }
}
