package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.SourceUnitDiagnosticException;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

/** Bounded clean-build differential of real frontend metadata and trusted JVM guest behavior. */
final class IncrementalCleanBuildHistoryTest {
    private static final String MAIN = "src/main.atto";
    private static final String HELPER = "src/helper.atto";
    private static final String CLIENT = "src/client.atto";
    private static final String UNRELATED = "src/unrelated.atto";

    private static IncrementalCompiler.BuildResult build(IncrementalCompiler c,
            Map<String,String> input, boolean strict) {
        return strict ? c.compileStrictAtto(input) : c.compile(input);
    }

    private static Map<String,String> snapshot(int value, boolean changedAbi, boolean linked) {
        var input = new LinkedHashMap<String,String>();
        input.put(MAIN, "pub fnc main(): int { return " + value + "; }");
        input.put(UNRELATED, "pub fnc unrelated(): int { return 19; }");
        if (linked) {
            input.put(HELPER, changedAbi
                    ? "pub fnc answer(int n): int { return n; }"
                    : "pub fnc answer(): int { return " + (value + 1) + "; }");
            input.put(CLIENT, "import fnc {answer} from \"./helper.atto\"; "
                    + "pub fnc client(): int { return 11; }");
        }
        return input;
    }

    private static void sameContract(IncrementalCompiler.BuildResult incremental,
            IncrementalCompiler.BuildResult clean) {
        assertEquals(clean.units().keySet(), incremental.units().keySet());
        assertEquals(clean.structuredNamespaceInterfaces(), incremental.structuredNamespaceInterfaces());
        assertEquals(clean.packageInterfaces(), incremental.packageInterfaces());
        assertEquals(clean.initializationGroups(), incremental.initializationGroups());
        for (String id : clean.units().keySet()) {
            var a = incremental.units().get(id);
            var b = clean.units().get(id);
            assertEquals(b.unitId(), a.unitId(), id);
            assertEquals(b.packageId(), a.packageId(), id);
            assertEquals(b.namespace(), a.namespace(), id);
            assertEquals(b.sourceDigest(), a.sourceDigest(), id);
            assertEquals(b.abiDigest(), a.abiDigest(), id);
            assertEquals(b.dependencies(), a.dependencies(), id);
            assertEquals(b.sourceText(), a.sourceText(), id);
        }
    }

    private static long guest(IncrementalCompiler.CompiledUnit unit) throws Exception {
        var source = Source.newBuilder(OresLanguage.ID, unit.sourceText(), unit.unitId())
                .mimeType(OresLanguage.MIME_TYPE).cached(false).build();
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build();
             var lease = OresLanguage.openPrecheckedProgram(unit.unitId(), unit.sourceText(), unit.program())) {
            return context.eval(source).asLong();
        }
    }

    private static void exactWarm(IncrementalCompiler.BuildResult before,
            IncrementalCompiler.BuildResult after) {
        assertTrue(after.rebuiltUnits().isEmpty());
        assertTrue(after.reparsedUnits().isEmpty());
        assertEquals(before.units().keySet(), after.reusedUnits());
        before.units().forEach((id, unit) -> assertSame(unit, after.units().get(id), id));
    }

    private static void rejection(IncrementalCompiler compiler, Map<String,String> bad,
            Map<String,String> committed, IncrementalCompiler.BuildResult previous,
            boolean strict) {
        var expected = assertThrows(IllegalArgumentException.class,
                () -> build(new IncrementalCompiler(), bad, strict));
        var actual = assertThrows(IllegalArgumentException.class, () -> build(compiler, bad, strict));
        assertEquals(expected.getClass(), actual.getClass());
        assertEquals(expected.getMessage(), actual.getMessage());
        if (expected instanceof SourceUnitDiagnosticException e
                && actual instanceof SourceUnitDiagnosticException a) {
            assertEquals(e.unitId(), a.unitId());
            assertEquals(e.detail(), a.detail());
        }
        exactWarm(previous, build(compiler, committed, strict));
    }

    private static void history(boolean strict) throws Exception {
        var compiler = new IncrementalCompiler();
        int accepted = 0, rejected = 0, resets = 0, guests = 0;
        for (int epoch = 0; epoch < 4; epoch++) {
            for (int step = 0; step < 6; step++) {
                int value = 40 + epoch * 6 + step;
                boolean linked = step != 3;
                var source = snapshot(value, step == 2 || step == 5, linked);
                var incremental = build(compiler, source, strict);
                var clean = build(new IncrementalCompiler(), source, strict);
                sameContract(incremental, clean);
                assertEquals(value, guest(incremental.units().get(MAIN)));
                assertEquals(value, guest(clean.units().get(MAIN)));
                guests += 2;
                accepted++;
                exactWarm(incremental, build(compiler, source, strict));

                // A valid edited first unit is staged before the malformed later unit.
                // Rejection must retain every previously committed checked/parsed unit.
                var bad = new LinkedHashMap<>(source);
                bad.put(MAIN, "pub fnc main(): int { return " + (value + 100) + "; }");
                bad.put(UNRELATED, switch (step % 3) {
                    case 0 -> "pub fnc unrelated(: int {";
                    case 1 -> "pub fnc unrelated(): int { return \"bad\"; }";
                    default -> "pub fnc unrelated(): bool { return 9007199254740993 "
                            + (strict ? "eq 8.0" : "+ 8") + "; }";
                });
                rejection(compiler, bad, source, incremental, strict);
                rejected++;

                if (step == 4) {
                    var empty = build(compiler, Map.of(), strict);
                    assertTrue(empty.units().isEmpty());
                    var restored = build(compiler, source, strict);
                    sameContract(restored, clean);
                    assertEquals(source.keySet(), restored.rebuiltUnits());
                    assertEquals(source.keySet(), restored.reparsedUnits());
                    resets++;
                }
            }
            compiler.clear();
            resets++;
        }
        assertEquals(24, accepted);
        assertEquals(24, rejected);
        assertEquals(8, resets);
        assertEquals(48, guests);
        System.out.println("INCREMENTAL_CLEAN_HISTORY_PASS profile=" + (strict ? "strict" : "legacy")
                + " accepted=" + accepted + " rejected=" + rejected + " resets=" + resets
                + " guestExecutions=" + guests);
    }

    @Test void legacyEditHistoryMatchesCleanCompilation() throws Exception { history(false); }
    @Test void strictEditHistoryMatchesCleanCompilation() throws Exception { history(true); }
}
