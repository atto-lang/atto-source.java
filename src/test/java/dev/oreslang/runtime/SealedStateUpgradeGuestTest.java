package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Hot upgrades of live actors whose hooks declare {@code using state.read} and
 * {@code using state.write}. Their state is in a leased region, not in ordinary
 * fields, and must move between code versions just the same.
 */
@Timeout(120)
final class SealedStateUpgradeGuestTest {
    private static final String MAIN = "\npub routine main(): void { return; }\n";
    private static final String USING = " using state.read, state.write";

    /** Adds {@code step} per message; replies count * 10 plus 1 if ready plus 2 if the label is still "first". */
    private static String counter(String head, String state, String authority, int step) {
        return """
                define %s Counter as
                  %s

                  receive(ActorMail<int> mail): void%s {
                    val int add = mail.value;
                    self.handle_state(critical-write |s| -> {
                      set s.count <- s.count + add + %d;
                      set s.ready <- true;
                    });
                    val int count = self.handle_state(critical-read |s| -> s.count);
                    val bool ready = self.handle_state(critical-read |s| -> s.ready);
                    val String label = self.handle_state(critical-read |s| -> copy!! s.label);
                    val int one = if ready then 1 else 0 fi;
                    val int two = if label eq "first" then 2 else 0 fi;
                    self.send(count * 10 + one + two);
                    return;
                  }
                end
                """.formatted(head, state, authority, step)
                .replace("copy!! ", authority.isEmpty() ? "" : "copy!! ") + MAIN; // only leased state wants the copy spelled out
    }

    /** The same actor, adding in a loop. */
    private static String looping(String source) {
        String changed = source.replaceAll("set s.count <- s.count \\+ add \\+ (\\d+);", "for (let int i = 0; i < add + $1; i++) { s.count = s.count + 1; }");
        assertNotEquals(source, changed);
        return changed;
    }

    private static String form(String source, String name) { return name.equals("loop") ? looping(source) : source; }

    private static String block(String label) {
        return "state { let int count = 0; let bool ready = false; val String label = \"" + label + "\"; }";
    }

