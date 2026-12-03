package dev.oreslang;

import dev.oreslang.compiler.BuildOptions;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.CapabilityChecker;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

final class StdioLogAndSpreadTest {
    @Test
    void consoleCanObserveTheSameOwnerTwiceAndUseItAfterward() throws Exception {
        String output = run("""
                define class ConsolePayload as pub val int value = 42; end
                pub fnc main():void {
                  val ConsolePayload item = new ConsolePayload();
                  stdio.println("payload=", item, item);
                  stdio.println(item.value);
                  return;
                }
                """);
        assertTrue(output.startsWith("payload="), output);
        assertTrue(output.endsWith("\n42\n"), output);
    }

    @Test
    void consoleValuesEvaluateBeforeOneConcatenatedOutput() throws Exception {
        assertEquals("ababc\n", run("""
                fnc mark(string s):string { stdio.print(s); return s; }
                pub routine main():void {
                  stdio.println(mark("a"), mark("b"), "c");
                  return;
                }
                """));
    }

    @Test
    void consoleRejectsUnboundedArgumentLists() {
        String arguments = String.join(",", java.util.Collections.nCopies(33, "1"));
        for (String mode : java.util.List.of("print", "println", "log")) {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck("pub fnc main():void{stdio." + mode + "(" + arguments + ");return;}"));
            assertTrue(failure.getMessage().contains("0 to 32"));
        }
    }

    @Test
    void staticDisplayModesAndEmptyCalls() throws Exception {
        assertEquals("A42trueA42true\nA 42 true\n\n\n", run("""
                pub routine main():void {
                  stdio.print("A", 42, true);
                  stdio.println("A", 42, true);
                  stdio.log("A", 42, true);
                  stdio.print();
                  stdio.println();
                  stdio.log();
                  return;
                }
                """));
    }

    @Test
    void staticLogPreservesEmptyPositionsAndEvaluationOrder() throws Exception {
        assertEquals("aba b c\na  b\n \n", run("""
                fnc mark(string s):string { stdio.print(s); return s; }
                pub routine main():void {
                  stdio.log(mark("a"), mark("b"), "c");
                  stdio.log("a", "", "b");
                  stdio.log("", "");
                  return;
                }
                """));
    }

    @Test
    void staticLogAcceptsThirtyTwoValues() throws Exception {
        String values = String.join(",", java.util.Collections.nCopies(32, "\"x\""));
        assertEquals(String.join(" ", java.util.Collections.nCopies(32, "x")) + "\n",
                run("pub fnc main():void{stdio.log(" + values + ");return;}"));
    }

    @Test
    void staticLogIsNotReifiable() {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        pub routine main():void {
                          val logger = stdio.log;
                          return;
                        }
                        """)));
        assertTrue(failure.getMessage().contains("direct-call-only"));
    }

    @Test
    void consolePreservesUtf8AndEmbeddedNul() throws Exception {
        assertEquals("A\0é", run("pub fnc main():void{stdio.print(\"A\",\"\\u0000\",\"é\");return;}"));
    }

    @Test
    void detachedAsyncJsonlRecordsDrainOnCurrentMainContextClose() throws Exception {
        assertEquals("{\"v\":1}\n{\"v\":2}\n", run("""
                pub routine main(): void {
                  stdio.stdout.log_async("{\\\"v\\\":1}");
                  stdio.stdout.log_async("{\\\"v\\\":2}");
                  return;
                }
                """));
    }

    @Test
    void awaitedAsyncFlushIsAnOrderedBarrier() throws Exception {
        assertEquals("first\nlast\n", run("""
                pub async routine main(): void {
                  stdio.stdout.log_async("first");
                  await stdio.flush_async_logs();
                  stdio.stdout.log_async("last");
                  return;
                }
                """));
    }

    @Test
    void heldAsyncFlushReceiptIsAnAwaitableMoveOnlyFuture() {
        assertDoesNotThrow(() -> OwnershipChecker.check(Parser.parse("""
                pub async routine main(): void {
                  val receipt = stdio.flush_async_logs();
                  await receipt;
                  return;
                }
                """)));
    }

    @Test
    void builtinAsyncFlushRejectsArgumentsInOwnershipAnalysis() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(Parser.parse("""
                        pub async routine main(): void {
                          await stdio.flush_async_logs("unexpected");
                          return;
                        }
                        """)));
        assertTrue(failure.getMessage().contains("requires zero arguments"));
    }

    @Test
    void asyncSpreadAndListRenderIdentically() throws Exception {
        assertEquals("A1B\nA1B\n", run("""
                pub routine main(): void {
                  val parts = arr["A", 1, "B"];
                  stdio.stdout.log_async(...parts);
                  stdio.stdout.logList_async(parts);
                  return;
                }
                """));
    }

    @Test
    void stdoutLogConcatenatesArgumentsAndAppendsOneNewline() throws Exception {
        String output = run("""
                pub routine main(): void {
                  stdio.stdout.log("ORES_TEST|", "PASS", "|", "suite/case", "|", "ok");
                  stdio.stdout.log();
                  return;
                }
                """);

        assertEquals("ORES_TEST|PASS|suite/case|ok\n\n", output);
    }

    @Test
    void stdoutLogSpreadAndLogListHaveIdenticalSequenceSemantics() throws Exception {
        String output = run("""
                pub routine main(): void {
                  val parts = arr["A", 1, "B", true];
                  stdio.stdout.log(...parts);
                  stdio.stdout.logList(parts);
                  stdio.stdout.logList(("X", 2, "Y"));
                  return;
                }
                """);

        assertEquals("A1Btrue\nA1Btrue\nX2Y\n", output);
    }

    @Test
    void stdoutSpreadRequiresAnArrayListOrTuple() {
        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        pub routine main(): void {
                          stdio.stdout.log(...42);
                          return;
                        }
                        """)));

        assertTrue(failure.getMessage().contains("requires an array/list/tuple value"));
    }

    @Test
    void dynamicSpreadDoesNotWeakenFixedArityCallChecking() {
        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        fnc pair(int left, int right): void {
                          return;
                        }

                        pub routine main(): void {
                          val values = arr[1, 2];
                          pair(...values);
                          return;
                        }
                        """)));

        assertTrue(failure.getMessage().contains("spread arguments require a variadic callable"));
    }

    @Test
    void treeShakerPreservesSpreadOperands() {
        assertDoesNotThrow(() -> OresCompiler.compileForBuild("""
                pub routine main(): void {
                  val parts = arr["A", "B"];
                  stdio.stdout.log(...parts);
                  return;
                }
                """, BuildOptions.executable(java.util.Map.of())));
    }

    @Test
    void capabilityCheckerTraversesSpreadOperands() {
        var program = TypeChecker.check(Parser.parse("""
                pub routine main(): void {
                  val values = arr[process.descriptor];
                  stdio.stdout.log(...values);
                  return;
                }
                """));

        SecurityException failure = assertThrows(
                SecurityException.class,
                () -> CapabilityChecker.check(program, IsolatePolicy.strictFaas()));

        assertTrue(failure.getMessage().contains("PROCESS_INFO"));
    }

    @Test
    void spreadSyntaxIsRestrictedToCallArgumentLists() {
        assertThrows(
                IllegalArgumentException.class,
                () -> Parser.parse("""
                        pub routine main(): void {
                          val values = arr[1, 2];
                          val invalid = ...values;
                          return;
                        }
                        """));
    }

    @Test
    void mixedSpreadArgumentsPreserveLeftToRightFlattening() throws Exception {
        String output = run("""
                pub routine main(): void {
                  stdio.stdout.log("A", ...arr[1, 2], "B", ...("C", 3));
                  return;
                }
                """);

        assertEquals("A12BC3\n", output);
    }

    @Test
    void logListRejectsScalarValues() {
        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        pub routine main(): void {
                          stdio.stdout.logList(42);
                          return;
                        }
                        """)));

        assertTrue(failure.getMessage().contains("requires an array/list/tuple value"));
    }

    @Test
    void variadicLogCannotBeReifiedWithoutAnExplicitLambda() {
        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        pub routine main(): void {
                          val logger = stdio.stdout.log;
                          return;
                        }
                        """)));

        assertTrue(failure.getMessage().contains("direct-call-only"));
    }

    @Test
    void shadowedStdioDoesNotReceiveBuiltinVariadicPrivileges() {
        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Sink as
                          pub log(int value): void {
                            return;
                          }
                        end

                        define class LocalStdio as
                          pub val Sink stdout;
                        end

                        fnc use(LocalStdio stdio): void {
                          val values = arr[1, 2];
                          stdio.stdout.log(...values);
                          return;
                        }
                        """)));

        assertTrue(failure.getMessage().contains("spread arguments require a variadic callable"));
    }

    @Test
    void shadowedStdioDoesNotReceiveBuiltinReadOnlyOwnershipSemantics() {
        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> OwnershipChecker.check(Parser.parse("""
                        define class Payload as
                        end

                        define class Sink as
                          pub log(take! Payload value): void {
                            return;
                          }
                        end

                        define class LocalStdio as
                          pub val Sink stdout;
                        end

                        fnc use(LocalStdio stdio, take! Payload payload): void {
                          stdio.stdout.log(payload);
                          stdio.stdout.log(payload);
                          return;
                        }
                        """)));

        assertTrue(failure.getMessage().contains("moved"));
    }

    @Test
    void staticClassGenericReferencesCannotHideInsideSpreadOperands() {
        IllegalArgumentException failure = assertThrows(
                IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Bad<T> as
                          pub static fnc leakInside(): void {
                            stdio.stdout.log(...arr[process.dynamic as T]);
                            return;
                          }
                        end
                        """)));

        assertTrue(failure.getMessage().contains("cannot reference enclosing class generic"));
    }

    private static String run(String program) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, program, "stdio-log-spread.ores")
                .mimeType(OresLanguage.MIME_TYPE)
                .build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
