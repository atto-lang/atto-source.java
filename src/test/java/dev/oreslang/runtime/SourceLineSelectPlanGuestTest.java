package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class SourceLineSelectPlanGuestTest {
    @TempDir Path temporary;
    private static final IsolatePolicy POLICY = IsolatePolicy.developer()
            .withCapabilities(IsolatePolicy.Capability.FILESYSTEM_READ);

    private Path guest(Path log, String body) throws Exception {
        return Files.writeString(temporary.resolve("main.atto"), """
                import namespace fs from std.fs;
                pub susp fnc main(): int {
                  val opened = fs.open_text_tail("%s", 1);
                  if opened.is_err() do return 1; fi
                  val tail = (take! opened).unwrap();
                  tail.release_initial();
                  %s
                }
                """.formatted(log, body));
    }

    private int run(Path entry, Path log, byte[] input, OutputStream err) throws Exception {
        return LinkedProgramRunner.runWithInput(entry, POLICY,
                RuntimePermissions.denyAll().withAllowed(RuntimePermissions.Permission.READ, log.toString()),
                PermissionCheckMode.RUNTIME, ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(input), new ByteArrayOutputStream(), err).exitStatus();
    }

    private static String consume(String name, int index, String expected) {
        return """
                val SelectResult %s = await select fair from plan;
                if %s.index neq %d do set status <- 2; fi
                val payload_%s = take! %s.value;
                if payload_%s.is_err() do set status <- 3;
                else
                  val line_%s = (take! payload_%s).unwrap();
                  if line_%s.is_none() || line_%s.unwrap() neq "%s" do set status <- 4; fi
                fi
                """.formatted(name,name,index,name,name,name,name,name,name,name,expected);
    }

    @Test @Timeout(25)
    void actualGuestReusesFairPlanAndPreservesBothLosingOffers() throws Exception {
        Path tail = Files.createFile(temporary.toRealPath().resolve("tail"));
        Path entry = guest(tail, """
                val plan = SelectPlan.from_list([SelectCase.read(tail), SelectCase.read(stdio.in)]);
                let int status = 42;
                stdio.err.write_line("READY");
                await process.sleep_async(500);
                """ + consume("a", 0, "tail-one") + consume("b", 1, "stdin-one")
                + consume("c", 0, "tail-two") + consume("d", 1, "stdin-two") + """
                plan.close();
                if tail.close().is_err() do return 5; fi
                return status;
                """);
        CountDownLatch ready = new CountDownLatch(1);
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        OutputStream outbound = new OutputStream() {
            @Override public void write(int b) {
                errors.write(b);
                if (errors.toString(StandardCharsets.UTF_8).contains("READY\n")) ready.countDown();
            }
        };
        var host = Executors.newSingleThreadExecutor();
        try {
            var result = host.submit(() -> run(entry, tail, "stdin-one\nstdin-two\n".getBytes(StandardCharsets.UTF_8), outbound));
            assertTrue(ready.await(10, TimeUnit.SECONDS), () -> {
                try { return result.isDone() ? String.valueOf(result.get()) : "guest did not reach plan admission"; }
                catch (Exception e) { return e.toString(); }
            });
            Files.writeString(tail, "tail-one\ntail-two\n", StandardOpenOption.APPEND);
            assertEquals(42, result.get(10, TimeUnit.SECONDS));
            assertEquals("READY\n", errors.toString(StandardCharsets.UTF_8));
        } finally { host.shutdownNow(); }
    }

    @Test @Timeout(25)
    void immediateMissLeavesNoReaderAndPlanCanClose() throws Exception {
        Path tail = Files.createFile(temporary.toRealPath().resolve("tail"));
        Path entry = guest(tail, """
                val plan = SelectPlan.from_list([SelectCase.read(tail)]);
                val miss = try select fair from plan;
                let int status = 42;
                if miss.is_some() do set status <- 2; fi
                plan.close();
                if tail.close().is_err() do return 3; fi
                return status;
                """);
        assertEquals(42, run(entry, tail, new byte[0], new ByteArrayOutputStream()));
    }

    @Test @Timeout(25)
    void immediateWinnerTransfersTypedResultAndRetiredPlanReleasesStdin() throws Exception {
        Path tail = Files.createFile(temporary.toRealPath().resolve("tail"));
        Path entry = guest(tail, """
                val plan = SelectPlan.from_list([SelectCase.read(tail), SelectCase.read(stdio.in)]);
                let int status = 42;
                val ready = try select fair from plan;
                if ready.is_none() do set status <- 2;
                else
                  val selected = (take! ready).unwrap();
                  if selected.index neq 1 do set status <- 3; fi
                  val payload = take! selected.value;
                  if payload.is_err() do set status <- 4;
                  else
                    val line = (take! payload).unwrap();
                    if line.is_none() || line.unwrap() neq "first" do set status <- 5; fi
                  fi
                fi
                plan.close();
                val next = readch stdio.in;
                if next.is_err() do return 6; fi
                val line = (take! next).unwrap();
                if line.is_none() || line.unwrap() neq "second" do return 7; fi
                if tail.close().is_err() do return 8; fi
                return status;
                """);
        assertEquals(42, run(entry, tail, "first\nsecond\n".getBytes(StandardCharsets.UTF_8),
                new ByteArrayOutputStream()));
    }

    @Test void compileRejectsInvalidLifetimesAndPayloadAccess() throws Exception {
        Path tail = Files.createFile(temporary.toRealPath().resolve("tail"));
        String start = "val plan = SelectPlan.from_list([SelectCase.read(tail), SelectCase.read(stdio.in)]); ";
        record Rejected(String code, String source) {}
        for (var rejected : new Rejected[]{
                new Rejected("E_LINE_SELECT_PLAN", "val plan = SelectPlan.from_list([SelectCase.read(tail), SelectCase.read(tail)]); plan.close(); return 0;"),
                new Rejected("E_LINE_SELECT_PLAN", start + "val bad = select fair from plan; plan.close(); return 0;"),
                new Rejected("E_LIFETIME", start + "val borrowed = borrow! tail; plan.close(); return 0;"),
                new Rejected("E_LIFETIME", start + "val closed = tail.close(); plan.close(); return 0;"),
                new Rejected("E_LIFETIME", start + "val moved = take! tail; plan.close(); return 0;"),
                new Rejected("E_LIFETIME", start + "val alias = plan; alias.close(); plan.close(); return 0;"),
                new Rejected("E_LIFETIME", start + "return 0;"),
                new Rejected("E_MOVED", start + "plan.close(); val selected = await select fair from plan; return 0;"),
                new Rejected("E_MOVED", start + "val selected = await select fair from plan; val first = take! selected.value; val twice = take! selected.value; plan.close(); return 0;"),
                new Rejected("E_MOVE_UNPROVEN", start + "val selected = await select fair from plan; val bad = selected.value; plan.close(); return 0;"),
                new Rejected("E_LIFETIME", start + "val line = readch stdio.in; plan.close(); return 0;"),
                new Rejected("E_LIFETIME", "val alias = stdio.in; " + start + "val line = readch alias; plan.close(); return 0;"),
        }) {
            String body = rejected.source();
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> LinkedProgramRunner.validate(guest(tail, body), Map.of()), body);
            assertTrue(failure.getMessage().contains(rejected.code() + ":"),
                    () -> body + ": " + failure.getMessage());
        }
    }
}
