package dev.oreslang.runtime.persistence;

import dev.oreslang.compiler.EventSourcedActorSourceV1;
import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Reply;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Status;
import dev.oreslang.runtime.persistence.EventSourcedProgramV1.Decision;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
final class EventSourcedActorV1Test {
    private static final String DECIDE = "return Ok([command]);";
    private static final String APPLY = "return state + event;";
    @TempDir Path folder;

    private static String actor(String decide, String apply) {
        return """
            define pub durable actor Total implements EventSourced<int, int, int> as
              state { let int total = 5; }
              pure decide(int state, int command): Result<Array<int>, string> { %s }
              pure apply_event(int state, int event): int { %s }
            end
            """.formatted(decide, apply);
    }

    private EventSourcedProgramV1 compile(String source) throws Exception {
        Path output = Files.createTempDirectory(folder, "actor");
        EventSourcedActorSourceV1.compile(source, output);
        return EventSourcedActorSourceV1.load(output);
    }

    private static Reply get(CompletionStage<Reply> reply) throws Exception {
        return reply.toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    private static void assertReply(Status status, long state, long version, boolean duplicate, Reply reply) {
        assertEquals(new Reply(status, state, version, duplicate, ""), reply);
    }

    // The compiler.

    @Test
    void compilesTheSupportedForm() throws Exception {
        EventSourcedProgramV1 program = compile(actor("""
            const bool big = command >= 100 && !(state == 7) || command < -100;
            if (big) { return Err("too \\"big\\"\\n\\u0007\\\\u0022é"); }
            else if (command != 0) { const string same = "a"; if (same != "a") { return Err(same); } const int half = command * 2; return Ok([half, -command, state]); }
            else { return Ok([]); }
            """, APPLY));
        assertEquals("Total.total", program.stateSlot());
        assertEquals(5L, program.initialState());
        assertEquals(List.of(6L, -3L, 7L), program.decide(7L, 3L).events());
        assertEquals(List.of(), program.decide(7L, 0L).events());
        assertEquals(List.of(200L, -100L, 7L), program.decide(7L, 100L).events());
        assertTrue(program.decide(8L, 100L).refusal().startsWith("too \"big\"\n"), program.decide(8L, 100L).refusal());
        assertThrows(ArithmeticException.class, () -> program.applyEvent(Long.MAX_VALUE, 1L));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "println(\"x\"); return Ok([command]);",
        "return Ok([decide(state, command)]);",
        "return decide(state, command);",
        "return Ok([command / 2]);",
        "return Ok([command % 2]);",
        "return Ok([true]);",
        "return Ok([\"x\"]);",
        "return Ok(command);",
        "return Err(1);",
        "let int x = 1; x = 2; return Ok([x]);",
        "while (true) { return Ok([1]); }",
        "if (command > 0) { return Ok([1]); }",
        "return Ok([1]); return Ok([2]);",
        "if (command) { return Ok([1]); } return Ok([2]);",
        "const int state = 1; return Ok([state]);",
        "return Ok([missing]);",
    })
    void rejectsADecideThatItCannotCompileExactly(String body) {
        assertRejected(actor(body, APPLY));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "return Ok([9223372036854775807 + 1]);",
        "const int top = 9223372036854775807; return Ok([top + 1]);",
        "return Ok([-9223372036854775807 - 2]);",
        "return Ok([-(-9223372036854775807 - 1)]);",
        "if (4611686018427387904 * 2 > 0) { return Ok([1]); } return Ok([2]);",
    })
    void rejectsAConstantThatOverflows(String body) {
        RuntimeException error = assertThrows(RuntimeException.class,
            () -> EventSourcedActorSourceV1.emitJava(actor(body, APPLY)));
        assertTrue(error.toString().contains("E_CONST_OVERFLOW"), error::toString);
    }

    @Test
    void rejectsAnotherOutline() {
        String good = actor(DECIDE, APPLY);
        assertNotNull(EventSourcedActorSourceV1.emitJava(good));
        String decide = "pure decide(int state, int command)", apply = "pure apply_event(int state, int event): int";
        for (String[] change : List.of(
                new String[] {"durable actor", "actor"},
                new String[] {"EventSourced<int, int, int>", "EventSourced<int, int, float>"},
                new String[] {"EventSourced<int, int, int>", "Actor"},
                new String[] {"let int total = 5;", "let int total = 5; let int other = 6;"},
                new String[] {"let int total = 5;", "let i32 total = 5;"},
                new String[] {"let int total = 5;", "let int total = 9223372036854775808;"},
                new String[] {"let int total = 5;", "let int total;"},
                new String[] {"let int total = 5;", "let int total = true;"},
                new String[] {"let int total = 5;", "let int total = 5"},
                new String[] {decide, "pure decide(i32 state, int command)"},
                new String[] {decide, "pure decide(int state, int command, int more)"},
                new String[] {decide, "pure decide(mut int state, int command)"},
                new String[] {decide, "async decide(int state, int command)"},
                new String[] {"Result<Array<int>, string>", "Result<Array<int>, int>"},
                new String[] {"Result<Array<int>, string>", "Array<int>"},
                new String[] {apply, "pure apply_event(int state, int event): Result<int, string>"},
                new String[] {apply, "pure apply_event(int state, int event)"},
                new String[] {apply, "receive(int state, int event): int"},
                new String[] {apply, "pure decide(int state, int event): int"},
                new String[] {"end\n", "receive(int message) { }\nend\n"},
                new String[] {"end\n", "end\nfnc main(): void { }\n"},
                new String[] {"end\n", ""})) {
            assertTrue(good.contains(change[0]), change[0]);
            assertRejected(good.replace(change[0], change[1]));
        }
        assertRejected(good.replaceFirst("(?m)^  pure apply_event.*\n", ""));
    }

    private static void assertRejected(String source) {
        RuntimeException error = assertThrows(RuntimeException.class,
            () -> EventSourcedActorSourceV1.emitJava(source), source);
        assertFalse(error instanceof NullPointerException || error instanceof ClassCastException
            || error instanceof IndexOutOfBoundsException, () -> source + error);
    }

    private static final String TYPES = """
        define enum Cmd { Move { to: string, by: int }, Flag { on_off: bool }, Stop }
        define enum Ev { Moved { to: string, by: int }, Flagged { on_off: bool }, Stopped }
        define record Place as string at; int total; bool flag; end
        """;
    private static final String TYPED = TYPES + """
        define durable actor Robot implements EventSourced<Place, Cmd, Ev> as
          state { let Place place = Place { at: "home", total: 0, flag: false }; }
          pure decide(Place s, Cmd c): Result<Array<Ev>, string> {
            do match c over
              on Cmd.Move { to, by } -> {
                const next = s.total + by;
                if (to == s.at || next < 0) { return Err(to); }
                return Ok([Ev.Moved({ by: by, to: to })]);
              }
              on Cmd.Flag { on_off } -> { return Ok([Ev.Flagged({ on_off: on_off }), Ev.Stopped]); }
              default -> { return Ok([]); }
            end
          }
          pure apply_event(Place s, Ev e): Place {
            do match e over
              on Ev.Moved { to, by } -> {
                const Place moved = Place { total: s.total + by, flag: s.flag, at: to };
                return moved;
              }
              on Ev.Flagged { on_off } -> { return Place { at: s.at, total: s.total, flag: on_off }; }
              on Ev.Stopped -> { return s; }
            end
          }
        end
        """;

    @Test
    void compilesRecordsEnumsAndStrings() throws Exception {
        EventSourcedProgramV1 robot = compile(TYPED);
        EventSourcedTypeV1 command = robot.commandType(), event = robot.eventType(), state = robot.stateType();
        assertEquals("enum\nMoved{by:int,to:string}\nFlagged{on_off:bool}\nStopped{}\n", event.text());
        assertEquals("record\nat:string,flag:bool,total:int\n", state.text());
        Object start = robot.initialState();
        assertEquals("home", state.field(start, "at"));
        assertEquals("home", robot.decide(start, command.value("Move", Map.of("to", "home", "by", 1L))).refusal());
        assertEquals("x", robot.decide(start, command.value("Move", Map.of("to", "x", "by", -1L))).refusal());
        Object moved = event.value("Moved", Map.of("to", "x", "by", 3L));
        assertEquals(List.of(moved), robot.decide(start, command.value("Move", Map.of("to", "x", "by", 3L))).events());
        assertEquals(state.value("", Map.of("at", "x", "flag", false, "total", 3L)), robot.applyEvent(start, moved));
        assertEquals(List.of(event.value("Flagged", Map.of("on_off", true)), event.value("Stopped", Map.of())),
            robot.decide(start, command.value("Flag", Map.of("on_off", true))).events());
        assertEquals(List.of(), robot.decide(start, command.value("Stop", Map.of())).events());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "on Ev.Stopped -> { return s; }| ",
        "on Ev.Stopped -> { return s; }|on Ev.Stopped -> { return s; } on Ev.Stopped -> { return s; }",
        "on Ev.Stopped -> { return s; }|on Ev.Stopped -> { }",
        "on Ev.Stopped -> { return s; }|on Cmd.Stop -> { return s; }",
        "flag: s.flag, at: to }|at: to }",
        "flag: s.flag, at: to }|flag: s.flag, at: to, extra: 1 }",
        "flag: s.flag, at: to }|flag: s.flag, at: 1 }",
        "flag: s.flag, at: to }|...s }",
        "const Place moved = |const moved = ",
        "s.total + by, flag|s.at + by, flag",
        "Ev.Moved({ by: by, to: to })|Ev.Moved({ by: by })",
        "Ev.Moved({ by: by, to: to })|Ev.Moved",
        "Ev.Moved({ by: by, to: to })|Cmd.Move({ by: by, to: to })",
        "Ev.Moved({ by: by, to: to })|Ev.Missing",
        "Ev.Stopped]|Ev.Stopped, 1]",
        "to == s.at|c == c",
        "to == s.at|to < s.at",
        "to == s.at|to == s.total",
        "return Err(to)|return Err(by)",
        "int total; bool flag;|int total; bool flag; float extra;",
        "Stop }|Stop { data: Array<int> } }",
        "define record Place|define struct Place",
        "define record Place as|define record Place<T> as",
        "define record Place|fnc helper(): int { return 1; } define record Place",
        "<Place, Cmd, Ev>|<Place, Cmd, Missing>",
        "<Place, Cmd, Ev>|<Place, Cmd, Cmd>",
    })
    void rejectsTypesThatItCannotCompileExactly(String part, String replacement) {
        assertNotNull(EventSourcedActorSourceV1.emitJava(TYPED));
        assertEquals(2, TYPED.split(java.util.regex.Pattern.quote(part), -1).length, part);
        assertRejected(TYPED.replace(part, replacement == null ? "" : replacement));
    }

    @Test
    void theEncodingIsExact() {
        EventSourcedTypeV1 type = EventSourcedTypeV1.parse("enum\nA{n:int,ok:bool,t:string}\nB{}\n");
        Object value = type.value("A", Map.of("n", -2L, "ok", true, "t", "é"));
        byte[] bytes = java.util.HexFormat.of().parseHex("00000001" + "fffffffffffffffe" + "01" + "00000002c3a9");
        assertArrayEquals(bytes, type.encode(value));
        assertEquals(value, type.decode(bytes));
        assertArrayEquals(new byte[] {0, 0, 0, 2}, type.encode(type.value("B", Map.of())));
        for (String bad : List.of("", "00000000", "00000003", "ffffffff", "0000000200", "00000001",
                "00000001fffffffffffffffe0200000000", "00000001fffffffffffffffe01ffffffff",
                "00000001fffffffffffffffe0100000003c3a9", "00000001fffffffffffffffe0100000001c3"))
            assertThrows(IllegalStateException.class, () -> type.decode(java.util.HexFormat.of().parseHex(bad)), bad);
        for (Object wrong : new Object[] {1L, new EventSourcedValueV1("C"), new EventSourcedValueV1("A"),
                new EventSourcedValueV1("A", 1L, true, 1L), new EventSourcedValueV1("A", 1, true, "x"),
                new EventSourcedValueV1("A", 1L, true, "\ud800"), new EventSourcedValueV1("A", 1L, true, "x".repeat(1 << 20))})
            assertThrows(IllegalArgumentException.class, () -> type.encode(wrong));
        for (String bad : List.of("", "float", "record\n", "record\n\n", "enum\n", "enum\nA{}", "enum\nA{}\nA{}\n",
                "enum\nA{n:int,n:int}\n", "enum\nA{n:list}\n", "record\na:int\nb:int\n"))
            assertThrows(IllegalArgumentException.class, () -> EventSourcedTypeV1.parse(bad), bad);
    }

    // The runtime.

    @Test
    void anEventTypeCanOnlyGainCasesAtTheEnd() throws Exception {
        String more = TYPED.replace("Flagged { on_off: bool }, Stopped }", "Flagged { on_off: bool }, Stopped, Reset }")
            .replace("on Ev.Stopped -> { return s; }", "default -> { return s; }");
        EventSourcedProgramV1 old = compile(TYPED), extended = compile(more.replace("default -> { return Ok([]); }",
            "on Cmd.Stop -> { return Ok([Ev.Reset]); }"));
        Object move = old.commandType().value("Move", Map.of("to", "x", "by", 3L));
        Object after = old.stateType().value("", Map.of("at", "x", "flag", false, "total", 3L));
        List<String> changed = List.of(
            TYPED.replace("Moved", "Went"),
            TYPED.replace("Moved { to: string, by: int }, Flagged { on_off: bool }", "Flagged { on_off: bool }, Moved { to: string, by: int }"),
            TYPED.replace("Flagged { on_off: bool }, Stopped }", "Flagged { on_off: bool }, Halt, Stopped }")
                .replace("on Ev.Stopped -> { return s; }", "default -> { return s; }"));
        withStore((runtime, store) -> {
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 1, old)) {
                assertEquals(new Reply(Status.COMMITTED, after, 1, false, ""), get(owner.submit("a", move)));
            }
            int epoch = 2;
            for (String source : changed)
                try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", epoch++, compile(source))) {
                    assertEquals(new Reply(Status.UNAVAILABLE, null, 0, false, "EVENT_TYPE_CHANGED"), get(owner.ready()));
                }
            // A new version that has stored nothing can still be rolled back.
            for (EventSourcedProgramV1 program : List.of(extended, old))
                try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", epoch++, program)) {
                    assertEquals(new Reply(Status.COMMITTED, after, 1, false, ""), get(owner.ready()));
                }
            var id = new SqliteCommandPersistence.Identity("tenant-a", "one", "Robot.place");
            assertEquals(List.of(old.eventType().text()), store.loadHead(id, epoch - 1).eventTypes());
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", epoch++, extended)) {
                assertEquals(new Reply(Status.COMMITTED, after, 2, false, ""),
                    get(owner.submit("b", extended.commandType().value("Stop", Map.of()))));
            }
            assertEquals(List.of(old.eventType().text(), extended.eventType().text()), store.loadHead(id, epoch - 1).eventTypes());
            // The old version does not know the new event, so it must not guess.
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", epoch++, old)) {
                assertEquals(new Reply(Status.UNAVAILABLE, null, 0, false, "UNKNOWN_CASE"), get(owner.ready()));
            }
        });
    }

    @Test
    void aNewStateTypeIsRebuiltFromTheEvents() throws Exception {
        EventSourcedProgramV1 old = compile(TYPED);
        EventSourcedProgramV1 counted = compile(TYPED.replace("bool flag; end", "bool flag; int moves; end")
            .replace("total: 0, flag: false }", "total: 0, flag: false, moves: 0 }")
            .replace("flag: s.flag, at: to }", "flag: s.flag, at: to, moves: s.moves + 1 }")
            .replace("flag: on_off }", "flag: on_off, moves: s.moves }"));
        Object x = old.commandType().value("Move", Map.of("to", "x", "by", 3L));
        withStore((runtime, store) -> {
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 1, old)) {
                get(owner.submit("a", x));
                get(owner.submit("b", old.commandType().value("Move", Map.of("to", "y", "by", 4L))));
            }
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 2, counted)) {
                assertEquals(new Reply(Status.COMMITTED, counted.stateType().value("",
                    Map.of("at", "y", "flag", false, "total", 7L, "moves", 2L)), 2, false, ""), get(owner.ready()));
                assertEquals(new Reply(Status.COMMITTED, null, 1, true, "STATE_TYPE_CHANGED"), get(owner.submit("a", x)));
            }
        });
    }

    @Test
    void aCommandOfTheWrongTypeOrSizeIsRefusedAndTheActorContinues() throws Exception {
        EventSourcedProgramV1 robot = compile(TYPED);
        withStore((runtime, store) -> {
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 1, robot)) {
                assertEquals(new Reply(Status.REFUSED, null, 0, false, "INVALID_COMMAND: WRONG_TYPE"), get(owner.submit("a", 1L)));
                assertEquals(new Reply(Status.REFUSED, null, 0, false, "INVALID_COMMAND: WRONG_TYPE"),
                    get(owner.submit("a", new EventSourcedValueV1("Move", "x", 1L))));
                // The command alone fits, but not together with its event and the new state.
                assertEquals(new Reply(Status.REFUSED, null, 0, false, "TOO_LARGE"), get(owner.submit("a",
                    robot.commandType().value("Move", Map.of("to", "x".repeat(400_000), "by", 1L)))));
                assertEquals(Status.COMMITTED, get(owner.submit("a",
                    robot.commandType().value("Move", Map.of("to", "x".repeat(300_000), "by", 1L)))).status());
            }
        });
    }

    private interface Body { void run(ActorRuntime runtime, SqliteCommandPersistence store) throws Exception; }

    private void withStore(Body body) throws Exception {
        try (SqliteCommandPersistence store =
                 new SqliteCommandPersistence(folder.toAbsolutePath().resolve("events.sqlite"), "tenant-a");
             ActorRuntime runtime = new ActorRuntime()) {
            body.run(runtime, store);
        }
    }

    @Test
    void aRetryReturnsTheOriginalResultAlsoAfterLaterCommandsAndARestart() throws Exception {
        EventSourcedProgramV1 program = compile(actor(
            "if (command < 0) { return Err(\"negative\"); } if (command == 0) { return Ok([]); }"
                + " return Ok([command, 1]);", APPLY));
        withStore((runtime, store) -> {
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 1, program)) {
                assertReply(Status.COMMITTED, 5, 0, false, get(owner.ready()));
                assertReply(Status.COMMITTED, 16, 2, false, get(owner.submit("a", 10L)));
                assertReply(Status.COMMITTED, 37, 4, false, get(owner.submit("b", 20L)));
                assertReply(Status.COMMITTED, 16, 2, true, get(owner.submit("a", 10L)));
                assertEquals(new Reply(Status.CONFLICT, null, 0, false, "OP_ID_CONFLICT"), get(owner.submit("a", 11L)));
                assertEquals(new Reply(Status.REFUSED, null, 0, false, "negative"), get(owner.submit("c", -1L)));
                assertEquals(new Reply(Status.NO_CHANGE, null, 0, false, ""), get(owner.submit("d", 0L)));
                assertEquals(new Reply(Status.REFUSED, null, 0, false, "INVALID_OPERATION_ID"), get(owner.submit(" ", 1L)));
            }
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 2, program)) {
                assertReply(Status.COMMITTED, 37, 4, false, get(owner.ready()));
                assertReply(Status.COMMITTED, 16, 2, true, get(owner.submit("a", 10L)));
                assertReply(Status.COMMITTED, 39, 6, false, get(owner.submit("c", 1L)));
            }
        });
    }

    @Test
    void anEventThatCannotBeReplayedIsNeverStored() throws Exception {
        EventSourcedProgramV1 program = compile(actor(DECIDE, APPLY));
        withStore((runtime, store) -> {
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 1, program)) {
                assertEquals(new Reply(Status.REFUSED, null, 0, false, "ArithmeticOverflowError"),
                    get(owner.submit("huge", Long.MAX_VALUE)));
                assertReply(Status.COMMITTED, 6, 1, false, get(owner.submit("small", 1L)));
            }
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 2, program)) {
                assertReply(Status.COMMITTED, 6, 1, false, get(owner.ready()));
            }
        });
    }

    @Test
    void anOwnerThatCannotReplayRefusesCommands() throws Exception {
        EventSourcedProgramV1 program = compile(actor(DECIDE, APPLY));
        EventSourcedProgramV1 broken = compile(actor(DECIDE, "return state + event + 9223372036854775807;"));
        withStore((runtime, store) -> {
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 1, program)) {
                get(owner.submit("a", 1L));
            }
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 2, broken)) {
                var early = owner.submit("b", 1L);
                assertEquals(new Reply(Status.UNAVAILABLE, null, 0, false, "ArithmeticOverflowError"), get(owner.ready()));
                assertEquals(Status.UNAVAILABLE, get(early).status());
                assertEquals(Status.UNAVAILABLE, get(owner.submit("c", 1L)).status());
            }
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 3, program)) {
                assertReply(Status.COMMITTED, 6, 1, false, get(owner.ready()));
            }
        });
    }

    /** Stores the command as one event, or 256 events of 1 for a command of 256. */
    private static final class Counting implements EventSourcedProgramV1 {
        final int factor;
        long folded;
        Counting(int factor) { this.factor = factor; }
        @Override public String stateSlot() { return "Counting.total"; }
        @Override public EventSourcedTypeV1 stateType() { return EventSourcedTypeV1.INT; }
        @Override public EventSourcedTypeV1 commandType() { return EventSourcedTypeV1.INT; }
        @Override public EventSourcedTypeV1 eventType() { return EventSourcedTypeV1.INT; }
        @Override public Object initialState() { return 0L; }
        @Override public byte[] replayRules() { byte[] rules = new byte[32]; rules[0] = (byte) factor; return rules; }
        @Override public Decision decide(Object state, Object command) {
            return command.equals(256L) ? new Decision(java.util.Collections.nCopies(256, 1L), null) : Decision.ok(command);
        }
        @Override public Object applyEvent(Object state, Object event) {
            folded++;
            return (Long) state + (Long) event * factor;
        }
    }

    @Test
    void aRestartReadsTheStoredStateUnlessTheRulesChanged() throws Exception {
        withStore((runtime, store) -> {
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 1, new Counting(1))) {
                for (int i = 1; i <= 20; i++) get(owner.submit("op" + i, (long) i));
            }
            Counting same = new Counting(1);
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 2, same)) {
                assertReply(Status.COMMITTED, 210, 20, false, get(owner.ready()));
                assertEquals(0, same.folded, "nothing to replay");
            }
            Counting doubled = new Counting(2);
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 3, doubled)) {
                assertReply(Status.COMMITTED, 420, 20, false, get(owner.ready()));
                assertEquals(20, doubled.folded, "every event is folded by the new rules");
                assertReply(Status.COMMITTED, 210, 20, true, get(owner.submit("op20", 20L)));
                assertReply(Status.COMMITTED, 422, 21, false, get(owner.submit("op21", 1L)));
            }
            Counting again = new Counting(2);
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 4, again)) {
                assertReply(Status.COMMITTED, 422, 21, false, get(owner.ready()));
                assertEquals(0, again.folded, "the last command stored a state under the new rules");
            }
        });
    }

    @Test
    void aStreamLongerThanTheReplayLimitStillStarts() throws Exception {
        withStore((runtime, store) -> {
            int commands = 65536 / 256 + 1; // One command more than one page holds.
            long events = commands * 256L;
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 1, new Counting(1))) {
                for (int i = 0; i < commands; i++) assertEquals(Status.COMMITTED, get(owner.submit("op" + i, 256L)).status());
            }
            assertEquals("REPLAY_LIMIT_EXCEEDED", assertThrows(SqliteCommandPersistence.CommandError.class, () ->
                store.loadFenced(new SqliteCommandPersistence.Identity("tenant-a", "one", "Counting.total"), 1)).code);
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 2, new Counting(1))) {
                assertReply(Status.COMMITTED, events, events, false, get(owner.ready()));
            }
            Counting doubled = new Counting(2);
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 3, doubled)) {
                assertReply(Status.COMMITTED, 2 * events, events, false, get(owner.ready()));
                assertEquals(events, doubled.folded);
            }
        });
    }

    @Test
    void replayPagesAlsoSplitByBytesAndInsideACommand() throws Exception {
        Path database = folder.toAbsolutePath().resolve("events.sqlite");
        withStore((runtime, store) -> {
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 1, new Counting(1))) {
                get(owner.submit("a", 256L));
                get(owner.submit("b", 7L));
            }
        });
        // Room for 100 events of 8 bytes, so pages end in the middle of command a.
        try (var store = new SqliteCommandPersistence(database, "tenant-a", 800); ActorRuntime runtime = new ActorRuntime();
             var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 2, new Counting(3))) {
            assertReply(Status.COMMITTED, 789, 257, false, get(owner.ready()));
        }
    }

    @Test
    void aResultWithoutRulesIsReplayedAndStillAnswersRetries() throws Exception {
        withStore((runtime, store) -> {
            byte[] seven = java.nio.ByteBuffer.allocate(8).putLong(7).array();
            store.grantEpoch("one", 1);
            // The two formats before types were stored: the state, and the state with its rules.
            for (String operation : List.of("a", "b"))
                store.append(new SqliteCommandPersistence.Command(
                    new SqliteCommandPersistence.Identity("tenant-a", "one", "Counting.total"), operation, 1,
                    operation.equals("a") ? 0 : 1, 1, seven, List.of(seven),
                    java.util.Arrays.copyOf(seven, operation.equals("a") ? 8 : 40)));
            Counting program = new Counting(1);
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 2, program)) {
                assertReply(Status.COMMITTED, 14, 2, false, get(owner.ready()));
                assertEquals(2, program.folded);
                assertReply(Status.COMMITTED, 7, 1, true, get(owner.submit("a", 7L)));
                assertReply(Status.COMMITTED, 7, 2, true, get(owner.submit("b", 7L)));
                assertReply(Status.COMMITTED, 15, 3, false, get(owner.submit("c", 1L)));
            }
        });
    }

    @Test
    void aDamagedStoredStateIsNotUsed() throws Exception {
        Path database = folder.toAbsolutePath().resolve("events.sqlite");
        withStore((runtime, store) -> {
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 1, new Counting(1))) {
                get(owner.submit("a", 7L));
            }
        });
        try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + database); var sql = db.createStatement()) {
            sql.execute("DROP TRIGGER command_v2_immutable_update");
            assertEquals(1, sql.executeUpdate("UPDATE command_v2_receipts SET result_bytes=zeroblob(40)"));
        }
        withStore((runtime, store) -> {
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 2, new Counting(1))) {
                assertEquals(new Reply(Status.UNAVAILABLE, null, 0, false, "CORRUPT_COMMAND_RESULT"), get(owner.ready()));
            }
        });
    }

    @Test
    void theReplayRulesCoverTheInitialStateAndApplyEventOnly() {
        String base = rules(actor(DECIDE, APPLY));
        assertEquals(base, rules(actor("return Err(\"closed\");", APPLY)));
        assertEquals(base, rules("// a comment\n" + actor(DECIDE, APPLY)));
        assertNotEquals(base, rules(actor(DECIDE, "return state + event + 1;")));
        assertNotEquals(base, rules(actor(DECIDE, APPLY).replace("total = 5", "total = 6")));
    }

    private static String rules(String source) {
        var match = java.util.regex.Pattern.compile("parseHex\\(\"([0-9a-f]{64})\"\\)")
            .matcher(EventSourcedActorSourceV1.emitJava(source));
        assertTrue(match.find());
        return match.group(1);
    }

    @Test
    void anotherActorTypeDoesNotReadTheStream() throws Exception {
        EventSourcedProgramV1 total = compile(actor(DECIDE, APPLY));
        EventSourcedProgramV1 other = compile(actor(DECIDE, APPLY).replace("Total", "Other"));
        withStore((runtime, store) -> {
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 1, total)) {
                get(owner.submit("a", 1L));
            }
            try (var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 2, other)) {
                assertReply(Status.COMMITTED, 5, 0, false, get(owner.ready()));
            }
        });
    }

    /** Holds the first command before its append until the test lets it go. */
    private static final class Gate implements EventSourcedActorV1.Probe {
        final CountDownLatch reached = new CountDownLatch(1), open = new CountDownLatch(1);
        @Override public void beforeAppend(String operation) {
            reached.countDown();
            try { open.await(); } catch (InterruptedException error) { throw new IllegalStateException(error); }
        }
    }

    @Test
    void theQueueIsBoundedAndCloseFinishesOnlyTheCommandInFlight() throws Exception {
        EventSourcedProgramV1 program = compile(actor(DECIDE, APPLY));
        withStore((runtime, store) -> {
            Gate gate = new Gate();
            var owner = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 1, program, gate);
            var first = owner.submit("first", 1L);
            assertTrue(gate.reached.await(30, TimeUnit.SECONDS));
            List<CompletionStage<Reply>> waiting = new ArrayList<>();
            for (int i = 0; i < EventSourcedActorV1.MAX_WAITING; i++) waiting.add(owner.submit("w" + i, 1L));
            assertEquals(new Reply(Status.FULL, null, 0, false, "QUEUE_FULL"), get(owner.submit("extra", 1L)));
            Thread closer = new Thread(owner::close);
            closer.start();
            while (get(owner.submit("late", 1L)).status() != Status.UNAVAILABLE) Thread.onSpinWait();
            gate.open.countDown();
            closer.join(30_000);
            assertFalse(closer.isAlive());
            assertReply(Status.COMMITTED, 6, 1, false, get(first));
            for (var reply : waiting) assertEquals(new Reply(Status.UNAVAILABLE, null, 0, false, "CLOSED"), get(reply));
            try (var next = EventSourcedActorV1.open(runtime, store, "tenant-a", "one", 2, program)) {
                assertReply(Status.COMMITTED, 6, 1, false, get(next.ready()));
            }
        });
    }

    @Test
    void anOldOwnerStopsAndDoesNotGuessTheOutcome() throws Exception {
        EventSourcedProgramV1 program = compile(actor(DECIDE, APPLY));
        withStore((runtime, store) -> {
            Gate gate = new Gate();
            var idle = EventSourcedActorV1.open(runtime, store, "tenant-a", "idle", 1, program);
            var busy = EventSourcedActorV1.open(runtime, store, "tenant-a", "busy", 1, program, gate);
            var pending = busy.submit("a", 1L);
            assertTrue(gate.reached.await(30, TimeUnit.SECONDS));
            store.grantEpoch("idle", 2);
            store.grantEpoch("busy", 2);
            gate.open.countDown();
            assertEquals(new Reply(Status.OUTCOME_UNKNOWN, null, 0, false, "STALE_EPOCH"), get(pending));
            assertEquals(new Reply(Status.STALE, null, 0, false, "STALE_EPOCH"), get(idle.submit("a", 1L)));
            assertEquals(Status.UNAVAILABLE, get(idle.submit("b", 1L)).status());
            idle.close();
            busy.close();
        });
    }

    @Test
    void aDecisionIsEitherEventsOrARefusal() {
        assertThrows(IllegalArgumentException.class, () -> new Decision(null, null));
        assertThrows(IllegalArgumentException.class, () -> new Decision(List.of(), "no"));
    }
}
