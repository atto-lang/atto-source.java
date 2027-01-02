package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Queued mail in a live upgrade (atto-spec chapter 27, rule 19). Each actor
 * answers which version handled a message, so order and version are both checked.
 */
final class AttoActorOldMailTest {
    private static final String MAIN = "\npub routine main(): void { return; }\n";

    private static String desk(String version, String cases, String arms) {
        return """
                define enum Step as
                %s
                end
                define serial actor Counter receives Step as
                  state { let int count = 0; }

                  async receive(ActorMail<Step> mail): void {
                    val Step step = mail.value;
                    self.handle_state(critical-write |s| -> { s.count = s.count + 1; });
                    val wait = match step over on Step.Wait(ms) -> ms, default -> 0 end;
                    if wait > 0 do self.send("waiting"); await process.sleep_async(wait); fi
                    val said = match step over
                      on Step.Wait(ms) -> "wait" + "",
                      on Step.Add(by) -> "add" + to_string(by),
                %s
                    end;
                    self.send("%s " + said + " " + to_string(self.handle_state(critical-read |s| -> s.count)));
                    return;
                  }
                end
                """.formatted(cases, arms, version) + MAIN;
    }

    private static final String V1 = desk("v1", "  Wait: int = 1\n  Add: int = 2\n  Old: String = 3",
            "      on Step.Old(text) -> \"old-\" + text");
    /** The cases that stay have moved, Old is gone and Note is new. */
    private static final String V2 = desk("v2", "  Note: String = 1\n  Add: int = 2\n  Wait: int = 5",
            "      on Step.Note(text) -> \"note-\" + text");

    private static NominalEnumValue step(String unit, String name, Object payload) {
        boolean first = unit.equals("v1.atto");
        int tag = switch (name) {
            case "Wait" -> first ? 1 : 5;
            case "Add" -> 2;
            case "Old" -> 3;
            default -> 1;
        };
        return new NominalEnumValue(unit, "Step", name, tag, payload);
    }
    private static NominalEnumValue v1(String name, Object payload) { return step("v1.atto", name, payload); }
    private static NominalEnumValue v2(String name, Object payload) { return step("v2.atto", name, payload); }

