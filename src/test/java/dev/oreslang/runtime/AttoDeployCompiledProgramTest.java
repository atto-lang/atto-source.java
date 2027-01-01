package dev.oreslang.runtime;

import dev.oreslang.compiler.ActorImageCli;
import dev.oreslang.compiler.HttpRootAotCompiler;
import dev.oreslang.runtime.deploy.AttoDeployTestKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.OS;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** atto-deploy and a compiled Atto program in its own process, under load. */
@Timeout(180)
@DisabledOnOs(OS.WINDOWS)
final class AttoDeployCompiledProgramTest {
    private static final int WORKERS = 4;
    private static final String PROGRAM = """
            define actor Counter as
              state { let int count = 0; }
              susp receive(ActorMail<String> mail): void using state.read, state.write {
                val request = http.claim(mail.value);
                val int count = self.handle_state(critical-write |s| -> {
                  set s.count <- s.count + 1;
                  return s.count;
                });
                request.set_header("X-Version", "v1");
                await request.respond(200, "text/plain", to_string(count));
                return;
              }
            end
            pub susp fnc main(): void {
              val counters = http.handler("Counter").pooled(4);
              val server = http.listen("127.0.0.1", 0, 64, 1024, 10000);
              stdio.println(server.port);
              loop {
                val request = await server.accept();
                if request.target eq "/stop" do
                  await request.respond(200, "text/plain", "stop");
                  break;
                else
                  counters.dispatch(borrow! request);
                fi
              }
              await server.shutdown(1000);
              stdio.println(counters.created);
              return;
            }
            """;

