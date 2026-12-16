package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.compiler.BuildOptions;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

/** Current canonical value-arm semantics, forward-ported from #534. */
final class MatchArmCompletion534GuestTest {
    @Test
    void nestedArmReturnJoinsInnermostScopeAndRunsCleanup() throws Exception {
        String source = """
                fnc choose(bool outer, bool inner): int {
                    val int result = match outer over
                        on true -> {
                            defer stdio.stdout.write("O");
                            val int nested = match inner over
                                on true -> { defer stdio.stdout.write("I"); return 42; }
                                on false -> { return 7; }
                            end;
                            stdio.stdout.write("J");
                            return nested;
                        }
                        on false -> { return 3; }
                    end;
                    stdio.stdout.write("K");
                    return result;
                }
                pub routine main(): void {
                    stdio.stdout.write(choose(true, true));
                    stdio.stdout.write(choose(true, false));
                    stdio.stdout.write(choose(false, true));
                }
                """;
        assertEquals("IJOK42JOK7K3", run(source, false));
        assertEquals("IJOK42JOK7K3", run(source, true));
    }

    @Test
    void missingArmOrIncompatibleNestedWidthRejects() {
        assertThrows(IllegalArgumentException.class, () ->
            OresCompiler.parseAndTypeCheckStrictAtto("""
                fnc choose(bool flag): int {
                    return match flag over on true -> { return 42; } end;
                }
                """));
        assertThrows(IllegalArgumentException.class, () ->
            OresCompiler.parseAndTypeCheckStrictAtto("""
                fnc choose(bool outer, bool inner): int {
                    val int result = match outer over
                        on true -> {
                            val i8 nested = match inner over
                                on true -> { return 128; }
                                on false -> { return 7; }
                            end;
                            return 42;
                        }
                        on false -> { return 3; }
                    end;
                    return result;
                }
                """));
    }

    @Test
    void nestedCooperationPreservesArmPayloadAndCleanupOrder() throws Exception {
        String source = """
                suspends fnc choose(bool flag): int {
                    defer stdio.stdout.write("F");
                    val int chosen = match flag over
                        on true -> {
                            defer stdio.stdout.write("O");
                            val int inner_value = match flag over
                                on true -> {
                                    defer stdio.stdout.write("1");
                                    defer stdio.stdout.write("2");
                                    stdio.stdout.write("B");
                                    rt cooperate;
                                    stdio.stdout.write("A");
                                    return 42;
                                }
                                on false -> { return 7; }
                            end;
                            stdio.stdout.write("J");
                            return inner_value;
                        }
                        on false -> { return 3; }
                    end;
                    stdio.stdout.write("K");
                    return chosen;
                }
                pub suspends fnc main(): void {
                    stdio.stdout.write(choose(true));
                    stdio.stdout.write("|");
                    stdio.stdout.write(choose(false));
                    return;
                }
                """;
        assertEquals("BA21JOKF42|KF3", run(source, false));
        assertEquals("BA21JOKF42|KF3", run(source, true));
    }

    @Test
    void exactLocalIntResultCanJoinButCannotWidenNarrowResult() throws Exception {
        String source = """
                fnc choose(bool flag): int {
                    val int result = match flag over
                        on true -> { val int local = 21; return local; }
                        on false -> { val int local = 22; return local; }
                    end;
                    return result;
                }
                pub routine main(): void {
                    stdio.stdout.write(choose(true));
                    stdio.stdout.write(choose(false));
                }
                """;
        assertEquals("2122", run(source, false));
        assertEquals("2122", run(source, true));
        var failure = assertThrows(IllegalArgumentException.class, () ->
                OresCompiler.parseAndTypeCheckStrictAtto("""
                    fnc choose(bool flag): int {
                        val int result = match<int> flag over
                            on true -> { val i8 local = 7; return local; }
                            on false -> { return 3; }
                        end;
                        return result;
                    }
                    """));
        assertTrue(failure.getMessage().contains("ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH")
                || failure.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"),
                failure::getMessage);
    }

