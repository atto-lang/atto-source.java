package dev.oreslang.runtime.persistence;

import dev.oreslang.compiler.EventSourcedActorSourceV1;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Effect;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Reply;
import dev.oreslang.runtime.persistence.EventSourcedActorV1.Status;
import dev.oreslang.runtime.persistence.EventSourcedProgramV1.Decision;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static dev.oreslang.runtime.persistence.EventSourcedTestKit.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
final class EventSourcedActorV1Test {
    private static final String DECIDE = "return Ok([command]);";
    private static final String APPLY = "return state + event;";
    @TempDir Path folder;

    private static String actor(String decide, String apply) {
        return """
            use namespace demo.count;
            define pub durable actor Total implements EventSourced<int, int, int> as
              state { let int total = 5; }
              pure decide(int state, int command): Result<Array<int>, string> { %s }
              pure apply_event(int state, int event): int { %s }
            end
            """.formatted(decide, apply);
    }

    private EventSourcedProgramV1 compile(String source) throws Exception { return EventSourcedTestKit.compile(folder, source); }

    // The compiler.

    @Test
    void compilesTheSupportedForm() throws Exception {
        EventSourcedProgramV1 program = compile(actor("""
            const bool big = command >= 100 && !(state == 7) || command < -100;
            if (big) { return Err("too \\"big\\"\\n\\u0007\\\\u0022é"); }
            else if (command != 0) { const string same = "a"; if (same != "a") { return Err(same); } const int half = command * 2; return Ok([half, -command, state]); }
            else { return Ok([]); }
            """, APPLY));
        assertEquals("demo.count", program.namespace());
        assertEquals("Total.total", program.actorType());
        assertNull(program.effectType());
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
        "let int x = 1; set x <- 2; return Ok([x]);",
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

    @Test
    void compilesNamespacesAndEffects() throws Exception {
        String counter = """
            define enum Ev { Added { amount: int } }
            define durable actor Counter implements EventSourced<int, int, Ev>, Publishes<int, Ev, string> as
              state { let int total = 0; }
              pure decide(int total, int change): Result<Array<Ev>, string> { return Ok([Ev.Added({ amount: change })]); }
              pure apply_event(int total, Ev event): int { do match event over on Ev.Added { amount } -> { return total + amount; } end }
              pure effects(int total, Ev event): Array<string> { if (total > 5) { return ["high", "over 5"]; } return []; }
            end
            """, good = "use namespace demo.count;\n" + counter;
        EventSourcedProgramV1 program = compile(good);
        Object event = program.eventType().value("Added", Map.of("amount", 1L));
        assertEquals(EventSourcedTypeV1.STRING, program.effectType());
        assertEquals(List.of(), program.effects(5L, event));
        assertEquals(List.of("high", "over 5"), program.effects(6L, event));
        for (String[] bad : new String[][] {
                {counter, "start the file with its namespace, such as 'use namespace demo.bank;'"},
                {"use folder namespace;\n" + counter, "start the file with its namespace"},
                {"use namespace;\n" + counter, "start the file with its namespace"},
                {"use namespace atto.count;\n" + counter, "the namespace atto is reserved"},
                {"use namespace " + String.join(".", java.util.Collections.nCopies(4, "a".repeat(40))) + ";\n" + counter, "at most 128 bytes"},
                {good.replace(", Publishes<int, Ev, string>", ""), "effects needs 'Publishes<int, Ev, Effect>'"},
                {good.replaceFirst("  pure effects.*\n", ""), "must define effects"},
                {good.replace("Publishes<int", "Publishes<string"), "expected 'int'"},
                {good.replace("Publishes<int, Ev", "Publishes<int, int"), "expected 'Ev'"},
                {good.replace("return [];", "return [1];"), ""},
                {good.replace("return [];", "return \"one\";"), ""},
                {good.replace("return [];", ""), ""},
                {good.replaceFirst("(  pure effects.*\n)", "$1$1"), "duplicate method effects"}}) {
            assertRejected(bad[0]);
            String error = assertThrows(RuntimeException.class, () -> EventSourcedActorSourceV1.emitJava(bad[0])).getMessage();
            assertTrue(error.contains(bad[1]), error);
        }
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
    private static final String TYPED = "use namespace demo.robots;\n" + TYPES + """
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


    @Test
    void theReplayRulesCoverTheTypesTheInitialStateAndApplyEventOnly() {
        String base = rules(actor(DECIDE, APPLY));
        assertEquals(base, rules(actor("return Err(\"closed\");", APPLY)));
        assertEquals(base, rules("// a comment\n" + actor(DECIDE, APPLY)));
        assertNotEquals(base, rules(actor(DECIDE, "return state + event + 1;")));
        assertNotEquals(base, rules(actor(DECIDE, APPLY).replace("total = 5", "total = 6")));
        assertNotEquals(rules(TYPED), rules(TYPED.replace("Stopped }", "Stopped, More }").replace("on Ev.Stopped ->", "default ->")));
    }

    private static String rules(String source) {
        var match = java.util.regex.Pattern.compile("parseHex\\(\"([0-9a-f]{64})\"\\)")
            .matcher(EventSourcedActorSourceV1.emitJava(source));
        assertTrue(match.find());
        return match.group(1);
    }

    @Test
    void aDecisionIsEitherEventsOrARefusal() {
        assertThrows(IllegalArgumentException.class, () -> new Decision(null, null));
        assertThrows(IllegalArgumentException.class, () -> new Decision(List.of(), "no"));
    }

    // The runtime. A new actor stores its event type with the first event, so that ends at version 2.

    private void run(Body body) throws Exception { withJournal(folder.toAbsolutePath().resolve("events.sqlite"), body); }

    @Test
    void everyAnswerIsFinalAlsoAfterLaterCommandsAndARestart() throws Exception {
        EventSourcedProgramV1 program = compile(actor(
            "if (command < 0) { return Err(\"negative\"); } if (command == 0) { return Ok([]); }"
                + " return Ok([command, 1]);", APPLY));
        run((runtime, journal) -> {
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", program)) {
                assertEquals(committed(5L, 0), get(owner.ready()));
                assertEquals(refused(0, false, "negative"), get(owner.submit("no", -1L)));
                assertEquals(committed(5L, 0), get(owner.submit("none", 0L)));
                assertEquals(committed(16L, 3), get(owner.submit("a", 10L)));
                assertEquals(committed(37L, 5), get(owner.submit("b", 20L)));
                assertEquals(again(3), get(owner.submit("a", 10L)));
                assertEquals(not(Status.CONFLICT, "OPERATION_CONFLICT"), get(owner.submit("a", 11L)));
            }
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", program)) {
                assertEquals(committed(37L, 5), get(owner.ready()));
                assertEquals(again(3), get(owner.submit("a", 10L)));
                assertEquals(refused(0, true, "negative"), get(owner.submit("no", -1L)));
                assertEquals(again(0), get(owner.submit("none", 0L)));
                assertEquals(not(Status.CONFLICT, "OPERATION_CONFLICT"), get(owner.submit("no", 1L)));
                assertEquals(committed(39L, 7), get(owner.submit("c", 1L)));
            }
        });
    }

    @Test
    void aFaultStoresNothing() throws Exception {
        EventSourcedProgramV1 program = compile(actor(DECIDE, APPLY));
        EventSourcedProgramV1 robot = compile(TYPED);
        run((runtime, journal) -> {
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", program)) {
                assertEquals(not(Status.FAULT, "ArithmeticOverflowError"), get(owner.submit("a", Long.MAX_VALUE)));
                assertEquals(committed(6L, 2), get(owner.submit("a", 1L)), "the ID of a fault can be used");
                assertEquals(committed(Long.MAX_VALUE, 3), get(owner.submit("b", Long.MAX_VALUE - 6)));
                // Deciding b again would overflow now, but it is stored already.
                assertEquals(again(3), get(owner.submit("b", Long.MAX_VALUE - 6)));
                for (String name : List.of(" ", "x".repeat(129), "a\nb", "e\u0301"))
                    assertEquals(not(Status.FAULT, "INVALID_COMMAND: INVALID_NAME"), get(owner.submit(name, 1L)), name);
            }
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", robot)) {
                for (Object wrong : new Object[] {1L, new EventSourcedValueV1("Move", "x", 1L)})
                    assertEquals(not(Status.FAULT, "INVALID_COMMAND: WRONG_TYPE"), get(owner.submit("a", wrong)));
                assertEquals(not(Status.FAULT, "TOO_LARGE"), get(owner.submit("a", move(robot, "x".repeat(65536), 1))));
                assertEquals(Status.COMMITTED, get(owner.submit("a", move(robot, "x".repeat(65500), 1))).status());
            }
        });
    }

    private static Object move(EventSourcedProgramV1 robot, String to, long by) {
        return robot.commandType().value("Move", Map.of("to", to, "by", by));
    }

    @Test
    void anEventTypeCanOnlyGainCasesAtTheEnd() throws Exception {
        String more = TYPED.replace("Flagged { on_off: bool }, Stopped }", "Flagged { on_off: bool }, Stopped, Reset }")
            .replace("on Ev.Stopped -> { return s; }", "default -> { return s; }");
        EventSourcedProgramV1 old = compile(TYPED), extended = compile(more.replace("default -> { return Ok([]); }",
            "on Cmd.Stop -> { return Ok([Ev.Reset]); }"));
        Object after = old.stateType().value("", Map.of("at", "x", "flag", false, "total", 3L));
        Object further = old.stateType().value("", Map.of("at", "y", "flag", false, "total", 4L));
        List<String> changed = List.of(
            TYPED.replace("Moved", "Went"),
            TYPED.replace("Moved { to: string, by: int }, Flagged { on_off: bool }", "Flagged { on_off: bool }, Moved { to: string, by: int }"),
            TYPED.replace("Flagged { on_off: bool }, Stopped }", "Flagged { on_off: bool }, Halt, Stopped }")
                .replace("on Ev.Stopped -> { return s; }", "default -> { return s; }"));
        run((runtime, journal) -> {
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", old)) {
                assertEquals(committed(after, 2), get(owner.submit("a", move(old, "x", 3))));
            }
            for (String source : changed)
                try (var owner = EventSourcedActorV1.open(runtime, journal, "one", compile(source))) {
                    assertEquals(not(Status.UNAVAILABLE, "EVENT_TYPE_CHANGED"), get(owner.ready()));
                }
            // A new version that has stored nothing takes no version.
            for (EventSourcedProgramV1 program : List.of(extended, old))
                try (var owner = EventSourcedActorV1.open(runtime, journal, "one", program)) {
                    assertEquals(committed(after, 2), get(owner.ready()));
                }
            // Both can store the events that they know, and each says which type it used.
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", extended)) {
                assertEquals(committed(further, 4), get(owner.submit("b", move(old, "y", 1))));
            }
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", old)) {
                assertEquals(committed(after, 6), get(owner.submit("c", move(old, "x", -1))));
                assertEquals(committed(further, 7), get(owner.submit("d", move(old, "y", 1))));
            }
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", extended)) {
                assertEquals(committed(further, 9), get(owner.submit("e", extended.commandType().value("Stop", Map.of()))));
            }
            // The old version does not know the new event, so it must not guess.
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", old)) {
                assertEquals(not(Status.UNAVAILABLE, "UNKNOWN_CASE"), get(owner.ready()));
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
        run((runtime, journal) -> {
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", old)) {
                get(owner.submit("a", move(old, "x", 3)));
                get(owner.submit("b", move(old, "y", 4)));
                get(owner.save());
            }
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", counted)) {
                assertEquals(committed(counted.stateType().value("",
                    Map.of("at", "y", "flag", false, "total", 7L, "moves", 2L)), 3), get(owner.ready()));
                assertEquals(3, owner.replayed());
                assertEquals(again(2), get(owner.submit("a", move(old, "x", 3))));
            }
        });
    }

    @Test
    void aStartReadsFewEventsUnlessTheRulesChanged() throws Exception {
        run((runtime, journal) -> {
            long total = 0;
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", new Counting(1))) {
                for (long i = 1; i <= 230; i++) assertEquals(committed(total += i, i + 1), get(owner.submit("op" + i, i)));
            }
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", new Counting(1))) {
                assertEquals(committed(total, 231), get(owner.ready()));
                assertEquals(31, owner.replayed());
                assertEquals(committed(total, 231), get(owner.save()));
            }
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", new Counting(1))) {
                assertEquals(committed(total, 231), get(owner.ready()));
                assertEquals(0, owner.replayed());
            }
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", new Counting(2))) {
                assertEquals(committed(2 * total, 231), get(owner.ready()));
                assertEquals(231, owner.replayed(), "every event is applied by the new rules");
                assertEquals(again(21), get(owner.submit("op20", 20L)));
                assertEquals(committed(2 * total + 2, 232), get(owner.submit("op231", 1L)), "this saves the state under the new rules");
            }
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", new Counting(2))) {
                assertEquals(committed(2 * total + 2, 232), get(owner.ready()));
                assertEquals(0, owner.replayed());
            }
        });
    }

    @Test
    void aLongStreamIsReadInPages() throws Exception {
        run((runtime, journal) -> {
            long events = 12 * 255; // Two full pages and a part, and pages end inside a command.
            assertTrue(events > 2 * EventSourcedJournalV2.MAX_PAGE_EVENTS);
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", new Counting(1))) {
                assertEquals(not(Status.FAULT, "TOO_LARGE"), get(owner.submit("op0", -256L)), "the event type takes a place");
                for (int i = 0; i < 12; i++) assertEquals(Status.COMMITTED, get(owner.submit("op" + i, -255L)).status());
            }
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", new Counting(2))) {
                assertEquals(committed(2 * events, events + 1), get(owner.ready()));
                assertEquals(committed(2 * events + 512, events + 257), get(owner.submit("full", -256L)));
            }
        });
    }

    @Test
    void anOwnerThatCannotReplayRefusesCommands() throws Exception {
        EventSourcedProgramV1 program = compile(actor(DECIDE, APPLY));
        EventSourcedProgramV1 broken = compile(actor(DECIDE, "return state + event + 9223372036854775807;"));
        run((runtime, journal) -> {
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", program)) { get(owner.submit("a", 1L)); }
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", broken)) {
                var early = owner.submit("b", 1L);
                assertEquals(not(Status.UNAVAILABLE, "ArithmeticOverflowError"), get(owner.ready()));
                assertEquals(Status.UNAVAILABLE, get(early).status());
                assertEquals(Status.UNAVAILABLE, get(owner.submit("c", 1L)).status());
            }
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", program)) {
                assertEquals(committed(6L, 2), get(owner.ready()));
            }
        });
    }

    @Test
    void anotherNamespaceTypeOrKeyIsAnotherActor() throws Exception {
        String source = actor(DECIDE, APPLY);
        EventSourcedProgramV1 total = compile(source), other = compile(source.replace("Total", "Other")),
            moved = compile(source.replace("demo.count", "demo.other"));
        run((runtime, journal) -> {
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", total)) { get(owner.submit("a", 1L)); }
            for (EventSourcedProgramV1 program : List.of(other, moved, total))
                try (var owner = EventSourcedActorV1.open(runtime, journal, program == total ? "two" : "one", program)) {
                    assertEquals(committed(5L, 0), get(owner.ready()));
                }
        });
    }

    @Test
    void effectsAreSentUntilAReceiverHasStoredThem() throws Exception {
        EventSourcedProgramV1 bank = compile(resource("publishing_account.atto"));
        List<Effect> sent = new CopyOnWriteArrayList<>();
        run((runtime, journal) -> {
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", bank, sent::add)) {
                get(owner.submit("open", bank.commandType().value("Open", Map.of("owner", "Ada"))));
                get(owner.submit("in", bank.commandType().value("Deposit", Map.of("amount", 100L))));
                assertEquals(List.of(), sent);
                for (int retry = 0; retry < 2; retry++) get(owner.submit("out-1", withdraw(bank, 30)));
            }
            Effect first = sent.get(0);
            assertEquals(List.of(new Effect(first.id(), "out-1", 0, bank.effectType(), receipt(bank, 30, 70))), sent, "a retry sends nothing");
            sent.clear();
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", bank)) { // Without a receiver, it waits in the store.
                get(owner.submit("out-2", withdraw(bank, 20)));
            }
            // The receiver is another actor. It uses the effect's ID, so each transfer arrives once.
            try (var savings = EventSourcedActorV1.open(runtime, journal, "savings", new Counting(1));
                 var owner = EventSourcedActorV1.open(runtime, journal, "one", bank, sent::add)) {
                get(owner.ready());
                assertEquals(first, sent.get(0), "the ID stays the same");
                assertEquals(List.of("out-1", "out-2"), sent.stream().map(Effect::operation).toList());
                for (Effect effect : List.of(sent.get(0), sent.get(1), sent.get(0)))
                    assertEquals(Status.COMMITTED, get(savings.submit(effect.id(), effect.type().field(effect.value(), "amount"))).status());
                assertEquals(committed(50L, 3), get(savings.save()));
                for (int retry = 0; retry < 2; retry++) assertEquals(Status.COMMITTED, get(owner.confirm(first)).status());
                assertEquals(not(Status.FAULT, "UNKNOWN_EFFECT"), get(savings.confirm(first)), "it belongs to another actor");
            }
            sent.clear();
            try (var old = EventSourcedActorV1.open(runtime, journal, "one", bank, sent::add)) {
                get(old.ready());
                assertEquals(List.of("out-2"), sent.stream().map(Effect::operation).toList());
                try (var owner = EventSourcedActorV1.open(runtime, journal, "one", bank)) {
                    get(owner.ready());
                    assertEquals(not(Status.STALE, "STALE_EPOCH"), get(old.confirm(sent.get(0))));
                }
            }
        });
    }

    private static Object withdraw(EventSourcedProgramV1 bank, long amount) {
        return bank.commandType().value("Withdraw", Map.of("amount", amount));
    }
    private static Object receipt(EventSourcedProgramV1 bank, long amount, long balance) {
        return bank.effectType().value("", Map.of("owner", "Ada", "amount", amount, "balance", balance));
    }

    @Test
    void aReceiverThatFailsStopsTheActorAndLosesNothing() throws Exception {
        EventSourcedProgramV1 bank = compile(resource("publishing_account.atto"));
        run((runtime, journal) -> {
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", bank, effect -> { throw new IllegalStateException("full"); })) {
                get(owner.submit("in", bank.commandType().value("Deposit", Map.of("amount", 9L))));
                assertEquals(Status.COMMITTED, get(owner.submit("out", withdraw(bank, 9))).status(), "it is stored");
                assertEquals(Status.UNAVAILABLE, get(owner.submit("more", withdraw(bank, 1))).status());
            }
            List<Effect> sent = new CopyOnWriteArrayList<>();
            try (var owner = EventSourcedActorV1.open(runtime, journal, "one", bank, sent::add)) {
                get(owner.ready());
                assertEquals(1, sent.size());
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
        run((runtime, journal) -> {
            Gate gate = new Gate();
            var owner = EventSourcedActorV1.open(runtime, journal, "one", new Counting(1), null, gate);
            var first = owner.submit("first", 1L);
            assertTrue(gate.reached.await(30, TimeUnit.SECONDS));
            List<CompletionStage<Reply>> waiting = new ArrayList<>();
            for (int i = 0; i < EventSourcedActorV1.MAX_WAITING; i++) waiting.add(owner.submit("w" + i, 1L));
            assertEquals(not(Status.FULL, "QUEUE_FULL"), get(owner.submit("extra", 1L)));
            Thread closer = new Thread(owner::close);
            closer.start();
            while (get(owner.submit("late", 1L)).status() != Status.UNAVAILABLE) Thread.onSpinWait();
            gate.open.countDown();
            closer.join(30_000);
            assertFalse(closer.isAlive());
            assertEquals(committed(1L, 2), get(first));
            for (var reply : waiting) assertEquals(not(Status.UNAVAILABLE, "CLOSED"), get(reply));
            try (var next = EventSourcedActorV1.open(runtime, journal, "one", new Counting(1))) {
                assertEquals(committed(1L, 2), get(next.ready()));
            }
        });
    }

    @Test
    void anOldOwnerStops() throws Exception {
        run((runtime, journal) -> {
            Gate gate = new Gate();
            var busy = EventSourcedActorV1.open(runtime, journal, "one", new Counting(1), null, gate);
            var pending = busy.submit("a", 1L);
            assertTrue(gate.reached.await(30, TimeUnit.SECONDS));
            // The gate holds a thread of the runtime, and a small machine has only one. So no actor takes over here.
            assertEquals(2, journal.take(journal.stream("demo.count", "Counting.total", "one")).epoch());
            gate.open.countDown();
            assertEquals(not(Status.STALE, "STALE_EPOCH"), get(pending));
            var idle = EventSourcedActorV1.open(runtime, journal, "one", new Counting(1));
            get(idle.ready());
            var owner = EventSourcedActorV1.open(runtime, journal, "one", new Counting(1));
            assertEquals(committed(0L, 0), get(owner.ready()), "the old command was not stored");
            assertEquals(List.of(1L, 3L, 4L), List.of(busy.epoch(), idle.epoch(), owner.epoch()));
            assertEquals(not(Status.STALE, "STALE_EPOCH"), get(idle.submit("a", 1L)));
            assertEquals(Status.UNAVAILABLE, get(idle.submit("b", 1L)).status());
            assertEquals(committed(1L, 2), get(owner.submit("a", 1L)));
            for (var actor : List.of(busy, idle, owner)) actor.close();
        });
    }

    @Test
    void manyActorsShareOneStore() throws Exception {
        run((runtime, journal) -> {
            List<EventSourcedActorV1> owners = new ArrayList<>();
            List<CompletionStage<Reply>> replies = new ArrayList<>();
            for (int i = 0; i < 400; i++) {
                owners.add(EventSourcedActorV1.open(runtime, journal, "actor-" + i, new Counting(1)));
                replies.add(owners.get(i).submit("op", (long) i));
            }
            for (int i = 0; i < 400; i++) assertEquals(committed((long) i, 2), get(replies.get(i)));
            owners.forEach(EventSourcedActorV1::close);
        });
    }
}
