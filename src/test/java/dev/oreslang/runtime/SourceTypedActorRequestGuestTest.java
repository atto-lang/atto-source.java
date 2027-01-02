package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

final class SourceTypedActorRequestGuestTest {
    @TempDir Path temporary;

    private static final String SOURCE = """
            define class Ping implements UnaryRequest<int> as
              pub val int n;
            end
            define class Probe implements UnaryRequest<bool> as
              pub val bool enabled;
            end
            define serial actor Reader receives Ping | Probe sends int | bool as
              state { let int count = 0; }
              init() using state.write {}
              receive(ActorMail<Ping | Probe> mail): void using state.read {
                val prior = self.handle_state(critical-read |s| -> s.count);
                do match mail.value over
                  on is Ping as val request -> { mail.respond_with(request.n).unwrap(); }
                  on is Probe as val request -> { mail.respond_with(request.enabled).unwrap(); }
                end
              }
            end
            pub susp fnc main() -> int {
              val reader = await spawn Reader();
              val first_pending = reader.send(new Ping(42));
              val second_pending = reader.send(new Probe(true));
              val second = await second_pending;
              val first = await first_pending;
              reader.stop();
              await reader.get_done();
              if !second.unwrap() do return 1; fi
              return first.unwrap();
            }
            """;

    private Path write(String source) throws Exception {
        return Files.writeString(temporary.resolve("main.atto"), source);
    }

    private int run(String source) throws Exception {
        return LinkedProgramRunner.runWithInput(write(source), IsolatePolicy.developer(), RuntimePermissions.denyAll(),
                PermissionCheckMode.RUNTIME, ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(), new ByteArrayOutputStream()).exitStatus();
    }

    @Test @Timeout(15)
    void matchedNominalRequestsReturnIndependentExactTypedReplies() throws Exception {
        assertEquals(42, run(SOURCE));
    }

    @Test @Timeout(15)
    void missingResponseSettlesReplyErrorAndNextRequestStillSucceeds() throws Exception {
        String source = SOURCE.replace("mail.respond_with(request.enabled).unwrap();", "return;")
                .replace("if !second.unwrap() do return 1; fi", "if !second.is_err() do return 1; fi");
        assertEquals(42, run(source));
    }

    @Test @Timeout(15)
    void failedTurnDiscardsAlreadyStagedReply() throws Exception {
        String source = SOURCE.replace("mail.respond_with(request.n).unwrap();",
                        "mail.respond_with(request.n).unwrap(); throw! new Error(\"fail after staging\");")
                .replace("val second_pending = reader.send(new Probe(true));", "")
                .replace("val second = await second_pending;", "")
                .replace("reader.stop();", "").replace("await reader.get_done();", "")
                .replace("if !second.unwrap() do return 1; fi", "if first.is_err() do return 42; fi")
                .replace("return first.unwrap();", "return 1;");
        assertEquals(42, run(source));
    }

    @Test @Timeout(15)
    void stoppedTargetSettlesSendError() throws Exception {
        String source = SOURCE.replace("val first_pending = reader.send(new Ping(42));",
                        "reader.stop(); await reader.get_done(); val first_pending = reader.send(new Ping(42));")
                .replace("reader.stop();\n              await reader.get_done();", "")
                .replace("if !second.unwrap() do return 1; fi", "if !second.is_err() do return 1; fi")
                .replace("return first.unwrap();", "if !first.is_err() do return 2; fi return 42;");
        assertEquals(42, run(source));
    }