    @Test
    void exactArmLocalArithmeticJoinsWithoutErasingWidth() throws Exception {
        String source = """
                fnc choose(bool outer, bool inner): int {
                    val int result = match outer over
                        on true -> {
                            defer stdio.stdout.write("O");
                            val int nested = match inner over
                                on true -> { defer stdio.stdout.write("I"); return 4; }
                                on false -> { defer stdio.stdout.write("F"); return 7; }
                            end;
                            defer stdio.stdout.write("D");
                            return nested * 10 + 2;
                        }
                        on false -> { return 3; }
                    end;
                    stdio.stdout.write("K");
                    return result;
                }
                pub routine main(): void {
                    stdio.stdout.write(choose(true, true) + choose(true, false) + choose(false, true));
                }
                """;
        assertEquals("IDOKFDOKK117", run(source, false));
        assertEquals("IDOKFDOKK117", run(source, true));

        for (String prefix : java.util.List.of(
                "val i8 local = 7;",
                "val bool local = true;",
                "val int local = 7; val i8 narrow = 2;")) {
            String expression = prefix.contains("narrow") ? "local + narrow" : "local + 1";
            String invalid = "fnc choose(bool flag): int { val int result = match<int> flag over "
                    + "on true -> { " + prefix + " return " + expression + "; } "
                    + "on false -> { return 3; } end; return result; }";
            assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(invalid), invalid);
        }
    }

    @Test
    void checkedNestedArmArithmeticRetainsExactIntWidth() throws Exception {
        String source = """
                fnc choose(bool outer, bool inner): int {
                    val int result = match outer over
                        on true -> {
                            val int nested = match inner over
                                on true -> { val int local = 4; return local; }
                                on false -> { return 7; }
                            end;
                            val int after = nested * 10;
                            return after + 2;
                        }
                        on false -> { return 3; }
                    end;
                    return result + 100;
                }
                pub routine main(): void {
                    stdio.stdout.write(choose(true, true));
                    stdio.stdout.write("|");
                    stdio.stdout.write(choose(true, false));
                    stdio.stdout.write("|");
                    stdio.stdout.write(choose(false, true));
                }
                """;
        assertEquals("142|172|103", run(source, false));
        assertEquals("142|172|103", run(source, true));
    }

    @Test
    void arithmeticWidthWitnessCannotLaunderNarrowArmLocals() {
        for (String expression : java.util.List.of("local + 2", "local * 2", "local - 2")) {
            var failure = assertThrows(IllegalArgumentException.class, () ->
                    OresCompiler.parseAndTypeCheckStrictAtto("""
                        fnc choose(bool flag): int {
                            val int result = match flag over
                                on true -> { val i8 local = 7; return %s; }
                                on false -> { return 3; }
                            end;
                            return result;
                        }
                        """.formatted(expression)));
            assertTrue(failure.getMessage().contains("ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH")
                    || failure.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"),
                    failure::getMessage);
        }
    }

    @Test
    void checkedArmWidthDoesNotWidenShadowedOrMutableLocals() {
        assertThrows(IllegalArgumentException.class, () ->
            OresCompiler.parseAndTypeCheckStrictAtto("""
                fnc choose(bool flag): int {
                    val int local = 9;
                    val int result = match flag over
                        on true -> { val i8 local = 7; return local; }
                        on false -> { return 42; }
                    end;
                    return result;
                }
                """));
        assertThrows(IllegalArgumentException.class, () ->
            OresCompiler.parseAndTypeCheckStrictAtto("""
                fnc choose(bool flag): int {
                    val int result = match flag over
                        on true -> { let int local = 7; return local; }
                        on false -> { return 42; }
                    end;
                    return result;
                }
                """));
    }

    @Test
    void fixedScalarValAndConstAgreeAtArmJoin() throws Exception {
        String source = """
                fnc choose(bool flag): int {
                    val int result = match flag over
                        on true -> { val int local = 7; return local; }
                        on false -> { const int local = 9; return local; }
                    end;
                    return result;
                }
                pub routine main(): void {
                    stdio.stdout.write(choose(true));
                    stdio.stdout.write(choose(false));
                }
                """;
        assertEquals("79", run(source, false));
        assertEquals("79", run(source, true));
    }

    @Test
    void fixedConstCannotLaunderNarrowArmWidth() {
        var failure = assertThrows(IllegalArgumentException.class, () ->
                OresCompiler.parseAndTypeCheckStrictAtto("""
                    fnc choose(bool flag): int {
                        val int result = match flag over
                            on true -> { const i8 local = 7; return local; }
                            on false -> { return 3; }
                        end;
                        return result;
                    }
                    """));
        assertTrue(failure.getMessage().contains("ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH")
                || failure.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"),
                failure::getMessage);
    }

    private static String run(String source, boolean optimize) throws Exception {
        dev.oreslang.ast.Ast.Program program;
        if (optimize) {
            var compiled = OresCompiler.compileForBuildStrictAtto(source, BuildOptions.executable());
            var readmitted = dev.oreslang.types.TypeChecker.checkTypesWithDiagnostics(
                    compiled.program(), true);
            dev.oreslang.types.OwnershipChecker.check(
                    readmitted.program(), readmitted.shortInferredAliases());
            program = readmitted.program();
        } else {
            program = OresCompiler.parseAndTypeCheckStrictAtto(source);
        }
        var output = new ByteArrayOutputStream();
        String name = "match-arm-completion-534.ores";
        try (var lease = OresLanguage.openPrecheckedProgram(name, source, program);
             Context context = Context.newBuilder(OresLanguage.ID)
                     .allowAllAccess(false).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source, name).build());
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
