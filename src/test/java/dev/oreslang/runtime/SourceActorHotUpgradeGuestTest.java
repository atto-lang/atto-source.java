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
 * place to v2 (ActorUpgrade.source_checkpoint) and keeps its state, its ref
 * and its mailbox, while new mail runs v2's receive.
 */
@Timeout(60)
final class SourceActorHotUpgradeGuestTest {
    private static final String V1 = """
            define serial actor Counter as
              state { let int count; }

              on_start(): void {
                self.handle_state(critical-write |s| -> { s.count = 5; });
                return;
              }

              receive(ActorMail<int> mail): void {
                self.handle_state(critical-write |s| -> { s.count = s.count + mail.value; });
                self.send(self.handle_state(critical-read |s| -> s.count));
                return;
              }
            end

            pub routine main(): void {
              return;
            }
            """;

    private static final String V2 = """
            define serial actor Counter as
              state { let int count; }

              on_start(): void {
                self.handle_state(critical-write |s| -> { s.count = 999; });
                return;
              }

              receive(ActorMail<int> mail): void {
                self.handle_state(critical-write |s| -> { s.count = s.count + mail.value + 100; });
                self.send(self.handle_state(critical-read |s| -> s.count));
                return;
              }
            end

            pub routine main(): void {
              return;
            }
            """;

    /** Same state, same message type; v2 adds a field, so its schema differs. */
    private static final String V2_NEW_FIELD = """
            define serial actor Counter as
              state {
                let int count;
                let int seen;
              }

              on_start(): void {
                self.handle_state(critical-write |s| -> { s.count = 0; });
                self.handle_state(critical-write |s| -> { s.seen = 0; });
                return;
              }

              receive(ActorMail<int> mail): void {
                self.handle_state(critical-write |s| -> { s.count = s.count + mail.value; });
                self.send(self.handle_state(critical-read |s| -> s.count));
                return;
              }
            end

            pub routine main(): void {
              return;
            }
            """;

    /** v2 adds a constant-initialized field and reports both: a derived migration. */
    private static final String V2_CONSTANT_FIELD = """
            define serial actor Counter as
              state {
                let int count;
                let int bonus = 1000;
              }

              on_start(): void {
                self.handle_state(critical-write |s| -> { s.count = 999; });
                return;
              }

              receive(ActorMail<int> mail): void {
                self.handle_state(critical-write |s| -> { s.count = s.count + mail.value; });
                self.send(self.handle_state(critical-read |s| -> s.count) + self.handle_state(critical-read |s| -> s.bonus));
                return;
              }
            end

            pub routine main(): void {
              return;
            }
            """;