    @Test void checkerRejectsBorrowEscapeWrongCorrelationAndDuplicateStage() throws Exception {
        for (String invalid : new String[]{
                SOURCE.replace("mail.respond_with(request.n).unwrap();", "val escaped = take! request; mail.respond_with(escaped.n).unwrap();"),
                SOURCE.replace("mail.respond_with(request.n).unwrap();", "mail.respond_with(true).unwrap();"),
                SOURCE.replace("mail.respond_with(request.n).unwrap();", "mail.respond_with(request.n).unwrap(); mail.respond_with(42).unwrap();"),
                SOURCE.replace("reader.send(new Ping(42))", "reader.send(42)"),
                SOURCE.replace("reader.send(new Ping(42))", "reader.send_async(new Ping(42))"),
                SOURCE.replace("pub val int n;", "pub let int n;")
        }) {
            assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(write(invalid), Map.of()), invalid);
        }
    }

    /** Mail goes to an actor with {@code send} only, whether or not it has an answer. */
    @Test void onlySendReachesAnActor() throws Exception {
        String only = "E_TYPE: actors have no request or ask; write await actor.send(message)";
        assertRefused(only, SOURCE.replace("reader.send(new Ping(42))", "reader.request(new Ping(42))"));
        assertRefused(only, SOURCE.replace("reader.send(new Ping(42))", "reader.ask(new Ping(42), timeout_ms = 5000)"));
        assertRefused(only, plain("sink.request(1);"));
        assertRefused(only, plain("sink.ask(1, timeout_ms = 5);"));
        assertRefused(only, plain("val later = sink.request;"));
        assertRefused("write await actor.send(message)", SOURCE.replace("reader.send(new Ping(42))", "reader.try_send(new Ping(42))"));
        assertRefused("the answer of an actor must be awaited",
                SOURCE.replace("val first_pending = reader.send(new Ping(42));", "reader.send(new Ping(42)); val first_pending = reader.send(new Ping(42));"));
        assertRefused("and timeout_ms = n if it has an answer", SOURCE.replace("reader.send(new Ping(42))", "reader.send(new Ping(42), 5000)"));
        assertRefused("timeout_ms", SOURCE.replace("reader.send(new Ping(42))", "reader.send(new Ping(42), timeout_ms = true)"));
        assertRefused("a message without an answer takes no timeout_ms", plain("sink.send(1, timeout_ms = 5);"));
        assertEquals(42, run(plain("sink.send(1);")));
        assertEquals(42, run(SOURCE.replace("reader.send(new Ping(42))", "reader.send(new Ping(42), timeout_ms = 5000)")));
    }

    /** The names are only taken away from actors. */
    @Test void otherObjectsKeepTheirRequestAskAndSend() throws Exception {
        assertEquals(42, run("""
                define class Ping implements UnaryRequest<int> as pub val int n; end
                define class Desk as
                  pub request(int n): int { return n; }
                  pub ask(int n): int { return n + 1; }
                  pub send(rebind Ping ping): int { return ping.n; }
                end
                pub fnc main(): int {
                  val desk = new Desk();
                  return desk.request(1) + desk.ask(2) + desk.send(new Ping(38));
                }
                """));
    }

    /** The type of the message decides, also for an actor of another file. */
    @Test @Timeout(20) void anImportedActorAnswersASend() throws Exception {
        Files.writeString(temporary.resolve("echo.atto"), """
                define pub class Add implements UnaryRequest<int> as pub val int n; end
                define pub serial actor Echo receives Add sends int as
                  receive(ActorMail<Add> mail): void { mail.respond_with(mail.value.n + 1).unwrap(); }
                end
                """);
        assertEquals(42, run("""
                import class Add from "./echo.atto";
                import actor Echo from "./echo.atto";
                pub susp fnc main(): int {
                  val echo = await spawn Echo();
                  val first = await echo.send(new Add(1));
                  val pending = echo.send(new Add(first.unwrap() + 38), timeout_ms = 5000);
                  val got = await pending;
                  stop! echo;
                  await echo.get_done();
                  return got.unwrap() + 1;
                }
                """));
    }

    /** A send without an answer needs no function that suspends, and the other kind does. */
    @Test @Timeout(20) void aPlainSendWorksInAnOrdinaryFunction() throws Exception {
        String tell = "fnc tell(ActorRef<Sink> sink): int { sink.send(1); return 1; }\n";
        assertEquals(42, run(tell + plain("if tell(sink) neq 1 do return 1; fi")));
        assertRefused("requires a suspending source function",
                SOURCE + "fnc tell(ActorRef<Reader> reader): int { val lost = reader.send(new Ping(1)); return 1; }\n");
    }

    private static String plain(String statement) {
        return """
                define serial actor Sink receives int as
                  receive(ActorMail<int> mail): void { return; }
                end
                pub susp fnc main(): int {
                  val sink = await spawn Sink();
                  %s
                  stop! sink;
                  await sink.get_done();
                  return 42;
                }
                """.formatted(statement);
    }

    private void assertRefused(String why, String source) {
        var refused = assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(write(source), Map.of()), source);
        assertTrue(refused.getMessage().contains(why), refused::getMessage);
    }

    /** One request type, so the reply type is known without a match on the mail. */
    private static String halves(String receive, int total) {
        return """
                define class Number implements UnaryRequest<Answer> as pub val int n; end
                define class Answer as pub val int r; end
                define enum Way { Up, Down }
                fnc half(int n): Option<int> { if n > 3 { return Some(n); } return None; }
                fnc way(int n): Way { if n > 3 { return Way.Up; } return Way.Down; }
                define serial actor Halves receives Number sends Answer as
                  state { let int seen = 0; }
                  receive(ActorMail<Number> mail): void {
                    val int n = mail.value.n;
                    %s
                  }
                end
                pub susp fnc main(): int {
                  val halves = await spawn Halves();
                  val a = (await halves.send(new Number(5))).unwrap();
                  val b = (await halves.send(new Number(2))).unwrap();
                  val c = (await halves.send(new Number(15))).unwrap();
                  val d = (await halves.send(new Number(11))).unwrap();
                  if a.r * 1000 + b.r * 100 + c.r * 10 + d.r neq %d do return 1; fi
                  return 42;
                }
                """.formatted(receive, total);
    }

    private static final String EVERY_PATH = """
            if n > 10 {
              do match way(n - 10) over
                on Up -> { mail.respond_with(new Answer(1)).unwrap(); return; }
                on Down -> { mail.respond_with(new Answer(2)).unwrap(); return; }
              end
            }
            do match half(n) over
              on Some(v) -> { mail.respond_with(new Answer(v)).unwrap(); return; }
              on None -> { mail.respond_with(new Answer(0)).unwrap(); return; }
            end
            """;

    @Test @Timeout(20)
    void everyPathMayReplyOnce() throws Exception {
        assertEquals(42, run(halves(EVERY_PATH, 5012)));
        // A case that does not reply runs on to the reply below it.
        assertEquals(42, run(halves("""
                if n > 11 { mail.respond_with(new Answer(1)).unwrap(); return; }
                do match half(n) over
                  on Some(v) -> { if n == 5 { mail.respond_with(new Answer(v)).unwrap(); return; } }
                  on None -> { mail.respond_with(new Answer(2)).unwrap(); return; }
                end
                mail.respond_with(new Answer(3)).unwrap();
                """, 5213)));
        assertEquals(42, run(halves("mail.respond_with(new Answer(7)).unwrap();", 7777)));
    }

    /** Only the run can tell how often a loop goes round. It refuses a second reply, and the first one counts. */
    @Test @Timeout(15)
    void theResultOfAReplyMayBeKeptAndInspected() throws Exception {
        assertEquals(42, run(SOURCE.replace("mail.respond_with(request.n).unwrap();",
                "val staged = mail.respond_with(request.n); staged.unwrap();")));
        assertEquals(42, run(halves("""
                for (let int i = 0; i < 3; set i <- i + 1) {
                  val told = mail.respond_with(new Answer(i + 7));
                  if told.is_ok() != (i == 0) { return; }
                }
                """, 7777)));
    }

    @Test void aPathThatRepliesTwiceIsRefused() throws Exception {
        for (String receive : new String[]{
                "mail.respond_with(new Answer(1)).unwrap(); mail.respond_with(new Answer(2)).unwrap();",
                "if n > 3 { mail.respond_with(new Answer(1)).unwrap(); } mail.respond_with(new Answer(2)).unwrap();",
                "do match half(n) over on Some(v) -> { mail.respond_with(new Answer(v)).unwrap(); } on None -> { return; } end"
                        + " mail.respond_with(new Answer(2)).unwrap();",
                "mail.respond_with(new Answer(1)).unwrap(); do match half(n) over on Some(v) -> { mail.respond_with(new Answer(v)).unwrap(); return; }"
                        + " on None -> { return; } end",
        }) {
            var refused = assertThrows(IllegalArgumentException.class,
                    () -> LinkedProgramRunner.validate(write(halves(receive, 0)), Map.of()), receive);
            assertTrue(refused.getMessage().contains("more than one reply"), refused::getMessage);
        }
        assertThrows(IllegalArgumentException.class,
                () -> LinkedProgramRunner.validate(write(halves("mail.respond_with(n).unwrap();", 0)), Map.of()));
    }

    private static final String DATA = """
            define pub module data as
              pub define class Row as
                pub val int n;
                pub val String name;
              end
              pub fnc rows(int count): Result<Option<Array<Row>>, String> {
                val mut Array<Row> values = new Array<Row>();
                for (let int i = 0; i < count; set i <- i + 1) {
                  values.add(new Row(i + 40, "row"));
                }
                return Ok(Some(take! values));
              }
            end
            """;

    private static final String GRAPH = """
            import module data from "./data.atto";
            define class Query implements UnaryRequest<Result<Option<Array<data.Row>>, String>> as
              pub val Array<int> ids;
            end
            define class Probe implements UnaryRequest<bool> as
              pub val bool enabled;
            end
            define serial actor Reader receives Query | Probe sends Result<Option<Array<data.Row>>, String> | bool as
              receive(ActorMail<Query | Probe> mail): void {
                do match mail.value over
                  on is Query as val request -> {
                    val response = data.rows(request.ids.get(0));
                    mail.respond_with(take! response).unwrap();
                  }
                  on is Probe as val request -> { mail.respond_with(request.enabled).unwrap(); }
                end
              }
            end
            pub susp fnc main(): int {
              val reader = await spawn Reader();
              val ids = new Array<int>();
              ids.add(3);
              val first_pending = reader.send(new Query(take! ids));
              val second = await reader.send(new Probe(true));
              val first = await first_pending;
              reader.stop();
              await reader.get_done();
              if !second.unwrap() || first.is_err() do return 1; fi
              val inner = (take! first).unwrap();
              if inner.is_err() do return 2; fi
              val optional = (take! inner).unwrap();
              if optional.is_none() do return 3; fi
              val rows = (take! optional).unwrap();
              if rows.size neq 3 do return 4; fi
              if rows.get(2).name neq "row" do return 5; fi
              return rows.get(2).n;
            }
            """;

    @Test @Timeout(20)
    void recursivePayloadsCrossSerialReceiveThroughImportedSourceLoop() throws Exception {
        Files.writeString(temporary.resolve("data.atto"), DATA);
        assertEquals(42, run(GRAPH));
    }

    @Test @Timeout(20)
    void applicationErrorRemainsInsideSuccessfulTransportResult() throws Exception {
        Files.writeString(temporary.resolve("data.atto"), DATA.replace("return Ok(Some(take! values));", "return Err(\"application error\");"));
        String code = GRAPH.replace("if inner.is_err() do return 2; fi", "if inner.is_err() do return 42; fi");
        assertEquals(42, run(code));
    }

    @Test void linkedEffectProofRechecksChangedHelperBodyEvenWithIdenticalApi() {
        String source = DATA.replace("for (let int i = 0; i < count; set i <- i + 1) {\n      values.add(new Row(i + 40, \"row\"));\n    }", "values.add(new Row(42, \"row\"));")
                .replace("define pub module data as", """
                define pub module data as
                  define actor Destination as
                    receive(ActorMail<int> mail): void { return; }
                  end
                """);
        var compiler = new dev.oreslang.compiler.IncrementalCompiler();
        String actorDeclarations = GRAPH.substring(0, GRAPH.indexOf("pub susp fnc main"))
                + "pub fnc main(): int { return 42; }";
        compiler.compileStrictAtto(Map.of("main.atto", actorDeclarations, "data.atto", source));
        String sending = source.replace("val mut Array<Row> values = new Array<Row>();", """
                val destination = spawn Destination();
                destination.send(1);
                val mut Array<Row> values = new Array<Row>();
                """);
        var failure = assertThrows(IllegalArgumentException.class,
                () -> compiler.compileStrictAtto(Map.of("main.atto", actorDeclarations, "data.atto", sending)));
        assertTrue(failure.getMessage().contains("E_TYPED_REQUEST_EFFECT"), failure::getMessage);
        assertEquals(1L, compiler.observeCache().revision(), "failed transitive effect build must not publish");
    }

    @Test void pendingReplyCannotBeAliasedOrAwaitedTwice() throws Exception {
        Files.writeString(temporary.resolve("data.atto"), DATA);
        for (String code : new String[]{
                GRAPH.replace("val second = await reader.send", "val alias = first_pending; val second = await reader.send"),
                GRAPH.replace("val first = await first_pending;", "val first = await first_pending; val duplicate = await first_pending;"),
                GRAPH.replace("val response = data.rows(request.ids.get(0));", "val stolen = take! request.ids; val response = data.rows(stolen.get(0));")
        }) assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(write(code), Map.of()), code);
    }
}
