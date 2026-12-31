package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.OresLanguage;
import dev.oreslang.compiler.OresCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Sealed actor state executed by real source actors (atto-spec chapter 05, "State confinement"). */
@Timeout(60)
final class SealedActorStateGuestTest {
    @TempDir Path temp;

    /** An actor whose receive body is {@code turn} and which owns count, open and the constant step. */
    private static String actor(String turn) {
        return """
                define actor Counter as
                  state {
                    let int count: 5
                    let bool open: true
                    val int step: 10
                  }
                  receive(ActorMail<int> mail): void {
                    %s
                    return;
                  }
                  total(): int {
                    return self.handle_state(critical-read |s| -> s.count + s.step);
                  }
                end
                pub routine main(): void { return; }
                """.formatted(turn);
    }

    private static final String COUNTING = """
            self.handle_state(critical-write |s| -> {
              val int before = s.count;
              if s.open { s.count = before + mail.value; } else { s.count = 0; } fi
              s.open = s.count < 100;
            });
            val seen = self.total();
            self.send(seen);
            """;

    private static long next(ActorRuntime.ActorRef<Object> ref) throws Exception {
        var step = ref.outputs().next().get(10, TimeUnit.SECONDS);
        assertFalse(step.done());
        return assertInstanceOf(Long.class, step.value().value());
    }

    @Test
    void acceptedMessagesUpdateOnlyTheReceivingActorsState() throws Exception {
        Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        ActorRuntime.ActorRef<Object> first = null, second = null;
        try {
            context.eval(Source.newBuilder(OresLanguage.ID, actor(COUNTING), "sealed.atto").buildLiteral());
            context.enter();
            ActorRuntime actors;
            ActorRuntime.ActorCodeExecutor code;
            try {
                OresContext runtime = OresContext.get(null);
                actors = runtime.actors();
                code = runtime.sourceActorExecutor("sealed.atto");
            } finally {
                context.leave();
            }
            long idle = actors.actorMemoryBytes();
            first = actors.spawnCodeActor(ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), code, "Counter");
            first.ready().get(10, TimeUnit.SECONDS);
            assertEquals(idle + 32, actors.actorMemoryBytes(), "bitmap word + three fields, in the actor heap");
            second = actors.spawnCodeActor(ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), code, "Counter");
            second.ready().get(10, TimeUnit.SECONDS);

            first.send(1L);
            assertEquals(16L, next(first), "5 + 1, plus the constant step");
            first.send(2L);
            assertEquals(18L, next(first), "the second message sees the first one's write");
            second.send(100L);
            assertEquals(115L, next(second), "another instance starts from its own initial state");
            second.send(1L);
            assertEquals(10L, next(second), "the bool written by the last turn selects the other branch");
            first.send(1L);
            assertEquals(19L, next(first));

            first.stop();
            second.stop();
            assertTrue(first.awaitTermination(10, TimeUnit.SECONDS));
            assertTrue(second.awaitTermination(10, TimeUnit.SECONDS));
            assertEquals(idle, actors.actorMemoryBytes(), "stopping refunds the state");
        } finally {
            if (first != null) first.stop();
            if (second != null) second.stop();
            context.close(true);
        }
    }

    private static void refused(String turn, String reason) {
        assertDoesNotThrow(() -> OresCompiler.analyze(dev.oreslang.parser.Parser.parse(actor(COUNTING))), "control");
        var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.analyze(dev.oreslang.parser.Parser.parse(actor(turn))), turn);
        assertTrue(failure.getMessage().contains(reason), turn + "\n" + failure.getMessage());
    }

    @Test
    void stateIsReachableOnlyThroughAGuard() {
        refused("val x = self.count;", "is reachable only through");
        refused("self.count = 1;", "count");
        refused("val me = self; val x = me.count;", "is reachable only through");
        refused("self.handle_state(critical-write |s| -> { self.count = 1; });", "ACTOR_STATE_GUARD");
        refused("self.handle_state(critical-read |s| -> s.missing);", "missing");
        refused("self.handle_state(critical |s| -> { s.count = 1; });", "handle_state");
        refused("self.handle_state(|mut s| -> { s.count = 1; });", "ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED");
    }

    @Test
    void readGuardsAndConstantsCannotBeWritten() {
        refused("self.handle_state(critical-read |s| -> { s.count = 1; });", "critical-read cannot assign");
        refused("self.handle_state(critical-read |s| -> { if s.open { s.count = 1; } fi });", "critical-read cannot assign");
        refused("self.handle_state(critical-write |s| -> { s.step = 1; });", "step");
        refused("self.handle_state(critical-write |s| -> { s.open = 1; });", "");
    }

    @Test
    void theStateViewCannotEscapeSuspendOrNest() {
        refused("val leak = self.handle_state(critical-read |s| -> s);", "cannot leave its guard");
        refused("self.handle_state(critical-write |s| -> { val t = s; });", "cannot leave its guard");
        refused("self.handle_state(critical-write |s| -> { val f = || -> s.count; });", "ACTOR_STATE_GUARD");
        refused("self.handle_state(critical-write |s| -> { s.count = self.total(); });", "ACTOR_STATE_GUARD");
        refused("self.handle_state(critical-write |s| -> { self.send(s.count); });", "ACTOR_STATE_GUARD");
        refused("self.handle_state(critical-write |s| -> { return; });", "ACTOR_STATE_GUARD");
        refused("self.handle_state(critical-write |s| -> { while s.open { s.count = 1; } });", "ACTOR_STATE_GUARD");
        refused("self.handle_state(critical-write |s| -> { val int s = 1; });", "cannot reuse the guard name");
        refused("self.handle_state(critical-write |s| -> { self.handle_state(critical-read |t| -> t.count); });",
                "ACTOR_STATE_GUARD");
        refused("let int out = 0; self.handle_state(critical-write |s| -> { out = s.count; });",
                "only its state fields and its own locals");
        refused("val x = self.handle_state(critical-write |s| -> s.count);", "only critical-read");
        refused("val f = || -> self.handle_state(critical-read |s| -> s.count);", "inside a closure or task");
    }

    @Test
    void aGuardNeedsADeclaredStateContainer() {
        var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.analyze(dev.oreslang.parser.Parser.parse("""
                define actor Empty as
                  receive(ActorMail<int> mail): void {
                    self.handle_state(critical-write |s| -> { s.count = 1; });
                    return;
                  }
                end
                """)));
        assertTrue(failure.getMessage().contains("is not an actor with state fields"), failure::getMessage);
    }

    @Test
    void anImportedActorKeepsItsStateSealed() throws Exception {
        Files.writeString(temp.resolve("counter.atto"),
                actor(COUNTING).replace("define actor", "pub define actor").replace("pub routine main(): void { return; }", ""));
        Path entry = temp.resolve("main.atto");
        String program = """
                import actor Counter from "./counter.atto";
                pub routine main(): void {
                  val counter = spawn Counter();
                  %s
                  return;
                }
                """;
        Files.writeString(entry, program.formatted("counter.send(1);"));
        assertFalse(LinkedProgramRunner.validate(entry).units().isEmpty());
        Files.writeString(entry, program.formatted("val x = counter.count;"));
        assertThrows(RuntimeException.class, () -> LinkedProgramRunner.validate(entry));
    }
}