    /** Each of these v2 schema changes needs more than a derived migration. */
    private static final String[][] REFUSED_SCHEMA_CHANGES = {
            {"non-constant initializer", """
                    define serial actor Counter as
                      state {
                        let int count = 0;
                        let int bonus;
                      }
                      on_start(): void {
                        val int computed = 500 + 500;
                        self.handle_state(critical-write |s| -> { s.bonus = computed; });
                        return;
                      }
                      receive(ActorMail<int> mail): void {
                        self.handle_state(critical-write |s| -> { s.count = s.count + mail.value; });
                        self.send(self.handle_state(critical-read |s| -> s.count));
                        return;
                      }
                    end
                    pub routine main(): void { return; }
                    """, "compile-time constant initializer"},
            {"new field assigned by on_start", V2_CONSTANT_FIELD.replace("s.count = 999;", "s.bonus = 7;"),
                    "on_start assigns it"},
            {"new field assigned by a method on_start calls", V2_CONSTANT_FIELD
                    .replace("self.handle_state(critical-write |s| -> { s.count = 999; });", "self.prepare();")
                    .replace("  receive(", "  prepare(): void {\n    self.handle_state(critical-write |s| -> { s.bonus = 7; });\n    return;\n  }\n\n  receive("),
                    "on_start assigns it"},
            {"new sealed field assigned by on_start", """
                    define serial actor Counter as
                      state { let int count: 0; let int bonus: 5; }
                      on_start(): void {
                        self.handle_state(critical-write |s| -> { s.bonus = 7; });
                        return;
                      }
                      receive(ActorMail<int> mail): void {
                        self.handle_state(critical-write |s| -> { s.count = s.count + mail.value + s.bonus; });
                        self.send(self.handle_state(critical-read |s| -> s.count));
                        return;
                      }
                    end
                    pub routine main(): void { return; }
                    """, "on_start assigns it"},
            {"removed field", """
                    define serial actor Counter as
                      state { let int total; }
                      on_start(): void {
                        self.handle_state(critical-write |s| -> { s.total = 0; });
                        return;
                      }
                      receive(ActorMail<int> mail): void {
                        self.handle_state(critical-write |s| -> { s.total = s.total + mail.value; });
                        self.send(self.handle_state(critical-read |s| -> s.total));
                        return;
                      }
                    end
                    pub routine main(): void { return; }
                    """, "removed field count"},
            {"retyped field", """
                    define serial actor Counter as
                      state { let bool count; }
                      on_start(): void {
                        self.handle_state(critical-write |s| -> { s.count = false; });
                        return;
                      }
                      receive(ActorMail<int> mail): void {
                        self.send(mail.value);
                        return;
                      }
                    end
                    pub routine main(): void { return; }
                    """, "retyped int -> bool"}};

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
        return link(context, V1, v2Source);
    }

    private static Linked link(Context context, String v1Source, String v2Source) {
        context.eval(Source.newBuilder(OresLanguage.ID, v1Source, "counter-v1.atto").buildLiteral());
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

            ActorUpgrade.Result result = ref.upgrade(ActorUpgrade.source_checkpoint(linked.v2()))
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

    /** Atto-spec chapter 18: what the failed receive wrote is undone, on the new code too. */
    @Test
    void anActorThatFailsAfterItsUpgradeRestartsFromItsLastCommittedState() throws Exception {
        String fails = "if mail.value == 3 do throw! new Error(\"three\"); fi\n    self.send(";
        for (String v1 : new String[] {V1, SEALED}) {
            String v2 = v1.replace("self.send(", fails);
            assertNotEquals(v1, v2);
            Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
            ActorRuntime.ActorRef<Object> ref = null;
            try {
                Linked linked = link(context, v1, v2);
                ref = linked.runtime().actors().spawnProgramActor(ActorRuntime.ActorKind.SHARED, linked.v1(), "Counter",
                        java.util.List.of(), java.util.Map.of());
                ref.send(1L);
                long first = nextOutput(ref);
                ActorUpgrade.Result result = ref.upgrade(ActorUpgrade.source_checkpoint(linked.v2()))
                        .get(10, TimeUnit.SECONDS);
                assertEquals(ActorUpgrade.Outcome.COMMITTED, result.outcome(), result::toString);
                ref.send(3L);
                ref.send(1L);
                assertEquals(v1.equals(V1) ? first + 1 : first + 101, nextOutput(ref), "the 3 is undone");
            } finally {
                shutDown(context, ref);
            }
        }
    }

    @Test
    void aConstantInitializedNewFieldMigratesAndCarriesTheOldState() throws Exception {
        Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        ActorRuntime.ActorRef<Object> spawned = null;
        try {
            Linked linked = link(context, V2_CONSTANT_FIELD);
            var v1 = linked.v1().upgradeIdentity("Counter");
            var v2 = linked.v2().upgradeIdentity("Counter");
            assertEquals("atto.actor.state.v1|Counter|0:count:int:mut|", v1.stateDescriptor(),
                    "LLVM-identical state_schema_canonical");
            assertEquals("atto.actor.state.v1|Counter|0:count:int:mut|1:bonus:int:mut|", v2.stateDescriptor());
            assertEquals(java.util.Set.of("bonus"), v2.constantInitializedFields());
            assertNotEquals(v1.stateSchemaSha256(), v2.stateSchemaSha256());

            ActorRuntime.ActorRef<Object> ref = linked.runtime().actors().spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), linked.v1(), "Counter");
            spawned = ref;
            ref.ready().get(10, TimeUnit.SECONDS);
            ref.send(2L);
            assertEquals(7L, nextOutput(ref), "v1: 5 + 2");

            ActorUpgrade.Result result = ref.upgrade(ActorUpgrade.source_checkpoint(linked.v2()))
                    .get(10, TimeUnit.SECONDS);
            assertEquals(ActorUpgrade.Outcome.COMMITTED, result.outcome(), result::toString);

            ref.send(3L);
            assertEquals(1010L, nextOutput(ref), "carried count 7 + 3, plus initialized bonus 1000");
        } finally {
            shutDown(context, spawned);
        }
    }

    /** A message class that holds another class, in the unit that both actor versions import. */
    private static final String PAYMENTS = """
            define pub class Money as
              pub val int amount;
              pub val int scale;
            end

            define enum Method { Card { digits: int }, Cash }

            define pub class Pair<T> as
              pub val T first;
              pub val T second;
            end

            define pub class Payment as
              pub val int id;
              pub val Money price;
              pub val Method paid_by;
              pub val Pair<int> range;
              pub val Option<Payment> refund;
            end
            """;

    private static String cashier(String payments, String body) {
        return """
                import class Payment from './%s';
                define serial actor Counter as
                  state { let int count = 5; }
                  receive(ActorMail<Payment> mail): void {
                    %s
                    return;
                  }
                end
                pub routine main(): void { return; }
                """.formatted(payments, body);
    }

    /**
     * atto-cbc21 HU18: every type name is unchanged, but the new code would read a
     * queued Payment as another shape, so the two must not count as the same type.
     * HU19: comments, method bodies and an equal copy of the types make no difference.
     */
    @Test
    void messageTypesAreComparedByDefinitionNotByName() throws Exception {
        record Case(String payments, boolean same) { }
        for (Case each : new Case[]{
                new Case("// A comment.\n" + PAYMENTS, true),
                new Case(PAYMENTS.replace("pub val int scale;", "pub val int cents;"), false),
                new Case(PAYMENTS.replace("pub val int scale;", "pub val String scale;"), false),
                new Case(PAYMENTS.replace("pub val int scale;", "pub let int scale;"), false),
                new Case(PAYMENTS.replace("  pub val int scale;\n", ""), false),
                new Case(PAYMENTS.replace("digits: int", "digits: String"), false),
                new Case(PAYMENTS.replace(", Cash }", ", Cash, Voucher }"), false),
                new Case(PAYMENTS.replace("pub val T second;", "pub val Option<T> second;"), false),
                new Case(PAYMENTS.replace("Pair<int> range", "Pair<bool> range"), false),
                new Case(PAYMENTS.replace("Option<Payment> refund", "Option<Money> refund"), false)}) {
            assertNotEquals(PAYMENTS, each.payments());
            Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
            ActorRuntime.ActorRef<Object> spawned = null;
            try {
                context.eval(Source.newBuilder(OresLanguage.ID, PAYMENTS, "payments-v1.atto").buildLiteral());
                context.eval(Source.newBuilder(OresLanguage.ID, each.payments(), "payments-v2.atto").buildLiteral());
                Linked linked = link(context, cashier("payments-v1.atto", ""), cashier("payments-v2.atto", "val int unused = 1;"));
                ActorRuntime.ActorRef<Object> ref = linked.runtime().actors().spawnCodeActor(
                        ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), linked.v1(), "Counter");
                spawned = ref;
                ref.ready().get(10, TimeUnit.SECONDS);
                assertEquals(each.same(), linked.v1().upgradeIdentity("Counter").messageAbiSha256()
                        .equals(linked.v2().upgradeIdentity("Counter").messageAbiSha256()), each.payments());
                assertEquals(ActorUpgrade.Outcome.COMMITTED,
                        ref.upgrade(ActorUpgrade.source_checkpoint(linked.v2())).get(10, TimeUnit.SECONDS).outcome());
            } finally {
                shutDown(context, spawned);
            }
        }
    }

    /** The same field in the spec's sealed form (atto-spec chapter 05); adds 100 per message. */
    private static final String SEALED = """
            define serial actor Counter as
              state {
                let int count: 0
              }

              receive(ActorMail<int> mail): void {
                self.handle_state(critical-write |s| -> { s.count = s.count + mail.value + 100; });
                self.send(self.handle_state(critical-read |s| -> s.count));
                return;
              }
            end

            pub routine main(): void {
              return;
            }
            """;

    private static final String SEALED_NEW_FIELD = SEALED
            .replace("let int count: 0", "let int count: 0\n    let int bonus: 1000")
            .replace("-> s.count)", "-> s.count + s.bonus)");

    /** How a field is declared is not part of its identity, as on LLVM. */
    @Test
    void sealedStateHasTheSourceFieldNamesAndCarriesAcrossUpgrades() throws Exception {
        record Step(String from, String to, boolean sameSchema, long before, long after) { }
        for (Step step : new Step[]{
                new Step(V1, SEALED, true, 6, 107),                      // 5 + 1, then + 1 + 100
                new Step(SEALED, V1, true, 101, 102),
                new Step(SEALED, SEALED_NEW_FIELD, false, 101, 1202),    // 101 + 1 + 100, plus bonus 1000
                new Step(V1, SEALED_NEW_FIELD, false, 6, 1107)}) {
            Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
            ActorRuntime.ActorRef<Object> spawned = null;
            try {
                Linked linked = link(context, step.from(), step.to());
                var v1 = linked.v1().upgradeIdentity("Counter");
                assertEquals("atto.actor.state.v1|Counter|0:count:int:mut|", v1.stateDescriptor());
                assertEquals(step.sameSchema(),
                        v1.stateSchemaSha256().equals(linked.v2().upgradeIdentity("Counter").stateSchemaSha256()));
                ActorRuntime.ActorRef<Object> ref = linked.runtime().actors().spawnCodeActor(
                        ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), linked.v1(), "Counter");
                spawned = ref;
                ref.ready().get(10, TimeUnit.SECONDS);
                ref.send(1L);
                assertEquals(step.before(), nextOutput(ref), step::toString);
                assertEquals(ActorUpgrade.Outcome.COMMITTED,
                        ref.upgrade(ActorUpgrade.source_checkpoint(linked.v2())).get(10, TimeUnit.SECONDS).outcome());
                ref.send(1L);
                assertEquals(step.after(), nextOutput(ref), step::toString);
            } finally {
                shutDown(context, spawned);
            }
        }
    }

    /** atto-cbc21 HU19: reordered fields, a comment and a new method body leave every field where its name says. */
    @Test
    void reorderedStateFieldsAreCarriedByName() throws Exception {
        String v1 = """
                define serial actor Counter as
                  state {
                    let int count: 5
                    let int bonus: 1000
                  }
                  receive(ActorMail<int> mail): void {
                    self.handle_state(critical-write |s| -> { s.count = s.count + mail.value; });
                    self.send(self.handle_state(critical-read |s| -> s.count * 10000 + s.bonus));
                    return;
                  }
                end
                pub routine main(): void { return; }
                """;
        String v2 = "// Fields in another order.\n" + v1.replace("    let int count: 5\n    let int bonus: 1000",
                "    let int bonus: 1\n    let int count: 2").replace("s.count + mail.value", "s.count + mail.value * 2");
        Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        ActorRuntime.ActorRef<Object> spawned = null;
        try {
            Linked linked = link(context, v1, v2);
            assertEquals("atto.actor.state.v1|Counter|0:bonus:int:mut|1:count:int:mut|",
                    linked.v2().upgradeIdentity("Counter").stateDescriptor());
            ActorRuntime.ActorRef<Object> ref = linked.runtime().actors().spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), linked.v1(), "Counter");
            spawned = ref;
            ref.ready().get(10, TimeUnit.SECONDS);
            ref.send(1L);
            assertEquals(61000L, nextOutput(ref), "v1: count 5 + 1, bonus 1000");
            assertEquals(ActorUpgrade.Outcome.COMMITTED,
                    ref.upgrade(ActorUpgrade.source_checkpoint(linked.v2())).get(10, TimeUnit.SECONDS).outcome());
            ref.send(1L);
            assertEquals(81000L, nextOutput(ref), "v2: count 6 + 2, bonus still 1000");
        } finally {
            shutDown(context, spawned);
        }
    }

    /** Golden case 2: a let -> val flip changes the descriptor but still carries. */
    private static final String V2_FLIPPED_MUTABILITY = """
            define serial actor Counter as
              state { val int count = 0; }

              receive(ActorMail<int> mail): void {
                self.send(self.handle_state(critical-read |s| -> s.count) + mail.value);
                return;
              }
            end

            pub routine main(): void {
              return;
            }
            """;

    /** Golden case 8: the actor type is gone from the candidate. */
    private static final String V2_OTHER_ACTOR_TYPE = """
            define serial actor Gauge as
              state { let int count; }

              on_start(): void {
                self.handle_state(critical-write |s| -> { s.count = 0; });
                return;
              }

              receive(ActorMail<int> mail): void {
                self.send(mail.value);
                return;
              }
            end

            pub routine main(): void {
              return;
            }
            """;

    @Test
    void aMutabilityFlipChangesTheDescriptorButCarriesTheField() throws Exception {
        Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        ActorRuntime.ActorRef<Object> spawned = null;
        try {
            Linked linked = link(context, V2_FLIPPED_MUTABILITY);
            assertEquals("atto.actor.state.v1|Counter|0:count:int:let|",
                    linked.v2().upgradeIdentity("Counter").stateDescriptor());
            ActorRuntime.ActorRef<Object> ref = linked.runtime().actors().spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), linked.v1(), "Counter");
            spawned = ref;
            ref.ready().get(10, TimeUnit.SECONDS);
            ref.send(4L);
            assertEquals(9L, nextOutput(ref), "v1: 5 + 4");
            assertEquals(ActorUpgrade.Outcome.COMMITTED,
                    ref.upgrade(ActorUpgrade.source_checkpoint(linked.v2())).get(10, TimeUnit.SECONDS).outcome());
            ref.send(1L);
            assertEquals(10L, nextOutput(ref), "carried count 9 + 1");
        } finally {
            shutDown(context, spawned);
        }
    }

    @Test
    void aCandidateWithoutTheActorTypeIsRefusedAndV1KeepsServing() throws Exception {
        Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        ActorRuntime.ActorRef<Object> spawned = null;
        try {
            Linked linked = link(context, V2_OTHER_ACTOR_TYPE);
            ActorRuntime.ActorRef<Object> ref = linked.runtime().actors().spawnCodeActor(
                    ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), linked.v1(), "Counter");
            spawned = ref;
            ref.ready().get(10, TimeUnit.SECONDS);
            assertThrows(RuntimeException.class,
                    () -> ref.upgrade(ActorUpgrade.source_checkpoint(linked.v2())));
            ref.send(1L);
            assertEquals(6L, nextOutput(ref), "v1 still serving");
        } finally {
            shutDown(context, spawned);
        }
    }

    @Test
    void crossBackendImageIdsAreFnv1a64OfLlvmCanonicalStrings() throws Exception {
        assertEquals(0xcbf29ce484222325L, ActorRuntime.SourceUpgradeIdentity.fnv1a64(""));
        assertEquals(0xaf63dc4c8601ec8cL, ActorRuntime.SourceUpgradeIdentity.fnv1a64("a"));
        Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
        try {
            Linked linked = link(context, V2);
            var ids = linked.v1().crossBackendImageIds("Counter");
            assertEquals(ActorRuntime.SourceUpgradeIdentity.fnv1a64(
                    "atto.actor.state.v1|Counter|0:count:int:mut|"), ids.stateSchemaId());
            assertEquals(ActorRuntime.SourceUpgradeIdentity.fnv1a64(
                    "atto.actor.protocol.v1|Counter|on_message(int)->void"), ids.protocolId());
            assertEquals(ActorRuntime.SourceUpgradeIdentity.fnv1a64(
                    "atto.actor.control.v1|parent=runtime-root|child=Counter"
                            + "|emits=ready,stopped,panic|accepts=init,stop|restart=new-incarnation"),
                    ids.controlId(), "shared CONTROL id excludes Java-only suffixes");
            assertEquals(ids, linked.v2().crossBackendImageIds("Counter"), "code-only change keeps all three ids");
            assertEquals(ids.stateSchemaId(),
                    linked.v1().upgradeIdentity("Counter").stateSchemaId().orElseThrow());
        } finally {
            shutDown(context, null);
        }
    }

    @Test
    void schemaChangesBeyondADerivedMigrationAreRefusedBeforeTheFreeze() throws Exception {
        for (String[] change : REFUSED_SCHEMA_CHANGES) {
            Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(true).build();
            ActorRuntime.ActorRef<Object> spawned = null;
            try {
                Linked linked = link(context, change[1]);
                ActorRuntime.ActorRef<Object> ref = linked.runtime().actors().spawnCodeActor(
                        ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), linked.v1(), "Counter");
                spawned = ref;
                ref.ready().get(10, TimeUnit.SECONDS);
                IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                        () -> ref.upgrade(ActorUpgrade.source_checkpoint(linked.v2())), change[0]);
                assertTrue(refused.getMessage().contains(change[2]),
                        change[0] + ": " + refused.getMessage());
                ref.send(1L);
                assertEquals(6L, nextOutput(ref), change[0] + ": v1 still serving");
            } finally {
                shutDown(context, spawned);
            }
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
                    () -> ref.upgrade(ActorUpgrade.source_checkpoint(linked.v2())));
            assertTrue(refused.getMessage().contains("state schema"), refused::getMessage);

            ref.send(4L);
            assertEquals(9L, nextOutput(ref), "v1 still serving: 5 + 4");
        } finally {
            shutDown(context, spawned);
        }
    }
}
