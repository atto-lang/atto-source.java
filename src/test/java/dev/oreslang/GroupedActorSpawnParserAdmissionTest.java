package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Empty profile normalizes to ordinary spawn; init is preserved and unsupported policies reject. */
final class GroupedActorSpawnParserAdmissionTest {
    private static String program(String expr) {
        return "pub routine main(): void { val result = " + expr + "; return; }";
    }
    private static void reject(String expr, String diagnostic) {
        var failure = assertThrows(IllegalArgumentException.class, () -> Parser.parse(program(expr)), expr);
        assertTrue(failure.getMessage().contains(diagnostic), failure::getMessage);
    }

    @Test void unsupportedPoliciesCannotExecute() {
        for (String expr : new String[] {
            "await spawn MyActor() with { schedule { max_parallelism = 2; affinity = sticky; } resources { heap_size = 64 * 1024 * 1024; stack_size = 64 * 1024; mailbox_capacity = 1024; } init { name = \"worker-1\"; seed = 42; } }",
            "spawn Worker() with { init { seed = compute(42); } resources { stack_size = 64; } }",
            "spawn Worker() with { schedule { pool = shared; } }"
        }) reject(expr, "E_SPAWN_OPTIONS_UNSUPPORTED");
    }

    @Test void emptyGroupsAreExactlyOrdinarySpawn() {
        for (String expr : new String[] {
            "spawn Worker() with {}",
            "spawn Worker() with { init {} }",
            "spawn Worker() with { schedule {} resources {} init {} }",
            "spawn Worker() /* comment */ with { resources {} schedule {} }"
        }) assertEquals(Parser.parse(program("spawn Worker()")), Parser.parse(program(expr)), expr);
        assertEquals(Parser.parse(program("await spawn Worker()")),
                Parser.parse(program("await spawn Worker() with {}")));
    }

    @Test void malformedGroupsGetSpecificDiagnostics() {
        reject("spawn Worker() with { unknown {} }", "E_SPAWN_OPTION_SECTION");
        reject("spawn Worker() with { init {} init {} }", "E_SPAWN_OPTION_DUPLICATE");
        reject("spawn Worker() with { init { seed = 1; seed = 2; } }", "E_SPAWN_OPTION_DUPLICATE");
        reject("spawn Worker() with { schedule { bogus = 1; } }", "E_SPAWN_OPTION_KEY");
        reject("spawn Worker() with { resources { bogus = 1; } }", "E_SPAWN_OPTION_KEY");
        reject("spawn Worker() with { init { seed => 42; } }", "expected '=' after spawn option key");
        reject("spawn Worker() with { init { seed = 42 } }", "expected ';' after spawn option value");
    }

    @Test void sectionEntryBudgetRejectsBeforeAnyLowering() {
        StringBuilder expr = new StringBuilder("spawn Worker() with { init { ");
        for (int i = 0; i < 256; i++) expr.append("field").append(i).append(" = 1; ");
        String within = expr.toString() + "} }";
        assertDoesNotThrow(() -> Parser.parse(program(within)));
        reject(expr.append("overflow = 1; } }").toString(), "E_SPAWN_OPTION_LIMIT");
    }

    @Test void schedulingRequestsDoNotBecomeUnconfiguredExecution() {
        for (String expr : new String[] {
            "spawn Worker() with policy",
            "spawn Worker() with (policy)",
            "spawn Worker() with schedule(max_parallelism = 1)",
            "spawn Worker() /* comment */ with policy",
            "spawn Worker() with"
        }) reject(expr, "E_SPAWN_OPTIONS_UNSUPPORTED");
        for (String expr : new String[] {
            "task with policy { return 42; }",
            "task with (policy) { return 42; }",
            "task with { telemetry: true } { return 42; }",
            "task<int> with policy { return 42; }",
            "task<int> with { telemetry: true } { return 42; }",
            "task<Future<int>> with policy { return 42; }"
        }) reject(expr, "E_TASK_OPTIONS_UNSUPPORTED");
        assertDoesNotThrow(() -> Parser.parse(program("task { return 42; }")));
        assertDoesNotThrow(() -> Parser.parse(program("task<int> { return 42; }")));
        assertDoesNotThrow(() -> Parser.parse(program("task(42)")));
    }

    @Test void emptyTaskOptionsPreserveExistingAst() {
        for (String prefix : new String[]{"task", "task<int>"}) {
            String body = " { return 42; }";
            assertEquals(Parser.parse(program(prefix + body)),
                    Parser.parse(program(prefix + " with {}" + body)));
            assertEquals(Parser.parse(program(prefix + body)),
                    Parser.parse(program(prefix + " with { /* empty */ }" + body)));
            assertThrows(IllegalArgumentException.class,
                    () -> Parser.parse(program(prefix + " with {}")));
            reject(prefix + " with {,}" + body, "E_TASK_OPTIONS_UNSUPPORTED");
        }
        // Empty placement is independent of payload typing. Concrete type
        // arguments now reach the ordinary semantic gate, even when the
        // backend cannot admit the eventual task result across the boundary.
        for (String prefix : new String[]{"task<Future<int>>", "task<Result<Option<int>,String>>"}) {
            String body = " { return 42; }";
            assertEquals(Parser.parse(program(prefix + body)),
                    Parser.parse(program(prefix + " with {}" + body)));
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(program(prefix + " with {}")));
            reject(prefix + " with {,}" + body, "E_TASK_OPTIONS_UNSUPPORTED");
        }
    }

    @Test void emptyTaskOptionsPreserveSemanticPayloadRejection() {
        assertEquivalentPayloadRejection("task<Future<int>>", " { return 42; }",
                "CPU task result must be concrete owned task-safe data");
        assertEquivalentPayloadRejection("task<Result<Option<int>,String>>", " { return Ok(Some(\"wrong\")); }",
                "return value has type");
    }

    private static void assertEquivalentPayloadRejection(String prefix, String body, String diagnostic) {
        String enclosing = "pub susp fnc main(): int { val result = ";
        String end = "; return 42; }";
        // A suspending caller reaches the payload gate instead of failing the
        // unrelated task-scope suspension rule of the parser-only routine.
        var ordinary = assertThrows(IllegalArgumentException.class, () ->
                OresCompiler.parseAndTypeCheck(enclosing + prefix + body + end));
        var emptyOptions = assertThrows(IllegalArgumentException.class, () ->
                OresCompiler.parseAndTypeCheck(enclosing + prefix + " with {}" + body + end));
        assertTrue(ordinary.getMessage().contains(diagnostic), ordinary::getMessage);
        assertEquals(ordinary.getMessage(), emptyOptions.getMessage());
    }

    @Test void unrelatedSyntaxIsNotCaptured() {
        assertDoesNotThrow(() -> Parser.parse(program("spawn Worker()")));
        assertDoesNotThrow(() -> Parser.parse(program("p with { x => 2 }")));
        assertDoesNotThrow(() -> Parser.parse(program("\"spawn Worker() with {}\"")));
    }
}
