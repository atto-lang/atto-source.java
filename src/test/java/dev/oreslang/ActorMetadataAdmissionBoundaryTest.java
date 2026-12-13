package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.ActorContractSignatureWitness;
import dev.oreslang.types.ActorReceiverBinder;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;

final class ActorMetadataAdmissionBoundaryTest {
    private static final String ACTOR = "declare pub actor Worker implements WorkerApi;";
    private static final String CONTRACT = "define pub contract WorkerApi for actor as\n mtd ping(int x): int;\nend";
    private static final String METHOD = "pub mtd (Worker self) ping(int y): int { return y; }";
    private static final String MAIN = "pub fnc main(): int { return 42; }";
    private static Ast.Program parse(String text) {
        return Parser.parse("use namespace billing;\n" + text + "\n");
    }
    private static void deny(Ast.Program program, Consumer<Ast.Program> checker, String diagnostic) {
        var failure = assertThrows(IllegalArgumentException.class, () -> checker.accept(program));
        assertTrue(failure.getMessage().contains(diagnostic), failure.getMessage());
    }
    private static void denyAll(Consumer<Ast.Program> checker) {
        // Parse outside assertions so syntax rejection cannot masquerade as a type gate.
        deny(parse(ACTOR + "\n" + MAIN), checker, "ACTOR_CONTRACT_WITNESS_UNSUPPORTED");
        deny(parse(CONTRACT + "\n" + MAIN), checker, "ACTOR_CONTRACT_WITNESS_UNSUPPORTED");
        deny(parse("declare pub actor Worker;\n" + MAIN), checker, "STANDALONE_ACTOR_LOWERING_UNSUPPORTED");
        deny(parse("declare pub actor Worker;\n" + METHOD + "\n" + MAIN), checker,
                "STANDALONE_ACTOR_LOWERING_UNSUPPORTED");
        deny(Parser.parseAttachedStateAudit("use namespace billing;\ndeclare pub actor Worker;\ndefine state on actor Worker as { let int x: 5; }\n" + MAIN), checker, "ATTACHED_STATE_LOWERING_UNSUPPORTED");
        assertDoesNotThrow(() -> checker.accept(parse(MAIN)));
    }
    @Test void nominalSnapshotMustNotPublishUncheckedActorMetadata() {
        denyAll(TypeChecker::checkTypesAndSnapshotPublicNominals);
    }
    @Test void linkedFunctionCheckerMustNotSilentlyDiscardActorMetadata() {
        denyAll(program -> TypeChecker.checkTypesWithLinkedFunctions(program, Map.of()));
    }
    @Test void ordinaryTypeCheckerContinuesToRejectActorMetadata() {
        denyAll(TypeChecker::check);
    }
    @Test void successfulWitnessCannotUpgradeTheSourceSetIntoExecutableAdmission() {
        var units = Map.of("actor.atto", parse(ACTOR), "contract.atto", parse(CONTRACT),
                "method.atto", parse(METHOD.replace("return y;", "return true;")));
        var proof = ActorContractSignatureWitness.verify("pkg", units);
        assertEquals(1, proof.actors().size());
        assertEquals(1, proof.actors().values().iterator().next().size());
        var denied = assertThrows(IllegalArgumentException.class,
                () -> ActorReceiverBinder.bindSourceSet("pkg", units));
        assertTrue(denied.getMessage().contains("ACTOR_CONTRACT_WITNESS_UNSUPPORTED"), denied.getMessage());
        deny(parse(ACTOR + "\n" + CONTRACT + "\n" + METHOD + "\n" + MAIN), TypeChecker::check,
                "ACTOR_CONTRACT_WITNESS_UNSUPPORTED");
        deny(parse(ACTOR + "\n" + CONTRACT + "\n" + METHOD + "\n" + MAIN), TypeChecker::checkTypesAndSnapshotPublicNominals,
                "ACTOR_CONTRACT_WITNESS_UNSUPPORTED");
        deny(parse(ACTOR + "\n" + CONTRACT + "\n" + METHOD + "\n" + MAIN),
                p -> TypeChecker.checkTypesWithLinkedFunctions(p, Map.of()),
                "ACTOR_CONTRACT_WITNESS_UNSUPPORTED");
    }
}
