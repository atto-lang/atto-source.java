package dev.oreslang.runtime;

import dev.oreslang.compiler.ActorImageCli;
import dev.oreslang.compiler.ActorProgramAotCompiler;
import dev.oreslang.runtime.deploy.AttoDeployRouteV1;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.OS;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** {@code atto-deploy} and ordinary actors of a directly compiled program, which runs in its own process. */
@Timeout(120)
@DisabledOnOs(OS.WINDOWS)
final class CompiledActorDeployTest {
    /** Each cart counts its messages, so a lost message or a lost state shows as a gap. */
    private static final String PROGRAM = """
            define actor Log as
              receive(ActorMail<String> mail): void { stdio.println(mail.value); }
            end
            define actor Cart as
              state { let int total = 0; let String name = ""; }
              init(String customer, int number): void using state.write {
                val String both = customer + "-" + to_string(number);
                self.handle_state(critical-write |s| -> { set s.name <- both; });
              }
              susp receive(ActorMail<int> mail): void using state.read, state.write {
                val int total = self.handle_state(critical-write |s| -> { set s.total <- s.total + 1; return s.total; });
                val String name = self.handle_state(critical-read |s| -> s.name);
                stdio.println(name + " v1 " + to_string(total));
                await sleep(1ms);
                return;
              }
            end
            pub susp fnc main(): int {
              val a1 = spawn Cart("ann", 1); val a2 = spawn Cart("ann", 2); val b1 = spawn Cart("bob", 1); val b2 = spawn Cart("bob", 2);
              val c1 = spawn Cart("cid", 1); val c2 = spawn Cart("cid", 2); val d1 = spawn Cart("dee", 1); val d2 = spawn Cart("dee", 2);
              for (let int i = 0; i < ROUNDS; set i <- i + 1) {
                a1.send(i); a2.send(i); b1.send(i); b2.send(i); c1.send(i); c2.send(i); d1.send(i); d2.send(i);
                await sleep(5ms);
              }
              return 0;
            }
            """;
    private static final List<String> CUSTOMERS = List.of("ann", "bob", "cid", "dee");

    private Path root;
    private final List<Running> processes = new ArrayList<>();

    @BeforeEach void makeDirectory() throws IOException {
        // Short, because a socket path may have about 100 bytes, and private to this user.
        root = Files.createTempDirectory(Path.of("/tmp"), "atto-act-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    @AfterEach void removeDirectory() throws Exception {
        for (Running running : processes) running.process.destroyForcibly().waitFor();
        try (var files = Files.walk(root)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
        }
    }

    private static final class Running {
        Process process;
        Path socket;
        final List<String> lines = new ArrayList<>();

        synchronized List<String> lines() { return List.copyOf(lines); }
        AttoDeployOperator operator(String actor) { return new AttoDeployOperator(socket, actor); }

        /** The version in the latest line of each cart. */
        Map<String, String> versions() {
            Map<String, String> versions = new HashMap<>();
            for (String line : lines()) {
                String[] words = line.split(" ");
                if (words.length == 3) versions.put(words[0], words[1]);
            }
            return versions;
        }

        /** Each cart counted 1, 2, 3 and so on. */
        void countWithoutGaps() {
            Map<String, Integer> totals = new HashMap<>();
            for (String line : lines()) {
                String[] words = line.split(" ");
                assertEquals(3, words.length, line);
                assertEquals(totals.merge(words[0], 1, Integer::sum), Integer.parseInt(words[2]), line);
            }
            assertEquals(8, totals.size());
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, "nothing happened for 30 seconds");
            Thread.sleep(10);
        }
    }

    private Path source(String text) throws IOException {
        return Files.writeString(root.resolve("s" + System.nanoTime() + ".atto"), text);
    }