    private static ActorRuntime.ActorRef<Object> spawn(AttoActorCohortGuestTest.Host host,
                                                       ActorRuntime.ActorCodeExecutor code) throws Exception {
        ActorRuntime.ActorRef<Object> ref = host.actors.spawnCodeActor(
                ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), code, "Counter");
        host.spawned.add(ref);
        ref.ready().get(30, TimeUnit.SECONDS);
        return ref;
    }

    private static List<String> answers(ActorRuntime.ActorRef<Object> ref, int count) throws Exception {
        List<String> said = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            var next = ref.outputs().next().get(60, TimeUnit.SECONDS);
            assertFalse(next.done(), "the actor ended after " + said);
            said.add((String) next.value().value());
        }
        return said;
    }

    /** What is sent next stays in the mailbox for {@code ms}. */
    private static void startWaiting(ActorRuntime.ActorRef<Object> ref, long ms) throws Exception {
        ref.send(v1("Wait", ms));
        assertEquals(List.of("waiting"), answers(ref, 1));
    }

    private static ActorUpgrade<Object> to(ActorRuntime.ActorCodeExecutor code) {
        return ActorUpgrade.source_checkpoint(code).drain_deadline(Duration.ofSeconds(30));
    }

    /** Every message up to the last old one runs on v1, and the rest on v2, in order. */
    @Test
    void oldMailRunsOnTheOldCodeAndNothingIsReordered() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var one = host.link("v1.atto", V1);
            var two = host.link("v2.atto", V2);
            Random random = new Random(27);
            for (int round = 0; round < 30; round++) {
                int length = random.nextInt(9);
                List<Integer> old = new ArrayList<>();
                for (int i = 0; i < length; i++) if (random.nextInt(4) == 0) old.add(i);
                // On a busy machine v1 may read all mail before the upgrade is asked for. Then wait longer.
                long wait = 60;
                while (!oldMailRound(host, one, two, length, old, wait)) {
                    wait *= 2;
                    assertTrue(wait < 20_000, "the upgrade was never asked for in time");
                }
            }
        }
    }

    /** False if the upgrade may have been asked for after v1 had read the mail. Such a round shows nothing. */
    private static boolean oldMailRound(AttoActorCohortGuestTest.Host host, ActorRuntime.ActorCodeExecutor one,
                                        ActorRuntime.ActorCodeExecutor two, int length, List<Integer> old,
                                        long wait) throws Exception {
        var ref = spawn(host, one);
        List<String> expected = new ArrayList<>(List.of("v1 wait 1"));
        int last = old.isEmpty() ? -1 : old.getLast();
        long begun = System.nanoTime();
        startWaiting(ref, wait);
        for (int i = 0; i < length; i++) {
            boolean isOld = old.contains(i);
            ref.send(isOld ? v1("Old", "x" + i) : v1("Add", (long) i));
            expected.add((i <= last ? "v1 " : "v2 ") + (isOld ? "old-x" + i : "add" + i) + " " + (i + 2));
        }
        var upgrade = ref.upgrade(to(two));
        boolean inTime = System.nanoTime() - begun < TimeUnit.MILLISECONDS.toNanos(wait);
        List<String> said = answers(ref, length + 1);
        var result = upgrade.get(30, TimeUnit.SECONDS);
        if (inTime) {
            assertEquals(expected, said);
            assertEquals(new ActorUpgrade.Result(ActorUpgrade.Outcome.COMMITTED, 2, 0, false, ""), result);
            ref.send(v2("Note", "n"));
            assertEquals(List.of("v2 note-n " + (length + 2)), answers(ref, 1));
        }
        ref.stop();
        return inTime;
    }

    @Test
    void aSenderLearnsAtOnceThatItsMessageWillNotBeRead() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var one = host.link("v1.atto", V1);
            var two = host.link("v2.atto", V2);
            var ref = spawn(host, one);
            startWaiting(ref, 1500);
            ref.send(v1("Old", "accepted"));
            var upgrade = ref.upgrade(to(two));
            assertEquals(ActorRuntime.SendError.Reason.MESSAGE_CLOSED, assertThrows(
                    ActorRuntime.ActorMessageClosedException.class, () -> ref.send(v1("Old", "late"))).reason());
            assertThrows(ActorRuntime.ActorMailboxFullException.class, () -> ref.send(v2("Note", "early")));
            assertFalse(ref.trySend(v2("Note", "early")));
            var waiting = assertThrows(ExecutionException.class,
                    () -> ref.sendAsync(v2("Note", "early")).get(30, TimeUnit.SECONDS));
            assertInstanceOf(ActorRuntime.ActorMailboxFullException.class, waiting.getCause());
            ref.send(v1("Add", 1L));
            ref.send(v2("Add", 2L));    // v1 and v2 agree on this case
            assertFalse(upgrade.isDone(), "the sends above were made while the upgrade waited");

            assertEquals(List.of("v1 wait 1", "v1 old-accepted 2", "v2 add1 3", "v2 add2 4"), answers(ref, 4));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade.get(30, TimeUnit.SECONDS).outcome());
            // A sender that still runs the old program.
            ref.send(v1("Wait", 0L));
            assertThrows(ActorRuntime.ActorMessageClosedException.class, () -> ref.send(v1("Old", "late")));
            assertThrows(ActorRuntime.ActorMessageClosedException.class, () -> ref.sendAsync(v1("Old", "late")));
            ref.send(v2("Note", "n"));
            assertEquals(List.of("v2 wait 5", "v2 note-n 6"), answers(ref, 2));
            // And back.
            assertEquals(ActorUpgrade.Outcome.COMMITTED, ref.upgrade(to(one)).get(30, TimeUnit.SECONDS).outcome());
            assertThrows(ActorRuntime.ActorMessageClosedException.class, () -> ref.send(v2("Note", "late")));
            ref.send(v2("Wait", 0L));
            assertEquals(List.of("v1 wait 7"), answers(ref, 1));
        }
    }

    @Test
    void aMissedDeadlineKeepsTheOldMail() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var one = host.link("v1.atto", V1);
            var two = host.link("v2.atto", V2);
            var kept = spawn(host, one);
            startWaiting(kept, 600);
            kept.send(v1("Old", "a"));
            kept.send(v1("Add", 1L));
            assertEquals(ActorUpgrade.Outcome.ROLLED_BACK_DRAIN_TIMEOUT, kept.upgrade(
                    to(two).drain_deadline(Duration.ofMillis(50))).get(30, TimeUnit.SECONDS).outcome());
            kept.send(v1("Old", "b"));
            assertEquals(List.of("v1 wait 1", "v1 old-a 2", "v1 add1 3", "v1 old-b 4"), answers(kept, 4));
        }
    }

    private static String counter(String type, String shown) {
        return """
                define enum Color as
                  Red = 1
                  Blue = 2
                end
                define serial actor Counter as
                  receive(ActorMail<%s> mail): void {
                    self.send(%s);
                    return;
                  }
                end
                """.formatted(type, shown) + MAIN;
    }

    /** Messages of one version in a queue that another version reads, or cannot. */
    @Test
    void plainAndListMessages() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var texts = host.link("texts.atto", counter("String", "\"text\" + mail.value"));
            var slow = host.link("slow.atto", counter("int", "\"int\" + to_string(mail.value)")
                    .replace("  receive(", "  async receive(")
                    .replace("    self.send(", "    if mail.value > 9 do self.send(\"waiting\"); await process.sleep_async(mail.value); fi\n    self.send("));
            var ref = spawn(host, slow);
            ref.send(300L);
            assertEquals(List.of("waiting"), answers(ref, 1));
            ref.send(1L);
            var upgrade = ref.upgrade(to(texts));
            assertThrows(ActorRuntime.ActorMessageClosedException.class, () -> ref.send(2L));
            assertThrows(ActorRuntime.ActorMailboxFullException.class, () -> ref.send("two"));
            assertEquals(List.of("int300", "int1"), answers(ref, 2));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade.get(30, TimeUnit.SECONDS).outcome());
            assertThrows(ActorRuntime.ActorMessageClosedException.class, () -> ref.send(5L));
            ref.send("five");
            assertEquals(List.of("textfive"), answers(ref, 1));

            // 1 is also an i32, but it was sent as an int.
            var small = host.link("small.atto", counter("i32", "\"small\" + to_string(mail.value)"));
            var sized = spawn(host, slow);
            sized.send(300L);
            assertEquals(List.of("waiting"), answers(sized, 1));
            sized.send(1L);
            var narrower = sized.upgrade(to(small));
            assertEquals(List.of("int300", "int1"), answers(sized, 2));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, narrower.get(30, TimeUnit.SECONDS).outcome());
            assertThrows(ActorRuntime.ActorMessageClosedException.class, () -> sized.send(1L << 40));
            sized.send(2L);
            assertEquals(List.of("small2"), answers(sized, 1));

            String colors = counter("List<Color>", "match mail.value[1] over on Color.Red -> \"red\" + \"\", on Color.Blue -> \"blue\" + \"\" end");
            var first = host.link("first.atto", colors);
            var same = host.link("same.atto", colors + "// the same messages\n");
            var moved = host.link("moved.atto", colors.replace("Blue = 2", "Blue = 4"));
            List<Object> list = List.of(new NominalEnumValue("first.atto", "Color", "Red", 1, null),
                    new NominalEnumValue("first.atto", "Color", "Blue", 2, null));
            var other = spawn(host, first);
            other.send(list);
            assertEquals(List.of("blue"), answers(other, 1));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, other.upgrade(to(same)).get(30, TimeUnit.SECONDS).outcome());
            other.send(list);
            assertEquals(List.of("blue"), answers(other, 1));
            // An enum inside a message is compared whole.
            assertEquals(ActorUpgrade.Outcome.COMMITTED, other.upgrade(to(moved)).get(30, TimeUnit.SECONDS).outcome());
            assertThrows(ActorRuntime.ActorMessageClosedException.class, () -> other.send(list));
        }
    }

    /** A rolling upgrade: one actor has switched, others still run the old code or started on the new one. */
    @Test
    void actorsOnDifferentVersionsReadEachOthersMessages() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var one = host.link("v1.atto", V1);
            var two = host.link("v2.atto", V2);
            var switched = spawn(host, one);
            var waiting = spawn(host, one);
            assertEquals(ActorUpgrade.Outcome.COMMITTED, switched.upgrade(to(two)).get(30, TimeUnit.SECONDS).outcome());
            waiting.send(v2("Add", 5L));
            assertThrows(ActorRuntime.ActorMessageClosedException.class, () -> waiting.send(v2("Note", "n")));
            assertEquals(List.of("v1 add5 1"), answers(waiting, 1));
            var fresh = spawn(host, two);
            fresh.send(v1("Add", 5L));
            assertThrows(ActorRuntime.ActorMessageClosedException.class, () -> fresh.send(v1("Old", "late")));
            assertEquals(List.of("v2 add5 1"), answers(fresh, 1));
        }
    }

    /** A queued record that has lost a field in the new version is old mail, although the new code could read the rest. */
    @Test
    void aQueuedRecordWithARemovedFieldIsOldMail() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var one = host.link("one.atto", counter("record{id: int, text: String}", "\"old\" + to_string(mail.value.id)")
                    .replace("  receive(", "  async receive(")
                    .replace("    self.send(", "    if mail.value.id > 9 do self.send(\"waiting\"); await process.sleep_async(mail.value.id); fi\n    self.send("));
            var two = host.link("two.atto", counter("record{id: int}", "\"new\" + to_string(mail.value.id)"));
            var ref = spawn(host, one);
            ref.send(Map.of("id", 1000L, "text", "a"));
            assertEquals(List.of("waiting"), answers(ref, 1));
            ref.send(Map.of("id", 1L, "text", "b"));
            var upgrade = ref.upgrade(to(two));
            assertThrows(ActorRuntime.ActorMessageClosedException.class, () -> ref.send(Map.of("id", 2L, "text", "c")));
            assertEquals(List.of("old1000", "old1"), answers(ref, 2));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade.get(30, TimeUnit.SECONDS).outcome());
            // Atto lets a sender pass a record with more fields than the receiver declares.
            ref.send(Map.of("id", 3L, "text", "d"));
            ref.send(Map.of("id", 4L));
            assertEquals(List.of("new3", "new4"), answers(ref, 2));
        }
    }

    /** A number does not say which version its sender meant, so one sent just after the switch must not pass for old mail. */
    @Test
    void numbersSentDuringTheSwitchAreNotLost() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var one = host.link("one.atto", counter("int", "mail.value"));
            var two = host.link("two.atto", counter("i32", "mail.value"));
            for (int round = 0; round < 40; round++) {
                var ref = spawn(host, one);
                var upgraded = new java.util.concurrent.atomic.AtomicBoolean();
                var started = new java.util.concurrent.CountDownLatch(4);
                List<List<Long>> accepted = new ArrayList<>();
                List<Throwable> failures = new java.util.concurrent.CopyOnWriteArrayList<>();
                List<Thread> threads = new ArrayList<>();
                for (int s = 0; s < 4; s++) {
                    long base = 1000L * s;
                    List<Long> mine = new ArrayList<>();
                    accepted.add(mine);
                    threads.add(Thread.ofPlatform().start(() -> {
                        for (int i = 0, after = 0; after < 5 && i < 900; i++) {
                            if (upgraded.get()) after++;
                            try {
                                ref.send(base + i);
                                mine.add(base + i);
                            } catch (ActorRuntime.ActorMessageClosedException | ActorRuntime.ActorMailboxFullException refused) {
                                Thread.onSpinWait(); // told at once, so it is not lost
                                i--;
                                if (upgraded.get()) after++;
                            } catch (Throwable failure) {
                                failures.add(failure);
                                return;
                            } finally {
                                if (i >= 3) started.countDown();
                            }
                        }
                    }));
                }
                assertTrue(started.await(30, TimeUnit.SECONDS));
                var result = ref.upgrade(to(two)).get(60, TimeUnit.SECONDS);
                upgraded.set(true);
                for (Thread thread : threads) thread.join(30_000);
                assertEquals(List.of(), failures);
                assertEquals(new ActorUpgrade.Result(ActorUpgrade.Outcome.COMMITTED, 2, 0, false, ""), result);
                int sent = accepted.stream().mapToInt(List::size).sum();
                List<Long> seen = new ArrayList<>();
                for (int i = 0; i < sent; i++) seen.add((Long) ref.outputs().next().get(30, TimeUnit.SECONDS).value().value());
                for (int s = 0; s < 4; s++) {
                    long base = 1000L * s;
                    assertEquals(accepted.get(s), seen.stream().filter(n -> n / 1000 * 1000 == base).toList());
                }
                ref.stop();
            }
        }
    }
}
