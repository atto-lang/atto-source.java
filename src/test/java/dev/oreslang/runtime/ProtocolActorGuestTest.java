package dev.oreslang.runtime;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Actors that implement a protocol. The programs are the same as on the other compilers.
 */
@Timeout(120)
final class ProtocolActorGuestTest {
    private static final Path PROGRAMS = Path.of("src/test/resources/protocol-actors-v1");
    private static final String MARK = "// ";

    @TempDir Path temporary;

    private record Run(int status, List<String> output) { }

    private static Run run(Path program) throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int status = LinkedProgramRunner.runWithInput(program, IsolatePolicy.developer(), RuntimePermissions.denyAll(),
                PermissionCheckMode.RUNTIME, ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(new byte[0]), out, err).exitStatus();
        assertFalse(err.toString().contains("restarted after a failure"), err::toString);
        return new Run(status, out.toString().lines().toList());
    }

    private static String header(Path program, String key) throws IOException {
        return Files.readAllLines(program).stream().filter(line -> line.startsWith(MARK + key + ": ")).findFirst()
                .orElseThrow().substring((MARK + key + ": ").length());
    }

    private static List<Path> programs(String directory, int atLeast) throws IOException {
        try (Stream<Path> files = Files.list(PROGRAMS.resolve(directory))) {
            List<Path> found = files.sorted().toList();
            assertTrue(found.size() >= atLeast, "programs of " + directory + ": " + found.size());
            return found;
        }
    }

    @TestFactory
    Stream<DynamicTest> conversationsRun() throws IOException {
        return programs("pass", 7).stream().map(program -> DynamicTest.dynamicTest(program.getFileName().toString(), () ->
                assertEquals(new Run(42, List.of(header(program, "order").split(" \\| "))), run(program))));
    }

    @TestFactory
    Stream<DynamicTest> brokenConversationsAreRefused() throws IOException {
        return programs("reject", 54).stream().map(program -> DynamicTest.dynamicTest(program.getFileName().toString(), () ->
                assertRefused(switch (program.getFileName().toString()) {
                    case "answer_ignored_in_match.atto", "checked_without_a_name.atto" -> "E_PROTOCOL_REPLY_REQUIRED";
                    default -> header(program, "expect");
                }, program)));
    }

    private static void assertRefused(String expected, Path program) {
        RuntimeException refused = assertThrows(RuntimeException.class, () -> run(program));
        assertTrue(String.valueOf(refused.getMessage()).contains(expected), refused.getMessage());
    }

    private static final String DOOR = """
            define actor Door implements Opening as
              state { let int pushes = 0; }
              receive(ActorMail<Push | Shut> mail): void using state.read, state.write {
                do match mail.value over
                  on is Push as val push -> {
                    val force = push.force;
                    val sum = self.handle_state(critical-write |s| -> { s.pushes = s.pushes + force; return s.pushes; });
                    mail.respond_with(sum).unwrap();
                  }
                  on is Shut as val shut -> { mail.respond_with(true).unwrap(); }
                end
              }
            end
            """;
    private static final String MESSAGES = """
            define class Push implements UnaryRequest<int> as pub val int force; end
            define class Shut implements UnaryRequest<bool> as pub val int code; end
            """;
    private static final String OPENING = """
            define protocol Opening as
              initial Closed
              state Closed as on Push -> Open replies int end
              state Open as
                on Push -> Open replies int
                on Shut -> Gone replies bool
              end
              terminal state Gone
            end
            """;

    private Path door(String talk, String... declarations) throws IOException {
        return write("main", String.join("", declarations) + """
                susp fnc talk(): Result<int, RequestError> {
                %s
                }
                pub susp fnc main(): int {
                  val result = await talk();
                  return result.unwrap();
                }
                """.formatted(talk));
    }

    private Path write(String name, String source) throws IOException {
        return Files.writeString(temporary.resolve(name + ".atto"), source);
    }

    private static final String PUSH_AND_SHUT = """
                  val closed = await spawn Door();
                  val (force, open) = (await closed.send(new Push(42)))?;
                  val (_, gone) = (await open.send(new Shut(0)))?;
                  gone.complete_protocol();
                  return Ok(force);
            """;

    @Test
    void declarationsMayComeInAnyOrder() throws Exception {
        assertEquals(42, run(door(PUSH_AND_SHUT, OPENING, MESSAGES, DOOR)).status());
        assertEquals(42, run(door(PUSH_AND_SHUT, DOOR, MESSAGES, OPENING)).status());
        assertEquals(42, run(door(PUSH_AND_SHUT, MESSAGES, DOOR, OPENING)).status());
    }

    @Test
    void anErrorNoInnerClauseTakesReachesTheOuterCatch() throws Exception {
        assertEquals(42, run(door("""
                  val closed = await spawn Door();
                  try {
                    try { throw! new Stuck("a", 1); } catch (Jammed e) { stdio.println("jammed"); }
                  } catch (Error e) { stdio.println("outer"); }
                  closed.abort_protocol();
                  return Ok(42);
            """, OPENING, MESSAGES, DOOR, ERRORS)).status());
    }

    @Test
    void aCaughtErrorMayNotHideAHandle() throws Exception {
        assertRefused("E_PROTOCOL_HANDLE", door("""
                  val closed = await spawn Door();
                  try { stdio.println("t"); } catch (Jammed closed) { stdio.println("jammed"); } catch (Error e) { stdio.println("e"); }
                  closed.abort_protocol();
                  return Ok(42);
            """, OPENING, MESSAGES, DOOR, ERRORS));
    }

    private static final String ERRORS = """
            define class Jammed extends Error as pub val int code; end
            define class Stuck extends Error as pub val int code; end
            """;

    @Test
    void aMethodMayTakeAndGiveHandles() throws Exception {
        assertEquals(42, run(door("""
                  val helper = new Helper(2);
                  val closed = await spawn Door();
                  val open = (await helper.push(take! closed))?;
                  val (force, next) = (await open.send(new Push(2)))?;
                  helper.leave(take! next);
                  return Ok(force);
                """, OPENING, MESSAGES, DOOR, """
                define class Helper as
                  pub val int factor;
                  pub susp push(rebind ProtocolHandle<Door, Opening, Closed> door): Result<ProtocolHandle<Door, Opening, Open>, RequestError> {
                    val (force, open) = (await door.send(new Push(20 * self.factor)))?;
                    return Ok(take! open);
                  }
                  pub leave(rebind ProtocolHandle<Door, Opening, Open> door): void { door.abort_protocol(); return; }
                end
                """)).status());
    }

    @Test
    void aStepKeepsItsActorWhenTheLocalGetsAnotherHandle() throws Exception {
        assertEquals(List.of("1", "10"), run(door("""
                  let door = await spawn Door();
                  val first = door.send(new Push(1));
                  set door <- await spawn Door();
                  val second = door.send(new Push(10));
                  val (small, one) = (await first).unwrap();
                  one.abort_protocol();
                  val (large, two) = (await second).unwrap();
                  two.abort_protocol();
                  stdio.println(small);
                  stdio.println(large);
                  return Ok(42);
                """, OPENING, MESSAGES, DOOR)).output());
    }

    @Test
    void aHandleHasOnlySend() throws Exception {
        for (String other : List.of("call", "request", "ask"))
            assertRefused("E_PROTOCOL_HANDLE: a protocol handle has send(message), complete_protocol() and abort_protocol()",
                    door(PUSH_AND_SHUT.replaceFirst("send", other), OPENING, MESSAGES, DOOR));
    }

    @Test
    void theActorAndItsHandlesStayInTheirFile() throws Exception {
        assertRefused("must stay in this file", door(PUSH_AND_SHUT, OPENING, MESSAGES, DOOR, """
                pub susp fnc start(): ProtocolHandle<Door, Opening, Closed> { return await spawn Door(); }
                """));
        write("door", OPENING + MESSAGES + DOOR.replace("define actor", "define pub actor"));
        for (String imported : List.of("import actor Door from \"./door.atto\";\n", "import { Door } from \"./door.atto\";\n"))
            assertThrows(RuntimeException.class, () -> run(write("other", imported + """
                    pub susp fnc main(): int { val door = await spawn Door(); return 42; }
                    """)), imported);
    }

    @Test
    void theActorReceivesExactlyTheMessagesOfItsProtocol() throws Exception {
        assertRefused("must receive exactly the messages of Opening",
                door(PUSH_AND_SHUT, OPENING, MESSAGES, DOOR.replace("Push | Shut>", "Push | Close>")));
        assertRefused("E_PROTOCOL_STATE", door(PUSH_AND_SHUT, OPENING, MESSAGES, DOOR.replace("  state {", "  upgrade from (int old_pushes) as |old, s| -> { s.pushes = old.old_pushes; }\n  state {")));
    }

    @Test
    void aRepeatedConditionNeedsItsHandleAtEachTest() throws Exception {
        String finish = """
                fnc finish(rebind ProtocolHandle<Door, Opening, Closed> door): bool {
                  door.abort_protocol();
                  return true;
                }
                """;
        String body = """
                  val first_door = await spawn Door();
                  for (let int i = 0; finish(take! first_door); set i <- i + 1) {
                    %s
                  }
                  return Ok(42);
                """;
        for (String backEdge : List.of("if i == 2 do break; fi", "continue;")) {
            Path file = door(body.formatted(backEdge), OPENING, MESSAGES, DOOR, finish);
            var error = assertThrows(IllegalArgumentException.class,
                    () -> dev.oreslang.parser.Parser.parse(Files.readString(file)));
            assertTrue(error.getMessage().startsWith("E_MOVED: `first_door`"), error.getMessage());
        }
        // The test consumes this handle only once when every path exits.
        assertEquals(42, run(door(body.formatted("break;"), OPENING, MESSAGES, DOOR, finish)).status());
    }

    @Test
    void stagedAnswerThenPanicRetiresTheSessionWithoutRestart() throws Exception {
        Path failed = PROGRAMS.resolve("pass/failed_step.atto");
        for (int attempt = 0; attempt < 8; attempt++)
            assertEquals(new Run(42, List.of("no next step")), run(failed));
    }

    @Test
    void aStreamIsStillRefused() throws Exception {
        assertRefused("E_", door(PUSH_AND_SHUT, OPENING.replace("on Push -> Open replies int\n    on", "on Push -> Open streams int\n    on"), MESSAGES, DOOR));
    }
}