    private Running start(String program, String... options) throws Exception {
        int number = processes.size();
        Path classes = root.resolve("classes" + number);
        String main = ActorProgramAotCompiler.compile(source(program), Map.of(), classes).binaryName();
        Running running = new Running();
        running.socket = root.resolve("ctl" + number);
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-Djava.library.path=" + Path.of("target", "native").toAbsolutePath(),
                "-cp", classes + java.io.File.pathSeparator + System.getProperty("java.class.path"), main,
                "--actor-control-socket=" + running.socket));
        command.addAll(List.of(options));
        running.process = new ProcessBuilder(command).redirectError(root.resolve("err" + number).toFile()).start();
        processes.add(running);
        var output = new BufferedReader(new InputStreamReader(running.process.getInputStream(), StandardCharsets.UTF_8));
        Thread.ofPlatform().daemon().start(() -> {
            try {
                for (String line; (line = output.readLine()) != null; ) synchronized (running) { running.lines.add(line); }
            } catch (IOException killed) {
                // The test ends such a program itself.
            }
        });
        await(() -> !running.lines().isEmpty());
        return running;
    }

    private record Image(Path file, String sha256) { }

    private Image image(String program, String actor) throws Exception {
        Path file = root.resolve("i" + System.nanoTime() + ".image");
        return new Image(file, ActorImageCli.build(source(program.replace("ROUNDS", "1")), actor, Map.of(), file));
    }

    private static String[] stage(Image image, String... options) {
        List<String> all = new ArrayList<>(List.of("--image", image.file().toString(), "--sha256", image.sha256()));
        all.addAll(List.of(options));
        return all.toArray(String[]::new);
    }

    @Test void aCanaryReplacesActorsThatGoOnCounting() throws Exception {
        Image next = image(PROGRAM.replace(" v1 ", " v2 "), "Cart");
        Running running = start(PROGRAM.replace("ROUNDS", "400"));
        var operator = running.operator("Cart");
        assertEquals("customer:String,number:int", operator.own("arguments"));
        assertEquals("8", operator.own("members"));
        operator.operate(0, "stage", stage(next));
        operator.operate(0, "canary", "--steps", "50,100", "--samples", "20", "--step-timeout", "30");
        assertEquals(next.sha256(), operator.own("stable"));
        await(() -> running.versions().values().stream().allMatch("v2"::equals));
        assertEquals("0", operator.own("stable_unhealthy"));
        assertTrue(running.process.waitFor(60, TimeUnit.SECONDS));
        assertEquals(0, running.process.exitValue(), Files.readString(root.resolve("err0")));
        await(() -> running.lines().size() == 8 * 400);
        running.countWithoutGaps();
        assertFalse(Files.exists(running.socket));
    }

    /** A guard that calls a function stands in place in the method. The state is the same, so it moves between both. */
    @Test void aGuardMayStartAndStopCallingAFunction() throws Exception {
        String calls = "fnc next(int n): int { return n + 1; }\n" + PROGRAM.replace(" v1 ", " v2 ").replace("set s.total <- s.total + 1;", "set s.total <- next(s.total);");
        Running running = start(PROGRAM.replace("ROUNDS", "400"));
        var operator = running.operator("Cart");
        for (Image next : List.of(image(calls, "Cart"), image(PROGRAM.replace(" v1 ", " v3 "), "Cart"))) {
            operator.operate(0, "stage", stage(next));
            operator.operate(0, "traffic", "--percent", "100");
            await(() -> operator.own("draining").equals("0"));
            more(running, 100);
            operator.operate(0, "promote");
        }
        assertTrue(running.process.waitFor(60, TimeUnit.SECONDS));
        assertEquals(0, running.process.exitValue(), Files.readString(root.resolve("err0")));
        await(() -> running.lines().size() == 8 * 400);
        running.countWithoutGaps();
        assertTrue(running.versions().values().stream().allMatch("v3"::equals));
        assertTrue(running.lines().stream().anyMatch(line -> line.contains(" v2 ")));
    }

    @Test void aShareCanMeanCustomers() throws Exception {
        Running running = start(PROGRAM.replace("ROUNDS", "20000"));
        var operator = running.operator("Cart");
        Image next = image(PROGRAM.replace(" v1 ", " v2 "), "Cart");
        operator.operate(0, "stage", stage(next, "--key-argument", "customer"));
        assertEquals("argument:1", operator.own("key"));
        operator.operate(0, "traffic", "--percent", "50");
        long salt = Long.parseUnsignedLong(next.sha256().substring(0, 16), 16);
        Map<String, String> expected = new HashMap<>();
        for (String customer : CUSTOMERS) for (int number = 1; number <= 2; number++)
            expected.put(customer + "-" + number, AttoDeployRouteV1.bucket(salt, AttoDeployRouteV1.textKey(customer)) < 5000 ? "v2" : "v1");
        await(() -> running.versions().equals(expected));
        assertEquals("" + expected.values().stream().filter("v2"::equals).count(), operator.own("on_candidate"));
        operator.operate(0, "rollback");
        await(() -> running.versions().values().stream().allMatch("v1"::equals));
        operator.operate(0, "abort");
        assertEquals("none", operator.own("candidate"));
        running.countWithoutGaps();
    }

    @Test void aVersionThatFailsIsTakenBack() throws Exception {
        Running running = start(PROGRAM.replace("ROUNDS", "20000"));
        var operator = running.operator("Cart");
        // It waits first, so its message fails in a later step of the receive. Each 64th does:
        // an actor that fails four times before the canary notices would end.
        Image broken = image(PROGRAM.replace("return;\n  }", "let int k = mail.value; while k > 63 do set k <- k - 64; done if k eq 0 do throw! new Error(\"too many\"); fi\n    return;\n  }")
                .replace(" v1 ", " v2 "), "Cart");
        operator.operate(0, "stage", stage(broken));
        operator.operate(1, "canary", "--steps", "50,100", "--samples", "1000000", "--step-timeout", "30");
        assertEquals("rolled-back", operator.own("canary"));
        assertEquals("host", operator.own("stable"));
        int then = running.lines().size();
        await(() -> running.lines().size() > then + 80);
        assertTrue(running.lines().stream().skip(then).allMatch(line -> line.contains(" v1 ")));
        running.countWithoutGaps();
    }

    /** Fails on each message before it has done anything. */
    private static final String BROKEN = PROGRAM.replace("    val int total = self", "    if mail.value > -1 do throw! new Error(\"broken\"); fi\n    val int total = self").replace(" v1 ", " v2 ");

    /** The program, whose carts have many messages waiting from the start. */
    private static String busy(String program) {
        return program.replace("  for (let int i = 0;", "  for (let int k = 0; k < 200; set k <- k + 1) { a1.send(k); b1.send(k); c1.send(k); d1.send(k); }\n  for (let int i = 0;");
    }

    @Test void aVersionThatFailsAtOnceEndsNoActor() throws Exception {
        Running running = start(busy(PROGRAM).replace("ROUNDS", "20000"));
        var operator = running.operator("Cart");
        Image broken = image(busy(BROKEN), "Cart");
        operator.operate(0, "stage", stage(broken));
        operator.operate(1, "canary", "--steps", "100", "--samples", "1000000", "--step-timeout", "30");
        assertEquals("rolled-back", operator.own("canary"));
        assertEquals("8", operator.own("members"));
        int then = running.lines().size();
        await(() -> running.lines().stream().skip(then).map(line -> line.split(" ")[0]).distinct().count() == 8);
        running.countWithoutGaps();
        assertFalse(Files.readString(root.resolve("err0")).contains(" ended "), Files.readString(root.resolve("err0")));
    }

    @Test void withoutACanaryEachActorGoesBackByItself() throws Exception {
        Running running = start(PROGRAM.replace("ROUNDS", "20000"));
        var operator = running.operator("Cart");
        Image broken = image(BROKEN, "Cart");
        operator.operate(0, "stage", stage(broken));
        operator.operate(0, "traffic", "--percent", "100");
        await(() -> operator.own("candidate_unhealthy").equals("8"));
        int then = running.lines().size();
        await(() -> running.lines().size() > then + 800); // some seconds, in which nobody tries it again
        running.countWithoutGaps();
        String errors = Files.readString(root.resolve("err0"));
        assertEquals(8, errors.lines().filter("actor Cart went back to its earlier code"::equals).count(), errors);
        assertFalse(errors.contains(" ended "), errors);
        operator.operate(0, "rollback");
        operator.operate(0, "abort");
        assertEquals("0", operator.own("stable_unhealthy"));
    }

    @Test void aTrialCanBeTurnedOff() throws Exception {
        Running running = start(PROGRAM.replace("ROUNDS", "20000"), "--actor-trial-receives=0", "--actor-trial-ms=0");
        var operator = running.operator("Cart");
        operator.operate(0, "stage", stage(image(BROKEN, "Cart")));
        operator.operate(0, "traffic", "--percent", "100");
        Path errors = root.resolve("err0");
        await(() -> {
            try { return Files.readString(errors).contains("actor Cart ended after a failure: broken"); }
            catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
        });
        assertFalse(Files.readString(errors).contains("went back"));
    }

    /** Version 2 of PROGRAM: both fields have new names, and there is one more. */
    private static String renamed(String visits) {
        return PROGRAM.replace("ROUNDS", "1").replace(" v1 ", " v2 ").replace("s.total", "s.visits").replace("s.name", "s.label")
                .replace("state { let int total = 0; let String name = \"\"; }", """
                        state { let int visits = 0; let String label = ""; let bool moved = false; }
                          upgrade from (String name, int total) as |old, s| -> {
                            s.visits = VISITS;
                            s.label = if old.total > 0 then old.name + "!" else old.name fi;
                            s.moved = true;
                          }
                          downgrade to (int total, String name) as |now, s| -> {
                            s.total = now.visits;
                            s.name = if now.moved then "back" else now.label fi;
                          }""".replace("VISITS", visits));
    }

    @Test void upgradeBlocksCarryTheStateThereAndBack() throws Exception {
        Running running = start(PROGRAM.replace("ROUNDS", "20000"));
        var operator = running.operator("Cart");
        await(() -> running.versions().size() == 8);
        operator.operate(0, "stage", stage(image(renamed("old.total"), "Cart")));
        operator.operate(0, "traffic", "--percent", "100");
        await(() -> operator.own("draining").equals("0"));
        int then = running.lines().size();
        await(() -> running.lines().size() > then + 100);
        int until = running.lines().size();
        operator.operate(0, "rollback");
        await(() -> operator.own("draining").equals("0"));
        int after = running.lines().size();
        await(() -> running.lines().size() > after + 100);
        running.process.destroyForcibly().waitFor();
        // The state of each cart counts on under three names, of which each tells which block gave it.
        Map<String, Integer> totals = new HashMap<>();
        assertTrue(running.lines().subList(then, until).stream().allMatch(line -> line.contains("! v2 ")), () -> running.lines().get(then));
        assertTrue(running.lines().subList(after, running.lines().size()).stream().allMatch(line -> line.startsWith("back v1 ")), () -> running.lines().get(after));
        for (String line : running.lines()) {
            String[] words = line.split(" ");
            totals.merge(words[2], 1, Integer::sum);
        }
        // Eight carts that each count 1, 2, 3 and so on print each number eight times, but for the last ones.
        int full = totals.keySet().stream().mapToInt(Integer::parseInt).max().orElseThrow() - 20;
        for (int number = 1; number <= full; number++) assertEquals(8, totals.get(String.valueOf(number)), "number " + number);
    }

    /**
     * The upgrade gave each cart a name with "!". Without the lines that have it, each cart counted 1, 2, 3 and so on,
     * as if they had never been. They went on counting from there too.
     */
    private static void countedAsIfNeverUpgraded(List<String> lines) {
        Map<String, List<Integer>> kept = new HashMap<>(), lost = new HashMap<>();
        for (String line : lines) {
            String[] words = line.split(" ");
            if (!words[0].startsWith("eve")) (words[0].endsWith("!") ? lost : kept).computeIfAbsent(words[0].replace("!", ""), cart -> new ArrayList<>())
                    .add(Integer.parseInt(words[2]));
        }
        assertEquals(8, kept.size());
        assertEquals(kept.keySet(), lost.keySet());
        kept.forEach((cart, numbers) -> {
            assertEquals(java.util.stream.IntStream.rangeClosed(1, numbers.size()).boxed().toList(), numbers, cart);
            int from = lost.get(cart).getFirst();
            assertEquals(java.util.stream.IntStream.range(from, from + lost.get(cart).size()).boxed().toList(), lost.get(cart), cart);
            assertTrue(from > 1 && from < numbers.size(), cart);
        });
    }

    private void more(Running running, int lines) throws InterruptedException {
        int now = running.lines().size();
        await(() -> running.lines().size() > now + lines);
    }

    @Test void theStateFromBeforeAnUpgradeComesBack() throws Exception {
        Running running = start(PROGRAM.replace("ROUNDS", "20000"));
        var operator = running.operator("Cart");
        await(() -> running.versions().size() == 8);
        more(running, 50);
        // This version declares no way back, and needs none.
        operator.operate(0, "stage", stage(image(renamed("old.total").replaceFirst("(?s)downgrade to.*?fi;\\s*}", ""), "Cart")));
        operator.operate(0, "traffic", "--percent", "100");
        await(() -> operator.own("draining").equals("0"));
        more(running, 100);
        operator.operate(1, "rollback");
        String epoch = operator.own("epoch"), refusal = operator.operate(1, "rollback", "--lose-changes", "5");
        assertTrue(refusal.contains("has changed its state") && refusal.contains("ROLLBACK_UNAVAILABLE"), refusal);
        assertEquals(List.of(epoch, "8", "10000"), List.of(operator.own("epoch"), operator.own("on_candidate"), operator.own("candidate_bps")));
        String done = operator.operate(0, "rollback", "--lose-changes", "1000000");
        assertTrue(done.contains("\nrestored\t8\ncarried\t0\n") && done.contains("\nmoved_to_stable\t8\n"), done);
        await(() -> operator.own("draining").equals("0"));
        more(running, 200);
        assertEquals("0", operator.own("stable_unhealthy"));
        operator.operate(0, "abort");
        running.process.destroyForcibly().waitFor();
        countedAsIfNeverUpgraded(running.lines());
    }

    @Test void theStateFromBeforeAnUpgradeComesBackAfterAPlainRollbackToo() throws Exception {
        // One more cart now and then, which may start on version 2 and then has no earlier state. The trial does not end by itself.
        Running running = start(PROGRAM.replace("ROUNDS", "20000").replace("await sleep(5ms);",
                "await sleep(5ms);\n    if Integer.rem(i, 50) == 0 do val late = spawn Cart(\"eve\", i); late.send(i); fi"), "--actor-trial-ms=600000");
        var operator = running.operator("Cart");
        await(() -> running.versions().size() >= 8);
        operator.operate(0, "stage", stage(image(renamed("old.total").replace("\"back\"", "now.label"), "Cart")));
        operator.operate(0, "traffic", "--percent", "100");
        await(() -> running.lines().stream().anyMatch(line -> line.startsWith("eve") && line.contains(" v2 ")));
        operator.operate(0, "rollback");
        operator.operate(0, "abort");
        await(() -> operator.own("draining").equals("0"));
        more(running, 100);
        assertTrue(running.lines().stream().anyMatch(line -> line.startsWith("ann-1! v1 ")), "the work since is kept");
        String done = operator.operate(0, "rollback", "--lose-changes", "1000000");
        assertTrue(done.contains("\ncarried\t0\n") && done.contains("\nmoved_to_stable\t0\n") && !done.contains("\nrestored\t0\n"), done);
        await(() -> operator.own("draining").equals("0"));
        more(running, 200);
        running.process.destroyForcibly().waitFor();
        countedAsIfNeverUpgraded(running.lines());
    }

    @Test void aBlockThatFailsLeavesTheActorAsItWas() throws Exception {
        Running running = start(PROGRAM.replace("ROUNDS", "20000"));
        var operator = running.operator("Cart");
        await(() -> running.versions().size() == 8);
        operator.operate(0, "stage", stage(image(renamed("Integer.div_trunc(7, old.total - old.total)"), "Cart")));
        operator.operate(0, "traffic", "--percent", "100");
        await(() -> operator.own("candidate_unhealthy").equals("8"));
        int then = running.lines().size();
        await(() -> running.lines().size() > then + 100);
        assertEquals(Set.of("v1"), Set.copyOf(running.versions().values()));
        running.countWithoutGaps();
    }

    /** atto-deploy with the compiler of this repository: it finds out what changed, builds it and brings it there. */
    @Test @EnabledIfEnvironmentVariable(named = "ATTO_DEPLOY", matches = ".+") void aReleaseBuildsFromSource() throws Exception {
        String program = PROGRAM.replace("ROUNDS", "20000");
        Path first = source(program), second = source(program.replace(" v1 ", " v2 "));
        Path other = source(program.replace("ActorMail<int>", "ActorMail<String>").replaceAll("\\.send\\(i\\)", ".send(\"x\")"));
        Running running = start(program);
        assertTrue(tool(0, "changed", running, second).contains("\nchanged\tCart\nmain\tunchanged\n"));
        tool(0, "release", running, second, "--from", first.toString());
        await(() -> Set.copyOf(running.versions().values()).equals(Set.of("v2")));
        assertTrue(tool(1, "release", running, other, "--from", second.toString()).contains("NO_ORDER"));
        tool(0, "release", running, first, "--from", second.toString());
        await(() -> Set.copyOf(running.versions().values()).equals(Set.of("v1")));
        running.countWithoutGaps();
    }

    /** UPGRADE-06 in atto-spec conformance/actor-hot-upgrade-v1.json. */
    @Test @EnabledIfEnvironmentVariable(named = "ATTO_DEPLOY", matches = ".+") void onlyActorsCanBeDeployed() throws Exception {
        Running running = start(PROGRAM.replace("ROUNDS", "20000"));
        var operator = running.operator("Cart");
        String before = operator.own("epoch");
        for (String program : List.of("pub fnc Cart(int n): int { return n * 2; }\n\npub fnc main(): int { return Cart(4); }\n",
                "define class Cart as\n  let int n = 1;\n  pub twice(): int { return self.n * 2; }\nend\n\npub fnc main(): int { val c = new Cart(); return c.twice(); }\n")) {
            String answer = tool(2, "stage", running, source(program), "--cohort", "Cart");
            assertTrue(answer.contains("unknown actor Cart") && answer.contains("no action taken"), answer);
        }
        assertEquals(List.of("none", before), List.of(operator.own("candidate"), operator.own("epoch")));
        assertTrue(running.versions().values().stream().allMatch("v1"::equals));
    }

    private static String tool(int code, String verb, Running running, Path source, String... options) throws Exception {
        List<String> line = new ArrayList<>(List.of(System.getenv("ATTO_DEPLOY"), verb, "--socket", running.socket.toString(),
                "--source", source.toString(), "--compiler", "atto-java"));
        line.addAll(List.of(options));
        var builder = new ProcessBuilder(line).redirectErrorStream(true);
        builder.environment().putAll(Map.of("JAVA_HOME", System.getProperty("java.home"), "ATTO_JAVA_CLASSPATH", System.getProperty("java.class.path"),
                "ATTO_JAVA", Path.of("scripts", "atto-java").toAbsolutePath().toString()));
        Process run = builder.start();
        String text = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(code, run.waitFor(), text);
        return text;
    }

    /** The digest in the compiler's line that starts with this. */
    private String compilerSays(String program, String start) throws Exception {
        return ActorProgramAotCompiler.describe(source(program), Map.of()).lines().filter(line -> line.startsWith(start + "\t"))
                .findFirst().orElseThrow().substring(start.length() + 1);
    }

    @Test void inspectSaysWhatCodeRuns() throws Exception {
        Running running = start(PROGRAM.replace("ROUNDS", "20000"));
        var operator = running.operator("Cart");
        String before = operator.own("stable_code");
        assertEquals(compilerSays(PROGRAM.replace("ROUNDS", "20000"), "actor\tCart"), before);
        assertEquals(compilerSays(PROGRAM.replace("ROUNDS", "20000"), "main"), operator.field("main_code"));
        assertEquals(dev.oreslang.runtime.deploy.AttoRuntimeCodeV1.ofRuntime(), operator.field("runtime_code"));
        assertEquals("", operator.own("candidate_code"));
        operator.operate(0, "stage", stage(image(PROGRAM.replace(" v1 ", " v2 "), "Cart")));
        String after = operator.own("candidate_code");
        assertEquals(compilerSays(PROGRAM.replace("ROUNDS", "1").replace(" v1 ", " v2 "), "actor\tCart"), after);
        assertNotEquals(before, after);
        assertEquals(before, operator.own("stable_code"));
        operator.operate(0, "traffic", "--percent", "100");
        await(() -> operator.own("draining").equals("0"));
        operator.operate(0, "promote");
        assertEquals(after, operator.own("stable_code"));
    }

    /** One actor whose first message takes a minute. */
    private static final String SLOW = """
            define serial actor Slow as
              state { let int seen = 0; }
              susp receive(ActorMail<int> mail): void using state.write {
                val int seen = self.handle_state(critical-write |s| -> { set s.seen <- s.seen + 1; return s.seen; });
                stdio.println("v1 " + to_string(seen));
                if mail.value eq 0 do await sleep(60000); fi
                return;
              }
            end
            pub susp fnc main(): int {
              val slow = spawn Slow();
              for (let int i = 0; i < 20000; set i <- i + 1) { if i < 3 do slow.send(i); fi await sleep(5ms); }
              return 0;
            }
            """;

    @Test void theDrainPolicySaysWhatHappensToOldWork() throws Exception {
        Running running = start(SLOW, "--actor-drain-ms=300");
        var operator = running.operator("Slow");
        Image next = image(SLOW.replace("\"v1 ", "\"v2 "), "Slow");
        operator.operate(0, "stage", stage(next));
        operator.operate(0, "traffic", "--percent", "100");
        assertEquals("1", operator.own("draining"));
        Thread.sleep(700);
        // The message is not cancelled, and the actor is tried again.
        assertEquals(List.of("v1 1"), running.lines());
        assertEquals("0", operator.own("receives_cancelled"));
        operator.operate(1, "promote");
        operator.operate(0, "rollback");
        operator.operate(0, "abort");
        operator.operate(0, "stage", stage(next, "--drain-policy", "cancel"));
        assertEquals("cancel", operator.own("drain"));
        operator.operate(0, "traffic", "--percent", "100");
        await(() -> running.lines().equals(List.of("v1 1", "v2 2", "v2 3")));
        await(() -> operator.own("draining").equals("0"));
        assertEquals("1", operator.own("receives_cancelled"));
        assertEquals("0", operator.own("messages_lost"));
        operator.operate(0, "promote");
        assertEquals(next.sha256(), operator.own("stable"));
    }

    @Test void aCancelledReceiveRunsItsFinallyBlocksFirst() throws Exception {
        String program = SLOW.replace("if mail.value eq 0 do await sleep(60000); fi", """
                if mail.value eq 0 {
                      try {
                        try { await sleep(60000); stdio.println("woke up"); }
                        catch (e) { stdio.println("caught"); }
                        finally { stdio.println("inner"); await sleep(20); stdio.println("inner end"); }
                        stdio.println("went on");
                      } finally { await sleep(20); stdio.println("outer"); }
                    }""");
        Running running = start(program, "--actor-drain-ms=300", "--actor-drain-policy=cancel");
        var operator = running.operator("Slow");
        operator.operate(0, "stage", stage(image(program.replace("\"v1 ", "\"v2 "), "Slow")));
        operator.operate(0, "traffic", "--percent", "100");
        await(() -> running.lines().equals(List.of("v1 1", "inner", "inner end", "outer", "v2 2", "v2 3")));
        await(() -> operator.own("draining").equals("0"));
        assertEquals("1", operator.own("receives_cancelled"));
        assertEquals("0", operator.own("messages_lost"));
    }

    @Test void whatDoesNotFitIsRefusedBeforeAnActorChanges() throws Exception {
        Running running = start(PROGRAM.replace("ROUNDS", "20000"));
        var operator = running.operator("Cart");
        Image next = image(PROGRAM.replace(" v1 ", " v2 "), "Cart");
        Map<Image, String> refusals = new java.util.LinkedHashMap<>();
        refusals.put(image(PROGRAM, "Cart"), "runs already");
        refusals.put(image(PROGRAM.replace("String customer, int number", "String customer, int number, bool big")
                .replaceAll("(spawn Cart\\(\"\\w+\", \\d)", "$1, true"), "Cart"), "it has other start values: customer:String,number:int,big:other");
        refusals.put(image(PROGRAM, "Log"), "the image is for actor Log");
        refusals.put(image("define actor More as\n  receive(ActorMail<int> mail): void { return; }\nend\n"
                + PROGRAM.replace("await sleep(1ms);", "val more = spawn More(); more.send(1); await sleep(1ms);"), "Cart"),
                "it uses actor More, which this program does not have");
        for (var refusal : refusals.entrySet()) {
            String answer = operator.operate(1, "stage", stage(refusal.getKey()));
            assertTrue(answer.contains(refusal.getValue()), refusal.getValue() + "\n" + answer);
        }
        String answer = operator.raw("stage", List.of(next.sha256(), next.file().toString(), "argument:3"));
        assertTrue(answer.contains("actor Cart has no int or String as start argument 3"), answer);
        for (String option : List.of("argument:0", "argument:x", "drain:later", "what")) {
            answer = operator.raw("stage", List.of(next.sha256(), next.file().toString(), option));
            assertTrue(answer.contains("malformed request"), option + "\n" + answer);
        }
        assertEquals("none", operator.own("candidate"));
        assertTrue(running.versions().values().stream().allMatch("v1"::equals));
    }

    @Test void aVersionWithMoreStateTakesAllActorsOrNone() throws Exception {
        Running running = start(PROGRAM.replace("ROUNDS", "20000"));
        var operator = running.operator("Cart");
        Image next = image(PROGRAM.replace("let int total = 0;", "let int total = 0; let int bonus = 7;")
                .replace("set s.total <- s.total + 1; return s.total;", "set s.total <- s.total + s.bonus - 6; return s.total;")
                .replace(" v1 ", " v2 "), "Cart");
        operator.operate(0, "stage", stage(next));
        operator.operate(1, "canary", "--steps", "50,100", "--samples", "20", "--step-timeout", "30");
        operator.operate(1, "traffic", "--percent", "50");
        assertEquals("0", operator.own("on_candidate"));
        operator.operate(0, "traffic", "--percent", "100");
        await(() -> running.versions().values().stream().allMatch("v2"::equals));
        operator.operate(1, "rollback");
        operator.operate(0, "promote");
        running.countWithoutGaps();
    }

    @Test void actorsThatComeAndGoStartOnTheRightVersion() throws Exception {
        String program = """
                define actor Short as
                  state { let int seen = 0; }
                  init(int first): void using state.write { self.handle_state(critical-write |s| -> { set s.seen <- first; }); }
                  susp receive(ActorMail<int> mail): void using state.read {
                    await sleep(2ms);
                    stdio.println("s" + to_string(self.handle_state(critical-read |s| -> s.seen)) + " v1 " + to_string(mail.value));
                    return;
                  }
                end
                pub susp fnc main(): int {
                  for (let int i = 0; i < 1500; set i <- i + 1) {
                    val short = spawn Short(i);
                    short.send(1); short.send(2);
                    stop! short;
                    await sleep(3ms);
                  }
                  return 0;
                }
                """;
        Image next = image(program.replace(" v1 ", " v2 "), "Short");
        Running running = start(program);
        var operator = running.operator("Short");
        operator.operate(0, "stage", stage(next, "--key-argument", "first"));
        operator.operate(0, "canary", "--steps", "30,100", "--samples", "60", "--step-timeout", "30");
        assertEquals(next.sha256(), operator.own("stable"));
        assertTrue(Integer.parseInt(operator.own("members")) < 50, "ended actors are forgotten");
        int then = running.lines().size();
        await(() -> running.lines().size() > then + 50);
        assertTrue(running.lines().getLast().contains(" v2 "));
        assertTrue(running.process.waitFor(60, TimeUnit.SECONDS));
        assertEquals(0, running.process.exitValue(), Files.readString(root.resolve("err0")));
        await(() -> running.lines().size() == 3000);
        assertEquals(3000, running.lines().stream().map(line -> line.replaceAll(" v[12] ", " ")).distinct().count());
    }

    /**
     * Keep starting actors through all five promotions. Stop seals the mailbox but returns before
     * initialization and delivery finish. Wait for retirement so slow initializers cannot build
     * a backlog at each deployment. The 1 ms sleeps keep the producer alive for the 120 s test deadline.
     */
    @Test void actorsThatAreJustStartingHoldNothingUp() throws Exception {
        String program = """
                define actor Heavy as
                  state { let int seen = 0; }
                  init(int first): void using state.write {
                    let int n = 0;
                    for (let int i = 0; i < 3000000; set i <- i + 1) { set n <- i - n; }
                    val int all = n + first;
                    self.handle_state(critical-write |s| -> { set s.seen <- all; });
                  }
                  receive(ActorMail<int> mail): void { stdio.println("v1 " + to_string(mail.value)); return; }
                end
                pub susp fnc main(): int {
                  for (let int i = 0; i < 120000; set i <- i + 1) {
                    val heavy = spawn Heavy(i);
                    heavy.send(i);
                    stop! heavy;
                    await heavy.get_done();
                    await sleep(1ms);
                  }
                  return 0;
                }
                """;
        Running running = start(program);
        var operator = running.operator("Heavy");
        await(() -> running.lines().size() > 3);
        for (int round = 0; round < 5; round++) {
            String version = "v" + (round + 2) + " ";
            Image next = image(program.replace("v1 ", version), "Heavy");
            operator.operate(0, "stage", stage(next));
            operator.operate(0, "canary", "--steps", "100", "--samples", "1", "--step-timeout", "20");
            assertEquals(next.sha256(), operator.own("stable"));
            await(() -> running.lines().getLast().startsWith(version));
        }
        // One admitted message per actor, in order, through the last promoted version.
        var messages = running.lines();
        for (int i = 0; i < messages.size(); i++) {
            assertEquals(Integer.toString(i), messages.get(i).split(" ")[1], messages.get(i));
        }
        assertTrue(messages.getLast().startsWith("v6 "));
    }

    /** About twenty are always finishing their last messages, so each change of the traffic meets some. */
    @Test void actorsThatAreEndingSayNothingAboutTheNewVersion() throws Exception {
        String program = """
                define actor Ending as
                  susp receive(ActorMail<int> mail): void {
                    await sleep(60ms);
                    stdio.println("v1 " + to_string(mail.value));
                    return;
                  }
                end
                pub susp fnc main(): int {
                  for (let int i = 0; i < 20000; set i <- i + 1) {
                    val ending = spawn Ending();
                    ending.send(i);
                    stop! ending;
                    await sleep(3ms);
                  }
                  return 0;
                }
                """;
        Running running = start(program);
        var operator = running.operator("Ending");
        await(() -> running.lines().size() > 10);
        for (int round = 0; round < 3; round++) {
            operator.operate(0, "stage", stage(image(program.replace("v1 ", "v" + (round + 2) + " "), "Ending")));
            operator.operate(0, "canary", "--steps", "50,100", "--samples", "20", "--step-timeout", "20");
        }
        await(() -> running.lines().getLast().startsWith("v4 "));
    }

    @Test void aRestartedProgramRunsWhatWasPromoted() throws Exception {
        Path store = Files.createDirectory(root.resolve("store"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Image next = image(PROGRAM.replace(" v1 ", " v2 "), "Cart");
        Running first = start(PROGRAM.replace("ROUNDS", "20000"), "--actor-control-store=" + store);
        var operator = first.operator("Cart");
        operator.operate(0, "stage", stage(next));
        operator.operate(0, "traffic", "--percent", "100");
        await(() -> first.versions().values().stream().allMatch("v2"::equals));
        operator.operate(0, "promote");
        assertEquals(next.sha256(), operator.own("after_restart"));
        first.process.destroyForcibly().waitFor();
        Running second = start(PROGRAM.replace("ROUNDS", "20000"), "--actor-control-store=" + store);
        await(() -> second.lines().size() > 20);
        assertTrue(second.lines().stream().allMatch(line -> line.contains(" v2 ")), () -> second.lines().toString());
        assertEquals(next.sha256(), second.operator("Cart").own("stable"));
    }
}