    @Test void anOperatorUpgradesARunningProgram() throws Exception {
        // Short, because a socket path may have about 100 bytes, and private to this user.
        Path root = Files.createTempDirectory(Path.of("/tmp"), "atto-prg-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path entry = Files.writeString(root.resolve("main.atto"), PROGRAM), classes = root.resolve("classes"), socket = root.resolve("ctl");
        Path next = Files.writeString(root.resolve("next.atto"), PROGRAM.replace("\"v1\"", "\"v2\"")), image = root.resolve("v2.image");
        String sha256 = ActorImageCli.build(next, "Counter", Map.of(), image);
        String main = HttpRootAotCompiler.compile(entry, Map.of(), classes).binaryName();
        Process program = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-Djava.library.path=" + Path.of("target", "native").toAbsolutePath(),
                "-cp", classes + java.io.File.pathSeparator + System.getProperty("java.class.path"), main,
                "--allow-net-listen=127.0.0.1:0", "--actor-control-socket=" + socket)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        var operator = new AttoDeployOperator(socket, "Counter");
        Queue<AttoLoadClient.Answer> answers = new ConcurrentLinkedQueue<>();
        Queue<Throwable> failures = new ConcurrentLinkedQueue<>();
        List<Thread> senders = new ArrayList<>();
        var load = new Object() { volatile boolean stop; };
        try (var stdout = new BufferedReader(new InputStreamReader(program.getInputStream(), StandardCharsets.UTF_8))) {
            int port = Integer.parseInt(stdout.readLine());
            for (int i = 0; i < 6; i++) {
                senders.add(Thread.ofPlatform().start(() -> {
                    try (var client = new AttoLoadClient(port)) {
                        while (!load.stop) answers.add(client.post("/"));
                    } catch (Throwable broken) {
                        failures.add(broken);
                    }
                }));
            }
            try {
                while (answers.size() < 200) Thread.sleep(10);
                operator.operate(0, "stage", "--image", image.toString(), "--sha256", sha256);
                operator.operate(0, "canary", "--steps", "25,100", "--samples", "200", "--step-timeout", "60");
                assertEquals(sha256, operator.field("stable"));
                int then = answers.size();
                while (answers.size() < then + 200) Thread.sleep(10);
            } finally {
                load.stop = true;
                for (Thread sender : senders) sender.join();
            }
            assertEquals(200, AttoLoadClient.once(port, "/stop").status());
            assertEquals(String.valueOf(WORKERS), stdout.readLine(), "no worker was replaced");
            assertTrue(program.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, program.exitValue());
            assertFalse(Files.exists(socket));
        } finally {
            program.destroyForcibly().waitFor();
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
        assertEquals(List.of(), List.copyOf(failures));
        assertTrue(answers.stream().allMatch(answer -> answer.status() == 200));
        // Each worker counted 1, 2, 3 and so on, across the switch.
        int[] counts = answers.stream().mapToInt(answer -> Integer.parseInt(answer.body())).sorted().toArray();
        int[] times = new int[counts[counts.length - 1] + 1];
        for (int count : counts) times[count]++;
        assertEquals(WORKERS, times[1]);
        for (int count = 2; count < times.length; count++) assertTrue(times[count] >= 1 && times[count] <= times[count - 1], "a worker lost its state at " + count);
        assertEquals("v2", List.copyOf(answers).getLast().version());
        System.out.println("PASS atto-deploy of a compiled program, " + answers.size() + " requests, "
                + (System.getenv("ATTO_DEPLOY") == null ? "protocol only" : "real command"));
    }

    @Test void aRestartedProgramRunsWhatWasPromoted() throws Exception {
        Path root = Files.createTempDirectory(Path.of("/tmp"), "atto-prs-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path store = Files.createDirectory(root.resolve("store"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path entry = Files.writeString(root.resolve("main.atto"), PROGRAM), image = root.resolve("v2.image");
        try {
            var key = new AttoDeployTestKey("Counter");
            Path trust = AttoDeployTestKey.trust(root.resolve("keys"), key.line("test"));
            String sha256 = ActorImageCli.build(Files.writeString(root.resolve("next.atto"), PROGRAM.replace("\"v1\"", "\"v2\"")), "Counter", Map.of(), image);
            // Promotes and is killed, runs to its end, is killed three times, gives the version up.
            String[] versions = {"v1", "v2", "v2", "v2", "v2", "v1"};
            for (int start = 0; start < versions.length; start++) {
                // Compiling it again without a change gives the same build.
                Path classes = root.resolve("classes" + start), socket = root.resolve("ctl");
                String main = HttpRootAotCompiler.compile(entry, Map.of(), classes).binaryName();
                Process program = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "--enable-native-access=ALL-UNNAMED", "-Djava.library.path=" + Path.of("target", "native").toAbsolutePath(),
                        "-cp", classes + java.io.File.pathSeparator + System.getProperty("java.class.path"), main,
                        "--allow-net-listen=127.0.0.1:0", "--actor-control-socket=" + socket, "--actor-control-store=" + store, "--actor-control-trust=" + trust)
                        .redirectError(ProcessBuilder.Redirect.INHERIT).start();
                var operator = new AttoDeployOperator(socket, "Counter");
                try (var stdout = new BufferedReader(new InputStreamReader(program.getInputStream(), StandardCharsets.UTF_8))) {
                    int port = Integer.parseInt(stdout.readLine());
                    var answer = AttoLoadClient.once(port, "/");
                    assertEquals(200, answer.status());
                    assertEquals(versions[start], answer.version(), "start " + start);
                    assertEquals(versions[start].equals("v2") ? sha256 : "host", operator.field("stable"));
                    if (start == 0) {
                        assertEquals("1", operator.field("trusted_keys"));
                        String unsigned = operator.raw("stage", List.of(sha256, image.toString()));
                        assertTrue(unsigned.contains("\nerror\tonly signed images are taken here\n"), unsigned);
                        operator.operate(0, "stage", "--image", image.toString(), "--sha256", sha256, "--signature", key.sign(sha256));
                        operator.operate(0, "traffic", "--percent", "100");
                        operator.operate(0, "promote");
                        assertEquals(sha256, operator.field("after_restart"));
                        Files.delete(image);
                    } else if (start == 1) {
                        assertEquals("1", operator.field("unconfirmed_starts"));
                        assertEquals(200, AttoLoadClient.once(port, "/stop").status());
                        assertTrue(program.waitFor(20, TimeUnit.SECONDS));
                        assertEquals(0, program.exitValue());
                    } else if (start < 5) {
                        assertEquals("" + (start - 1), operator.field("unconfirmed_starts"), "the good end has reset the count");
                    }
                } finally {
                    program.destroyForcibly().waitFor();
                }
            }
        } finally {
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    /**
     * atto-deploy-crash of atto-deploy.rs (docs/STORE_CRASH_CHECK.md there) works out each state
     * that a crash or a power cut can leave in the store, and starts the program on all of them.
     */
    @Test
    @Timeout(900)
    @EnabledIfEnvironmentVariable(named = "ATTO_DEPLOY_CRASH", matches = ".+")
    void noCrashWhileTheStoreIsWrittenLosesAVersion() throws Exception {
        String crash = System.getenv("ATTO_DEPLOY_CRASH");
        Path root = Files.createTempDirectory(Path.of("/tmp"), "atto-pow-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path store = Files.createDirectory(root.resolve("store"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path entry = Files.writeString(root.resolve("main.atto"), PROGRAM), classes = root.resolve("classes");
        try {
            var key = new AttoDeployTestKey("Counter");
            Path trust = AttoDeployTestKey.trust(root.resolve("keys"), key.line("test"));
            String[] digests = new String[4];
            for (int version = 2; version < 4; version++)
                digests[version] = ActorImageCli.build(Files.writeString(root.resolve("next.atto"), PROGRAM.replace("\"v1\"", "\"v" + version + "\"")),
                        "Counter", Map.of(), root.resolve("v" + version));
            String main = HttpRootAotCompiler.compile(entry, Map.of(), classes).binaryName();
            List<String> program = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-XX:TieredStopAtLevel=1",
                    "--enable-native-access=ALL-UNNAMED", "-Djava.library.path=" + Path.of("target", "native").toAbsolutePath(),
                    "-cp", classes + java.io.File.pathSeparator + System.getProperty("java.class.path"), main, "--allow-net-listen=127.0.0.1:0", "--actor-control-trust=" + trust);
            // Two versions on the built-in one; then a start on the stored version that replaces it.
            int[][] lives = {{2, 3}, {2}};
            for (int life = 0; life < lives.length; life++) {
                Path socket = root.resolve("ctl"), before = root.resolve("before" + life), after = root.resolve("after" + life), trace = root.resolve("trace" + life);
                copy(store, before);
                List<String> record = new ArrayList<>(List.of(crash, "record", "--store", store.toString(), "--trace", trace.toString(), "--"));
                record.addAll(program);
                record.addAll(List.of("--actor-control-socket=" + socket, "--actor-control-store=" + store));
                Process running = new ProcessBuilder(record).redirectError(ProcessBuilder.Redirect.INHERIT).start();
                var operator = new AttoDeployOperator(socket, "Counter");
                try (var stdout = new BufferedReader(new InputStreamReader(running.getInputStream(), StandardCharsets.UTF_8))) {
                    assertNotNull(stdout.readLine());
                    assertEquals(life == 0 ? "host" : digests[3], operator.field("stable"));
                    for (int version : lives[life]) {
                        operator.operate(0, "stage", "--image", root.resolve("v" + version).toString(), "--sha256", digests[version], "--signature", key.sign(digests[version]));
                        operator.operate(0, "traffic", "--percent", "100");
                        operator.operate(0, "promote");
                        assertEquals(digests[version], operator.field("after_restart"));
                    }
                } finally {
                    running.descendants().forEach(ProcessHandle::destroyForcibly);
                    running.destroyForcibly().waitFor();
                }
                copy(store, after);
                List<String> check = new ArrayList<>(List.of(crash, "check", "--before", before.toString(), "--trace", trace.toString(), "--after", after.toString(),
                        "--cohort", "Counter", "--jobs", "4"));
                List<String> start = new ArrayList<>(List.of("--"));
                start.addAll(program);
                start.addAll(List.of("--actor-control-socket={socket}", "--actor-control-store={store}"));
                String found = checked(0, check, List.of(), start);
                System.out.println("PASS no crash loses a version, life " + (life + 1) + ": " + found.replaceAll("\\s+", " "));
                // The check can fail: it sees when the first image had not been flushed.
                if (life == 0) assertTrue(checked(1, check, List.of("--ignore-flush", "2"), start).contains("LOST"));
            }
        } finally {
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }

    private static String checked(int code, List<String> check, List<String> options, List<String> program) throws Exception {
        List<String> line = new ArrayList<>(check);
        line.addAll(options);
        line.addAll(program);
        Process run = new ProcessBuilder(line).redirectErrorStream(true).start();
        String text = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(code, run.waitFor(), text);
        return text;
    }

    private static void copy(Path from, Path to) throws Exception {
        Files.createDirectory(to);
        try (var files = Files.list(from)) {
            for (Path file : files.toList()) Files.copy(file, to.resolve(file.getFileName()), java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
        }
    }

    @Test void aProgramThatCannotListenForItsOperatorDoesNotStart() {
        for (String[] options : new String[][]{{"--actor-control-socket=relative"}, {"--actor-control-service=Bad Name"},
                {"--actor-control-store=/tmp"}, {"--actor-control-service=a", "--actor-control-store=relative"},
                {"--actor-control-service=a", "--actor-control-service=b"}, {"--actor-control-trust=/tmp"},
                {"--actor-control-service=a", "--actor-control-trust=/tmp"}, {"--actor-control-service=a", "--actor-control-trust=/dev/null"}}) {
            assertThrows(Exception.class, () -> CompiledHttpGuest.run(options, List.of(), host -> fail("started")));
        }
    }
}
