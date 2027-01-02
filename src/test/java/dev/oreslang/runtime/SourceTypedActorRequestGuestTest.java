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
              val first_pending = reader.request(new Ping(42));
              val second_pending = reader.request(new Probe(true));
              val second = await second_pending;
              val first = await first_pending;
              reader.stop();
              await reader.get_done();
              if !second.unwrap() do return 1; fi
              return first.unwrap();
            }
            """;

    @Test @Timeout(20)
    void namedDeadlineIsCheckedAndZeroSettlesWithoutAdmission() throws Exception {
        String timed = SOURCE.replace("reader.request(new Ping(42))", "reader.ask(new Ping(42), timeout_ms: 5000)")
                .replace("reader.request(new Probe(true))", "reader.ask(new Probe(true), timeout_ms: 0)")
                .replace("!second.unwrap()", "!second.is_err()");
        assertEquals(42, run(timed));
        for (String invalid : new String[]{"timeout_ms: true", "5000", "timeout: 5000"})
            assertThrows(IllegalArgumentException.class, () ->
                    LinkedProgramRunner.validate(write(timed.replace("timeout_ms: 5000", invalid)), Map.of()));
    }

    @Test @Timeout(45)
    void mailboxReportsAdmissionAndRejectsInvalidPolicies() throws Exception {
        String guest = fixture("mailbox");
        assertEquals(42, run(guest.replace("!accepted.is_ok()", "accepted.unwrap().sequence != 0")));
        for (String invalid : new String[]{"capacity: 0", "capacity: 1, capacity: 2", "unknown: 2",
                "capacity: 1, overflow: #reject"}) {
            assertThrows(IllegalArgumentException.class, () ->
                    LinkedProgramRunner.validate(write(guest.replace("capacity: 2", invalid)), Map.of()));
        }
        assertThrows(IllegalArgumentException.class, () ->
                LinkedProgramRunner.validate(write(guest.replace("#reject", "#drop")), Map.of()));
    }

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
                .replace("val second_pending = reader.request(new Probe(true));", "")
                .replace("val second = await second_pending;", "")
                .replace("reader.stop();", "").replace("await reader.get_done();", "")
                .replace("if !second.unwrap() do return 1; fi", "if first.is_err() do return 42; fi")
                .replace("return first.unwrap();", "return 1;");
        assertEquals(42, run(source));
    }

    @Test @Timeout(15)
    void stoppedTargetSettlesSendError() throws Exception {
        String source = SOURCE.replace("val first_pending = reader.request(new Ping(42));",
                        "reader.stop(); await reader.get_done(); val first_pending = reader.request(new Ping(42));")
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
                SOURCE.replace("mail.respond_with(request.n).unwrap();", "val staged = mail.respond_with(request.n); staged.unwrap();"),
                SOURCE.replace("reader.request(new Ping(42))", "reader.request(42)"),
                SOURCE.replace("reader.request(new Ping(42))", "reader.send_async(new Ping(42))"),
                SOURCE.replace("pub val int n;", "pub let int n;")
        }) {
            assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(write(invalid), Map.of()), invalid);
        }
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
              val first_pending = reader.request(new Query(take! ids));
              val second = await reader.request(new Probe(true));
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
                GRAPH.replace("val second = await reader.request", "val alias = first_pending; val second = await reader.request"),
                GRAPH.replace("val first = await first_pending;", "val first = await first_pending; val duplicate = await first_pending;"),
                GRAPH.replace("val response = data.rows(request.ids.get(0));", "val stolen = take! request.ids; val response = data.rows(stolen.get(0));")
        }) assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(write(code), Map.of()), code);
    }

    private static String fixture(String name) throws Exception {
        return Files.readString(Path.of("src/test/resources/actor-api-v1", name + ".atto"));
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "askAndReplyUseCorrelatedOwnedRequests {0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"typed-ask", "correlated", "stopped", "deadline", "mailbox",
            "timers", "timer-after", "timer-periodic", "timer-idle", "pipe-self", "watch", "directory", "behavior", "supervisor-child", "supervisor-temporary", "supervisor-escalation", "supervisor-independent", "supervisor-permanent-zero", "supervisor-timer-failure"})
    @Timeout(45)
    void askAndReplyUseCorrelatedOwnedRequests(String name) throws Exception {
        assertEquals(42, run(fixture(name)));
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "refuseInvalidMail {0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"reject-bare-handler", "reject-request-type", "reject-reply-type",
            "reject-timeout-type", "reject-timeout-positional", "reject-mailbox-zero", "reject-mailbox-drop",
            "reject-mailbox-duplicate", "reject-mailbox-type", "reject-timer-type", "reject-timer-name", "reject-pipe-source", "reject-pipe-mail", "reject-watch-arity", "reject-directory-type", "reject-behavior-type", "reject-behavior-family", "reject-supervisor-child", "reject-policy-parens", "reject-supervisor-status"})
    void refuseInvalidMail(String name) throws Exception {
        var file = write(fixture(name));
        assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(file, Map.of()));
    }

    @Test @Timeout(45)
    void aliasesPreserveUnionCorrelation() throws Exception {
        assertEquals(42, run(SOURCE.replace(".request(", ".ask(").replace(".respond_with(", ".reply(")));
    }
}
