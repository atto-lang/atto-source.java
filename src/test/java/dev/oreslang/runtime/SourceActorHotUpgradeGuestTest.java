package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real .atto guest hot upgrade, end to end: two code units linked into one
 * context share one ActorRuntime; a Counter spawned from v1 is upgraded in
 * place to v2 (ActorUpgrade.sourceCheckpoint) and keeps its state, its ref
 * and its mailbox, while new mail runs v2's receive.
 */
@Timeout(60)
final class SourceActorHotUpgradeGuestTest {
    private static final String V1 = """
            define actor Counter as
              let int count;

              on_start(): void {
                self.count = 5;
                return;
              }

              receive(ActorMail<int> mail): void {
                self.count = self.count + mail.value;
                self.send(self.count);
                return;
              }
            end

            pub routine main(): void {
              return;
            }
            """;

    private static final String V2 = """
            define actor Counter as
              let int count;

              on_start(): void {
                self.count = 999;
                return;
              }

              receive(ActorMail<int> mail): void {
                self.count = self.count + mail.value + 100;
                self.send(self.count);
                return;
              }
            end

            pub routine main(): void {
              return;
            }
            """;

    /** Same state, same message type; v2 adds a field, so its schema differs. */
    private static final String V2_NEW_FIELD = """
            define actor Counter as
              let int count;
              let int seen;

              on_start(): void {
                self.count = 0;
                self.seen = 0;
                return;
              }

              receive(ActorMail<int> mail): void {
                self.count = self.count + mail.value;
                self.send(self.count);
                return;
              }
            end

            pub routine main(): void {
              return;
            }
            """;

    private static long nextOutput(ActorRuntime.ActorRef<Object> ref) throws Exception {
        var step = ref.outputs().next().get(10, TimeUnit.SECONDS);
        assertFalse(step.done(), "actor output stream ended unexpectedly");
        return assertInstanceOf(Long.class, step.value().value());
    }

    /** Stop the actor and let its carrier leave the guest before closing the context. */
    private static void shutDown(Context context, ActorRuntime.ActorRef<Object> ref) throws Exception {
        try {
            if (ref != null) {
                ref.stop();
                assertTrue(ref.awaitTermination(10, TimeUnit.SECONDS), "actor stopped");
            }
        } finally {
            context.close(true);
        }
    }

    private record Linked(OresContext runtime, ActorRuntime.ActorCodeExecutor v1,
                          ActorRuntime.ActorCodeExecutor v2) { }

    private static Linked link(Context context, String v2Source) {
        context.eval(Source.newBuilder(OresLanguage.ID, V1, "counter-v1.atto").buildLiteral());
        context.eval(Source.newBuilder(OresLanguage.ID, v2Source, "counter-v2.atto").buildLiteral());
        context.enter();
        try {
            OresContext runtime = OresContext.get(null);
            assertThrows(IllegalArgumentException.class,
                    () -> runtime.sourceActorExecutor("not-linked.atto"));
            return new Linked(runtime,
                    runtime.sourceActorExecutor("counter-v1.atto"),
                    runtime.sourceActorExecutor("counter-v2.atto"));
        } finally {
            context.leave();
        }
    }

    @Test
    void sourceCounterKeepsItsStateAndRefAcrossAnInPlaceUpgrade() throws Exception {
        Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        ActorRuntime.ActorRef<Object> spawned = null;
        try {
            Linked linked = link(context, V2);
            assertNotNull(linked.v1(), "v1 unit linked");
            assertNotNull(linked.v2(), "v2 unit linked");
            ActorRuntime actors = linked.runtime().actors();

            ActorRuntime.ActorRef<Object> ref = actors.spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), linked.v1(), "Counter");
            spawned = ref;
            ref.ready().get(10, TimeUnit.SECONDS);
            ref.send(1L);
            assertEquals(6L, nextOutput(ref), "v1: 5 + 1");
            ref.send(2L);
            assertEquals(8L, nextOutput(ref), "v1: 6 + 2");

            var v1Identity = linked.v1().upgradeIdentity("Counter");
            var v2Identity = linked.v2().upgradeIdentity("Counter");
            assertNotEquals(v1Identity.codeSha256(), v2Identity.codeSha256());
            assertEquals(v1Identity.stateSchemaSha256(), v2Identity.stateSchemaSha256());
            assertEquals(v1Identity.messageAbiSha256(), v2Identity.messageAbiSha256());
            assertEquals(v1Identity.controlContractSha256(), v2Identity.controlContractSha256());

            ActorUpgrade.Result result = ref.upgrade(ActorUpgrade.sourceCheckpoint(linked.v2()))
                    .get(10, TimeUnit.SECONDS);
            assertEquals(ActorUpgrade.Outcome.COMMITTED, result.outcome(), result::toString);
            assertSame(linked.v2().codeImage(), actors.codeImageFor(ref).orElseThrow());

            ref.send(3L);
            assertEquals(111L, nextOutput(ref), "v2 on restored state: 8 + 3 + 100, not 999 + ...");
            assertTrue(ref.isAlive());
        } finally {
            shutDown(context, spawned);
        }
    }

    @Test
    void aSchemaChangeWithoutAMigratorIsRefusedAndV1KeepsServing() throws Exception {
        Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        ActorRuntime.ActorRef<Object> spawned = null;
        try {
            Linked linked = link(context, V2_NEW_FIELD);
            ActorRuntime.ActorRef<Object> ref = linked.runtime().actors().spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), linked.v1(), "Counter");
            spawned = ref;
            ref.ready().get(10, TimeUnit.SECONDS);

            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> ref.upgrade(ActorUpgrade.sourceCheckpoint(linked.v2())));
            assertTrue(refused.getMessage().contains("state schema"), refused::getMessage);

            ref.send(4L);
            assertEquals(9L, nextOutput(ref), "v1 still serving: 5 + 4");
        } finally {
            shutDown(context, spawned);
        }
    }
}