    private static ActorRuntime.ActorRef<Object> spawn(AttoActorCohortGuestTest.Host host,
            ActorRuntime.ActorCodeExecutor code) throws Exception {
        ActorRuntime.ActorRef<Object> ref = host.actors.spawnCodeActor(
                ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), code, "Counter");
        host.spawned.add(ref);
        ref.ready().get(30, TimeUnit.SECONDS);
        return ref;
    }

    private static long tell(ActorRuntime.ActorRef<Object> ref, long amount) throws Exception {
        ref.send(amount);
        return AttoActorCohortGuestTest.nextOutput(ref);
    }

    private static ActorUpgrade.Outcome upgrade(ActorRuntime.ActorRef<Object> ref,
            ActorRuntime.ActorCodeExecutor to) throws Exception {
        return ref.upgrade(ActorUpgrade.source_checkpoint(to)).get(30, TimeUnit.SECONDS).outcome();
    }

    /** The label says which version's literal is in the state: a carried one stays "first". */
    @Test void everyFormOfAStateDeclarationCarriesIntoEveryOther() throws Exception {
        record Form(String name, String state, String authority) { }
        List<Form> forms = List.of(new Form("block", block("%s"), ""),
                new Form("using", block("%s"), USING),
                new Form("loop", block("%s"), USING)); // a loop in a guard keeps the state in fields
        try (var host = new AttoActorCohortGuestTest.Host()) {
            for (Form from : forms) for (Form to : forms) {
                String pair = from.name() + "-" + to.name();
                var v1 = host.link(pair + "-1.atto", form(counter("serial actor", from.state().formatted("first"), from.authority(), 0), from.name()));
                var v2 = host.link(pair + "-2.atto", form(counter("serial actor", to.state().formatted("second"), to.authority(), 100), to.name()));
                var before = v1.upgradeIdentity("Counter");
                assertEquals("atto.actor.state.v1|Counter|0:count:int:mut|1:ready:bool:mut|2:label:String:let|",
                        before.stateDescriptor(), pair);
                assertEquals(before.stateSchemaSha256(), v2.upgradeIdentity("Counter").stateSchemaSha256(), pair);
                assertEquals(v1.crossBackendImageIds("Counter"), v2.crossBackendImageIds("Counter"), pair);
                var ref = spawn(host, v1);
                assertEquals(53, tell(ref, 5), pair);
                assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v2), pair);
                assertEquals(1063, tell(ref, 1), pair);
                assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v1), pair);
                assertEquals(1083, tell(ref, 2), pair + " and back");
            }
        }
    }

    /** Actors that are not serial keep their schema, or gain a field with a literal value. */
    @Test void actorsThatAreNotSerialUpgradeToo() throws Exception {
        String v2Source = counter("actor", block("second"), USING, 100);
        String looping = looping(v2Source);
        String v3Source = v2Source.replace("val String label", "let int bonus = 7; val String label")
                .replace("-> s.count)", "-> s.count + s.bonus)");
        assertNotEquals(v2Source, v3Source);
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", counter("actor", block("first"), USING, 0));
            var v2 = host.link("v2.atto", v2Source);
            var v3 = host.link("v3.atto", v3Source);
            var v4 = host.link("v4.atto", looping);
            assertEquals(java.util.Set.of("count", "ready", "bonus", "label"),
                    v3.upgradeIdentity("Counter").constantInitializedFields());
            var ref = spawn(host, v1);
            assertEquals(53, tell(ref, 5));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v2));
            assertEquals(1063, tell(ref, 1));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v3));
            assertEquals(2143, tell(ref, 1), "106 + 1 + 100, plus the new bonus 7");
            ref = spawn(host, v1);
            assertEquals(53, tell(ref, 5));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v4), "a version that loops");
            assertEquals(1063, tell(ref, 1));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v2));
            assertEquals(2083, tell(ref, 2));
        }
    }

    /** A state field without a literal is kept in the owned store, which has no checkpoint yet. */
    @Test void stateWithoutALiteralIsRefusedAndTheActorKeepsRunning() throws Exception {
        String open = """
                define serial actor Counter as
                  state { let int count; }
                  on_start(): void using state.write {
                    val int first = 5;
                    self.handle_state(critical-write |s| -> { set s.count <- first; });
                    return;
                  }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int before = self.handle_state(critical-read |s| -> s.count);
                    val int next = before + mail.value;
                    self.handle_state(critical-write |s| -> { set s.count <- next; });
                    self.send(next);
                    return;
                  }
                end
                """ + MAIN;
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", open);
            var v2 = host.link("v2.atto", open.replace("before + mail.value", "before + mail.value + 100"));
            var ref = spawn(host, v1);
            assertEquals(7, tell(ref, 2));
            try {
                assertNotEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v2));
            } catch (IllegalArgumentException | java.util.concurrent.ExecutionException refused) {
                assertTrue(String.valueOf(refused.getMessage()).contains("hot-upgrade"), refused::toString);
            }
            assertEquals(10, tell(ref, 3), "the old code and state stay in place");
        }
    }

    /** on_start does not run in an upgrade, so a field it sets would keep only its literal. */
    @Test void aNewFieldThatOnStartSetsThroughAGuardIsRefused() throws Exception {
        String v2Source = counter("actor", block("second"), USING, 100)
                .replace("val String label", "let int bonus = 7; val String label")
                .replace("  receive(", """
                          on_start(): void using state.write {
                            self.handle_state(critical-write |state| -> { set state.bonus <- 9; });
                            return;
                          }

                          receive(""".stripLeading().indent(2).stripTrailing());
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", counter("actor", block("first"), USING, 0));
            var v2 = host.link("v2.atto", v2Source);
            var ref = spawn(host, v1);
            assertEquals(53, tell(ref, 5));
            var refused = assertThrows(IllegalArgumentException.class,
                    () -> ref.upgrade(ActorUpgrade.source_checkpoint(v2)));
            assertTrue(refused.getMessage().contains("on_start assigns it"), refused::getMessage);
            assertEquals(63, tell(ref, 1), "v1 still serving");
        }
    }

    /** The migration programs every compiler shares, rewritten to the {@code using} form. */
    private static String shared(String name) throws Exception {
        String source = Files.readString(Path.of("src/test/resources/atto-actor-migration", name + ".atto"));
        List<String> out = new ArrayList<>();
        boolean fields = false;
        for (String line : source.split("\n")) {
            boolean field = line.startsWith("  let int ");
            if (field && !fields) out.add("  state {");
            if (!field && fields) out.add("  }");
            fields = field;
            boolean receive = line.startsWith("  receive(");
            out.add(receive ? line.replace("): void {", "): void" + USING + " {") : line.replace("mail.value", "add"));
            if (receive) out.add("    val int add = mail.value;"); // a leased guard captures only scalars
        }
        String using = String.join("\n", out) + MAIN;
        assertTrue(using.contains("  state {\n") && using.contains("void" + USING + " {"), using);
        return using;
    }

    @Test void migrationBlocksRunBothWaysAndAFailedOneKeepsTheOldState() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", shared("v1"));
            var v2 = host.link("v2.atto", shared("v2"));
            var v3 = host.link("v3.atto", shared("v3-one-way"));
            var v5 = host.link("v5.atto", shared("v5-on-start"));
            var ref = spawn(host, v1);
            assertEquals(6017, tell(ref, 6));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v2));
            assertEquals(13026, tell(ref, 7), "total 13, count 2, average 6");
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v1));
            assertEquals(13035, tell(ref, 0), "scratch is 5 after the way back");
            assertEquals(ActorUpgrade.Outcome.ROLLED_BACK_MIGRATION_FAILED, upgrade(ref, v3), "divides by zero at 13");
            assertEquals(14045, tell(ref, 1), "the old state and code are still there");
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v5));
            assertEquals(15055, tell(ref, 1), "not on_start's 100");
        }
    }
}
