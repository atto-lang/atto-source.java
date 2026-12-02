package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.BuildOptions;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

final class CanonicalSelectJoinCurrentMainTest {
    private static String run(String source, boolean optimize) throws Exception {
        Ast.Program checked;
        if (optimize) {
            var optimized = OresCompiler.compileForBuildStrictAtto(source, BuildOptions.executable());
            var readmitted = TypeChecker.checkTypesWithDiagnostics(optimized.program(), true);
            OwnershipChecker.check(readmitted.program(), readmitted.shortInferredAliases());
            checked = readmitted.program();
        } else {
            checked = OresCompiler.parseAndTypeCheckStrictAtto(source);
        }
        var output = new ByteArrayOutputStream();
        String name = "canonical-select-join.ores";
        try (var lease = OresLanguage.openPrecheckedProgram(name, source, checked);
             Context context = Context.newBuilder(OresLanguage.ID)
                     .allowAllAccess(false).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source, name).build());
        }
        return output.toString(StandardCharsets.UTF_8);
    }

    @Test
    void defaultArmVoidExitsRunDeferThenExitCallable() throws Exception {
        for (String exit : new String[] {"return;", "return void;", "^ void;", ""}) {
            String source = """
                    fnc compute(): void {
                        do select {
                            default: {
                                defer stdio.stdout.write("D");
                                stdio.stdout.write("A");
                                %s
                            }
                        }
                        stdio.stdout.write("J");
                    }
                    pub routine main(): void {
                        compute();
                    }
                    """.formatted(exit);
            String expected = exit.isEmpty() ? "ADJ" : "AD";
            assertEquals(expected, run(source, false));
            assertEquals(expected, run(source, true));
        }
    }

    @Test
    void readyReadArmReturnsItsBindingToCaller() throws Exception {
        String source = """
                fnc compute(): int {
                    val Channel<int> incoming = Channel.new<int>(1);
                    writech incoming, 7;
                    do select {
                        case readch incoming: val number {
                            stdio.stdout.write(number);
                            return number;
                        }
                        default: { stdio.stdout.write("X"); }
                    }
                    return 9;
                }
                pub routine main(): void {
                    stdio.stdout.write(compute());
                }
                """;
        assertEquals("77", run(source, false));
        assertEquals("77", run(source, true));
        String explicitlyTyped = source.replace("val number {", "val int number -> {");
        assertEquals("77", run(explicitlyTyped, false));
        assertEquals("77", run(explicitlyTyped, true));
    }

    @Test
    void readBindingCannotLaunderNarrowIntegerAsInt() {
        String source = """
                fnc compute(): int {
                    val Channel<i32> incoming = Channel.new<i32>(1);
                    writech incoming, 7;
                    do select {
                        case readch incoming: val number { return number; }
                        default: {}
                    }
                    return 9;
                }
                """;
        var mismatch = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
        assertTrue(mismatch.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"));
        var annotation = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto(
                        source.replace("val number {", "val int number -> {")));
        assertTrue(annotation.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"));
    }

    @Test
    void numericSelectBindingCannotRetagPayloadWidth() {
        for (String width : new String[] {"i32", "i64"}) {
            String source = """
                    fnc compute(): int {
                        val Channel<int> incoming = Channel.new<int>(1);
                        writech incoming, 7;
                        do select {
                            case readch incoming: val number {
                                val %s other = number;
                                return 7;
                            }
                            default: { return 9; }
                        }
                        return 9;
                    }
                    """.formatted(width);
            var error = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
            assertTrue(error.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"),
                    error.getMessage());
        }
    }

    @Test
    void declaredNumericChannelCannotRetagKnownFactoryPayload() {
        var error = assertThrows(IllegalArgumentException.class,
            () -> OresCompiler.parseAndTypeCheckStrictAtto("""
                fnc compute(): int {
                    val Channel<int> incoming = Channel.new<i32>(1);
                    return 9;
                }
                """));
        assertTrue(error.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"),
                error.getMessage());
    }

    @Test
    void directNumericChannelRejectsMismatchedWrites() {
        for (String write : new String[] {
                "writech incoming, wrong;",
                "do select { case writech incoming, wrong: { return 7; } default: { return 9; } }"
        }) {
            String source = """
                    fnc compute(): int {
                        val Channel<int> incoming = Channel.new<int>(1);
                        val i32 wrong = 7;
                        %s
                        return 9;
                    }
                    """.formatted(write);
            var error = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
            assertTrue(error.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"),
                    error.getMessage());
        }
    }


    @Test
    void exactChannelWriteCannotLaunderNarrowInteger() {
        String source = """
                fnc compute(): void {
                    val Channel<int> incoming = Channel.new<int>(1);
                    val i32 number = 7;
                    writech incoming, number;
                }
                """;
        var mismatch = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
        assertTrue(mismatch.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"));
    }

    @Test
    void nestedSelectReturnExitsCallableAndRunsBothCleanups() throws Exception {
        String source = """
                fnc compute(): int {
                    do select {
                        default: {
                            defer stdio.stdout.write("O");
                            do select {
                                default: {
                                    defer stdio.stdout.write("I");
                                    return 7;
                                }
                            }
                            stdio.stdout.write("A");
                            return 8;
                        }
                    }
                    return 9;
                }
                pub routine main(): void {
                    stdio.stdout.write(compute());
                }
                """;
        assertEquals("IO7", run(source, false));
    }

    @Test
    void cooperatedArmReturnsAndRunsCleanupOnce() throws Exception {
        String source = """
                fnc compute(): int {
                    defer stdio.stdout.write("O");
                    do select {
                        default: {
                            defer stdio.stdout.write("D");
                            stdio.stdout.write("B");
                            rt cooperate;
                            stdio.stdout.write("A");
                            return 7;
                        }
                    }
                    stdio.stdout.write("J");
                    return 9;
                }
                pub async fnc main(): void {
                    stdio.stdout.write(compute());
                    return;
                }
                """;
        assertEquals("BADO7", run(source, false));
    }

    @Test
    void wrongCallableReturnTypesAreRejected() {
        for (String arm : new String[] {"return true;", "^ true;", "return;", "^ void;"}) {
            assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheckStrictAtto("""
                    fnc compute(): int {
                        do select { default: { %s } }
                        return 9;
                    }
                    """.formatted(arm)));
        }
    }

    @Test
    void legacyParserRetainsHistoricalCallableReturn() {
        assertDoesNotThrow(() -> Parser.parse("""
                fnc compute(): int {
                    do select { default: { return 9; } }
                    return 3;
                }
                """));
    }

    @Test
    void exactChannelStaticAndDynamicSelectWritesPreserveNumericWidth() {
        for (String write : new String[] {
                "do select { case writech incoming, number: {} default: {} }",
                "val choice = SelectCase.write(incoming, number);"
        }) {
            String source = """
                    fnc compute(): void {
                        val Channel<int> incoming = Channel.new<int>(1);
                        val i32 number = 7;
                        %s
                    }
                    """.formatted(write);
            var mismatch = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
            assertTrue(mismatch.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"),
                    mismatch.getMessage());
            assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto(
                    source.replace("val i32 number", "val int number")));
        }
    }

}
