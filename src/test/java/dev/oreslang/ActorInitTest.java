package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
final class ActorInitTest {
    private static String fixture() throws Exception {
        try (var stream = ActorInitTest.class.getResourceAsStream("/actor-init/snapshot.atto")) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String run(String program) throws Exception {
        return run(program, new ByteArrayOutputStream());
    }

    private static String run(String program, ByteArrayOutputStream err) throws Exception {
        var out = new ByteArrayOutputStream();
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).err(err).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, program, "actor-init.ores")
                    .mimeType(OresLanguage.MIME_TYPE).build());
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static String configured() throws Exception {
        return fixture().replace("init { int seed; int step; }",
                "config { int step; } init { int seed; }")
            .replace("data.step", "self.config.step")
            .replace("init { step = step; seed = 40; }", "config { step = step; } init { seed = 40; }")
            .replace("init { seed = 40; step = step; }", "init { seed = 40; } config { step = step; }");
    }

    @Test void explicitConfigurationIsAnIndependentSnapshot() throws Exception {
        var program = configured()
                .replace("s.count = data.seed + self.config.step;", "s.count = data.seed;")
                .replace("s.count));", "s.count) + self.config.step);");
        assertEquals("42|49", run(program));
    }

    @Test void selectiveInheritanceSurvivesStartup() throws Exception {
        String program;
        try (var stream = ActorInitTest.class.getResourceAsStream("/actor-init/config.atto")) {
            program = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertEquals("hello!true42", run(program));
        for (String invalid : new String[]{
            program.replace("step; label;", "step; unrelated;"),
            program.replace("String label; int unrelated;", "int unrelated;"),
            program.replace("int step; bool trace;", "bool step; bool trace;")
        }) assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(invalid)));
        var duplicate = program.replace("trace = true;", "trace = true; step = 5;");
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(duplicate)));
    }

    @Test void invalidConfigFailsBeforeExecution() throws Exception {
        for (String invalid : new String[]{"", "config { other = 2; }", "config { step = true; }",
                "inherit { step; }", "config { step = 2; step = 3; }"}) {
            var bad = configured().replace("config { step = step; }", invalid);
            assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(bad)), invalid);
        }
        var write = configured().replace("self.send(", "self.config.step = 9; self.send(");
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(write)));
    }

    @Test void configTextUsesTheCombinedSnapshotBudget() {
        var schema = new dev.oreslang.ast.Ast.ActorMessageContract(null, null, null,
                java.util.List.of("seed"), java.util.Map.of("label", "String"));
        var snapshot = new java.util.LinkedHashMap<String, Long>();
        snapshot.put("seed", 1L);
        String label = "🚀\0x".repeat(254);
        dev.oreslang.runtime.ActorConfig.encode(schema, snapshot, "config.label", label);
        assertEquals(256, snapshot.size());
        assertEquals(label, dev.oreslang.runtime.ActorConfig.decode(schema, snapshot).get("label"));
        snapshot.remove("config.label.4");
        assertThrows(IllegalArgumentException.class, () ->
                dev.oreslang.runtime.ActorConfig.decode(schema, snapshot));
        snapshot.clear();
        snapshot.put("seed", 2L);
        assertThrows(IllegalArgumentException.class, () ->
                dev.oreslang.runtime.ActorConfig.encode(schema, snapshot, "config.label", label + "a"));
        assertEquals(java.util.Map.of("seed", 2L), snapshot);
    }

    @Test void independentSnapshots() throws Exception {
        assertEquals("42|49", run(fixture()));
    }

    @Test void failurePreventsReady() throws Exception {
        String source = fixture().replace("s.count = data.seed + data.step;",
                "if data.step != 2; do s.count = data.seed + data.step; fi");
        var error = assertThrows(org.graalvm.polyglot.PolyglotException.class, () -> run(source));
        assertTrue(error.getMessage().contains("terminated: FAILURE"), error::getMessage);
    }

    @Test void evaluateOnceInWrittenOrder() throws Exception {
        String source = fixture().replace("pub async routine main", """
                fnc mark(int n): int { stdio.stdout.write(n); return n; }
                pub async routine main""")
                .replace("step = step; seed = 40;", "step = mark(step); seed = mark(40);");
        assertEquals("24042|49", run(source));
    }

    @Test void computedInputsAreCapturedBeforeCallerMutation() throws Exception {
        String source = fixture().replace("pub async routine main", """
                fnc calculate(int input): int { return input + 2; }
                pub async routine main""")
                .replace("data.seed + data.step", "data.seed - data.step")
                .replace("step = step; seed = 40;", "step = step; seed = calculate(42);")
                .replace("seed = 40; step = step;", "seed = calculate(56); step = step;");
        assertEquals("42|49", run(source));
    }

    /** The form in atto-spec: on_start declares that it writes state. */
    @Test void aDeclaredStateEffectReadsTheStartupValues() throws Exception {
        String declared = fixture().replace("on_start(): void {", "on_start(): void using state.write {");
        assertNotEquals(fixture(), declared);
        assertEquals("42|49", run(declared));
    }

    @Test void privateActors() throws Exception {
        assertEquals("42|49", run(fixture().replace("define actor", "define isoactor")));
    }

    @Test void childSpawnFromActorTurn() throws Exception {
        String program = fixture().split("pub async routine main")[0] + """
                define actor Parent as
                  state { let int step = 2; }
                  susp receive(ActorMail<int> mail): void {
                    val int current = self.handle_state(critical-read |s| -> s.step);
                    val child = spawn Worker() with { init { seed = mail.value; step = current; } };
                    self.handle_state(critical-write |s| -> { s.step = 9; });
                    await child.get_ready();
                    child.send("go");
                    val result = (await child.outputs.next()).value.unwrap();
                    stdio.stdout.write(result.value);
                    await child.get_done();
                    self.end();
                    return;
                  }
                end
                pub async routine main(): void {
                  val parent = spawn Parent();
                  await parent.get_ready();
                  parent.send(40);
                  await parent.get_done();
                  return;
                }
                """;
        for (var parent : new String[]{"actor", "isoactor"}) {
            for (var child : new String[]{"actor", "isoactor"}) {
                String variant = program.replace("define actor Parent", "define " + parent + " Parent")
                        .replace("define actor Worker", "define " + child + " Worker");
                if (parent.equals("isoactor") && child.equals("actor")) {
                    // An init block cannot grant SHARED_MEMORY to an isolated parent.
                    // The receive fails, and the parent restarts.
                    var reports = new ByteArrayOutputStream();
                    assertEquals("", run(variant.replace("parent.send(40);", "parent.send(40); stop! parent;"), reports));
                    assertTrue(reports.toString(StandardCharsets.UTF_8).contains(
                            "actor Parent restarted after a failure: "), reports::toString);
                } else {
                    assertEquals("42", run(variant), parent + " -> " + child);
                }
            }
        }
    }

    private static void reject(String from, String to, String diagnostic) throws Exception {
        String source = fixture();
        assertTrue(source.contains(from));
        var error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(source.replace(from, to))));
        assertTrue(error.getMessage().contains(diagnostic), error::getMessage);
    }

    @Test void namedInputsRequireSynchronousStartup() throws Exception {
        reject("on_start(): void {", "susp on_start(): void {", "E_INIT_PROFILE");
    }

    @Test void rejectionMatrix() throws Exception {
        try (var stream = getClass().getResourceAsStream("/actor-init/reject.tsv")) {
            for (String row : new String(stream.readAllBytes(), StandardCharsets.UTF_8).lines().toList()) {
                String[] fields = row.split("\t", -1);
                assertEquals(3, fields.length);
                reject(fields[0], fields[1], fields[2]);
            }
        }
    }
}
