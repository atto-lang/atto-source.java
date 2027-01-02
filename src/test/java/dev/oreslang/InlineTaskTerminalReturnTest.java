package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** Inline {@code sync task<T>}: runs in the caller and never creates a scheduled child. */
@Timeout(45)
final class InlineTaskTerminalReturnTest {
    private static long run(String text) throws Exception {
        OresCompiler.parseAndTypeCheckStrictAtto(text);
        return execute(text);
    }

    private static long execute(String text) throws Exception {
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, text, "inline-task.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build()).asLong();
        }
    }

    /** The same guests atto-source.net compiles and runs. */
    @Test void guestsSharedWithDotnetReturnTheSameResult() throws Exception {
        try (var files = Files.list(Path.of("tests/fixtures/inline-task-net-parity"))) {
            List<Path> guests = files.filter(file -> file.toString().endsWith(".atto")).sorted().toList();
            assertEquals(11, guests.size());
            for (Path guest : guests) {
                // Checked as the launcher checks a file: "} fi" is a warning there.
                String text = Files.readString(guest);
                if (guest.endsWith("inline-ternary-writeback.atto")
                        || guest.endsWith("inline-conditional-writeback.atto")) {
                    // Their tasks assign a variable inside a value conditional (atto-spec, chapter 27).
                    var effect = assertThrows(IllegalArgumentException.class,
                            () -> OresCompiler.parseAndTypeCheck(text));
                    assertTrue(effect.getMessage().contains("E_IF_EFFECT"), effect::getMessage);
                    continue;
                }
                OresCompiler.parseAndTypeCheck(text);
                assertEquals(42L, execute(text), guest.toString());
            }
        }
    }

    @Test void terminalReturnIsScalarAndNestedBlocksStayLocal() throws Exception {
        assertEquals(42L, run("""
                pub fnc main(): int {
                  val int value = sync task<int> {
                    val int nested = sync task<int> { return 20; };
                    return nested + 22;
                  };
                  return value;
                }
                """));
    }

    @Test void cooperationUsesCallerAndPreservesOuterAssignment() throws Exception {
        assertEquals(42L, run("""
                pub fnc main(): int {
                  let int count = 0;
                  val int value = sync task<int> {
                    set count <- 2;
                    rt cooperate;
                    return 40;
                  };
                  return value + count;
                }
                """));
    }

    @Test void resultCannotBeMistypedAsFutureOrDifferentPayload() {
        for (String type : new String[] { "Future<int>", "bool" }) {
            String source = """
                    pub fnc main(): int {
                      val %s value = sync task<int> { return 42; };
                      return 1;
                    }
                    """.formatted(type);
            assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(source), type);
        }
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto("""
                        pub fnc main(): int {
                          val int value = sync task<int> { return true; };
                          return value;
                        }
                        """));
    }

    @Test void unimplementedControlFlowIsExplicitlyRejected() {
        String early = """
                pub fnc main(): int {
                  return sync task<int> {
                    loop { return 42; }
                    return 1;
                  };
                }
                """;
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Parser.parseStrictAtto(early))
                .getMessage().contains("E_SYNC_TASK_EARLY_RETURN_UNSUPPORTED"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Parser.parseStrictAtto("""
                pub fnc main(): int {
                  val int value = sync task<int> { val int unused = 42; };
                  return value;
                }
                """)).getMessage().contains("E_SYNC_TASK_RESULT"));
    }

    @Test void outerLoopTransfersCannotEscapeInlineTask() {
        for (String transfer : new String[] { "break;", "continue;" }) {
            for (String prefix : new String[] { transfer, "if true do " + transfer + " fi",
                    "do if true then " + transfer + " fi" }) {
                String source = """
                        pub fnc main(): int {
                          loop {
                            val int result = sync task<int> {
                              %s
                              return 42;
                            };
                            return result;
                          }
                          return 0;
                        }
                        """.formatted(prefix);
                assertTrue(assertThrows(IllegalArgumentException.class,
                        () -> Parser.parseStrictAtto(source)).getMessage()
                        .contains("E_SYNC_TASK_CONTROL_TRANSFER"), prefix);
            }
        }
    }

    @Test void nestedTaskCannotBorrowItsParentTasksLoopTarget() {
        String source = """
                pub fnc main(): int {
                  return sync task<int> {
                    loop {
                      val int nested = sync task<int> { break; return 42; };
                      break;
                    }
                    return 42;
                  };
                }
                """;
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> Parser.parseStrictAtto(source)).getMessage()
                .contains("E_SYNC_TASK_CONTROL_TRANSFER"));
    }

    @Test void localLoopsCanBreakContinueAndWriteBack() throws Exception {
        String source = """
                pub fnc main(): int {
                  let int count = 0;
                  val int result = sync task<int> {
                    loop {
                      set count <- count + 1;
                      do if count eq 2 then continue; fi
                      do if count eq 5 then break; fi
                    }
                    return 37;
                  };
                  return result + count;
                }
                """;
        assertEquals(42L, run(source));
    }

    @Test void assignmentDestinationIsWrittenAfterTaskCompletes() throws Exception {
        assertEquals(42L, run("""
                pub fnc main(): int {
                  let int value = 1;
                  let int count = 0;
                  set value <- sync task<int> {
                    set value <- 100;
                    set count <- 2;
                    return 40;
                  };
                  return value + count;
                }
                """));
    }

    @Test void lexicalLocalsCannotEscapeAndImmutableBindingsCannotBeReassigned() {
        for (String source : new String[] {
                """
                pub fnc main(): int {
                  val int result = sync task<int> {
                    val int hidden = 42;
                    return hidden;
                  };
                  return hidden;
                }
                """,
                """
                pub fnc main(): int {
                  val int count = 1;
                  return sync task<int> { set count <- 42; return count; };
                }
                """
        }) {
            // First prove syntax admission: these must fail at semantic checking,
            // not merely because the parser rejects sync task.
            assertDoesNotThrow(() -> Parser.parseStrictAtto(source));
            assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
        }
    }

    @Test void boundedConditionalReturnsStayInsideTaskAndPreserveWriteback() throws Exception {
        String source = """
                fnc calculate(bool first): int {
                  let int count = 0;
                  val int result = sync task<int> {
                    do if first then
                      set count <- 2;
                      return 40;
                    fi
                    set count <- 3;
                    return 39;
                  };
                  return result + count;
                }
                pub fnc main(): int {
                  if calculate(true) neq 42 do return 1; fi
                  return calculate(false);
                }
                """;
        assertEquals(42L, run(source));
    }

    @Test void earlyReturnPayloadAndConditionAreCheckedOnBothPaths() {
        for (String source : new String[] {
                """
                pub fnc main(): int {
                  return sync task<int> {
                    if false do return true; fi
                    return 42;
                  };
                }
                """,
                """
                pub fnc main(): int {
                  val int number = 1;
                  return sync task<int> {
                    if number do return 42; fi
                    return 1;
                  };
                }
                """
        }) {
            assertDoesNotThrow(() -> Parser.parseStrictAtto(source));
            assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
        }
    }

    @Test void boundedConditionalReturnCannotChangeFallthroughDeclarationScope() {
        String source = """
                pub fnc main(): int {
                  return sync task<int> {
                    val int local = 40;
                    if false do return 42; fi
                    val int local = 2;
                    return local;
                  };
                }
                """;
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> Parser.parseStrictAtto(source)).getMessage()
                .contains("E_SYNC_TASK_EARLY_RETURN_UNSUPPORTED"));
    }

    @Test void orderedEarlyReturnChainEvaluatesOnlySelectedBranch() throws Exception {
        String source = """
                fnc route_eq(int value, int target): bool { return value eq target; }
                fnc choose(int route): int {
                  let int count = 0;
                  val int result = sync task<int> {
                    do if route_eq(route, 0) && count eq 0 then
                      set count <- count + 2;
                      return 40;
                    elif route_eq(route, 1) then
                      set count <- count + 3;
                      return 39;
                    fi
                    set count <- count + 4;
                    return 38;
                  };
                  return result + count;
                }
                pub fnc main(): int {
                  guard choose(0) eq 42, choose(1) eq 42, choose(2) eq 42 { return 1; }
                  return 42;
                }
                """;
        assertEquals(42L, run(source));
    }

    @Test void conditionalReturnBudgetIsBounded() {
        String prefix = "pub fnc main(): int { return sync task<int> { ";
        String branch = "if false do return 1; fi ";
        String suffix = "return 42; }; }";
        assertDoesNotThrow(() -> Parser.parseStrictAtto(prefix + branch.repeat(16) + suffix));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> Parser.parseStrictAtto(prefix + branch.repeat(17) + suffix))
                .getMessage().contains("E_SYNC_TASK_EARLY_RETURN_BUDGET"));
    }

    @Test void skippedShortCircuitTasksCannotMutateOuterState() throws Exception {
        String source = """
                fnc choose(bool run): int {
                  let int count = 0;
                  val bool result = run && sync task<bool> {
                    set count <- count + 2;
                    return true;
                  };
                  do if run then
                    guard result { return 1; }
                    return 40 + count;
                  fi
                  guard !result { return 2; }
                  return 42 + count;
                }
                pub fnc main(): int {
                  guard choose(true) eq 42, choose(false) eq 42 { return 1; }
                  return 42;
                }
                """;
        assertEquals(42L, run(source));
    }

    @Test void voidTaskUsesCallerScopeAndDoesNotReturnFromCaller() throws Exception {
        assertEquals(42L, run("""
                pub fnc main(): int {
                  let int count = 0;
                  do sync task<void> {
                    set count <- 20;
                    rt cooperate;
                    return;
                  }
                  do sync task<void> {
                    set count <- count + 22;
                  };
                  return count;
                }
                """));
    }

    @Test void voidTaskLocalLoopAndNestedScopeRemainIndependent() throws Exception {
        assertEquals(42L, run("""
                pub fnc main(): int {
                  let int count = 0;
                  do sync task<void> {
                    loop {
                      set count <- count + 1;
                      do if count eq 2 then continue; fi
                      do if count eq 4 then break; fi
                    }
                    do sync task<void> { set count <- count + 38; }
                  }
                  return count;
                }
                """));
    }

    @Test void voidTaskRejectsNonlocalTransfersAndValueReturns() {
        for (String body : new String[] {
                "return 42;", "return; rt cooperate;", "if true do return 42; fi", "loop { return; }"
        }) {
            String source = "pub fnc main(): int { do sync task<void> { "
                    + body + " } return 42; }";
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> Parser.parseStrictAtto(source)).getMessage()
                    .contains("E_SYNC_TASK_VOID_RETURN_UNSUPPORTED"), body);
        }
        for (String transfer : new String[] { "break;", "continue;" }) {
            String source = "pub fnc main(): int { loop { do sync task<void> { "
                    + transfer + " } return 42; } return 1; }";
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> Parser.parseStrictAtto(source)).getMessage()
                    .contains("E_SYNC_TASK_CONTROL_TRANSFER"), transfer);
        }
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> Parser.parseStrictAtto(
                        "pub fnc main(): int { do sync task<int> { return 42; } return 0; }"))
                .getMessage().contains("E_SYNC_TASK_VOID_RESULT"));
    }

    @Test void inlineTaskDefersExecuteOnceInLexicalOrderBeforeCallerContinues() throws Exception {
        String source = """
                pub fnc main(): int {
                  do sync task<void> {
                    defer stdio.stdout.write("outer|");
                    val int result = sync task<int> {
                      defer stdio.stdout.write("inner|");
                      return 42;
                    };
                    stdio.stdout.write("joined|");
                    return;
                  }
                  stdio.stdout.write("caller");
                  return 42;
                }
                """;
        OresCompiler.parseAndTypeCheckStrictAtto(source);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (var context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID, source,
                    "inline-task-cleanup.atto").mimeType(OresLanguage.MIME_TYPE).build()).asLong());
        }
        assertEquals("inner|joined|outer|caller", output.toString(StandardCharsets.UTF_8));
    }

    @Test void conditionalVoidReturnsSkipSuffixAndResumeCaller() throws Exception {
        assertEquals(42L, run("""
                fnc choose(bool early): int {
                  let int count = 0;
                  do sync task<void> {
                    do if early then
                      set count <- 42;
                      return;
                    fi
                    set count <- 42;
                  }
                  return count;
                }
                pub fnc main(): int {
                  guard choose(true) eq 42, choose(false) eq 42 { return 1; }
                  let int count = 0;
                  do sync task<void> {
                    do if true then
                      set count <- 40;
                      return;
                    fi
                    set count <- 99;
                  }
                  return count + 2;
                }
                """));
    }

    @Test void nestedValueReturnsKeepBothBranchScopesAndSkipSuffixes() throws Exception {
        assertEquals(42L, run("""
                fnc choose(int route): int {
                  let int count = 0;
                  val int result = sync task<int> {
                    do if route neq 0 then
                      val int local = 40;
                      do if route eq 1 then
                        set count <- 2;
                        return local;
                      fi
                      set count <- 3;
                      return local - 1;
                    fi
                    set count <- 4;
                    return 38;
                  };
                  return result + count;
                }
                pub fnc main(): int {
                  guard choose(0) eq 42, choose(1) eq 42, choose(2) eq 42 { return 1; }
                  return 42;
                }
                """));
    }

    @Test void nestedEarlyReturnsUnwindBothDefersOnce() throws Exception {
        String source = """
                pub fnc main(): int {
                  do sync task<void> {
                    defer stdio.stdout.write("outer|");
                    do if true then
                      defer stdio.stdout.write("branch|");
                      do if true then
                        defer stdio.stdout.write("inner|");
                        rt cooperate;
                        return;
                      fi
                      stdio.stdout.write("bad-branch|");
                      return;
                    fi
                    stdio.stdout.write("bad-outer|");
                  }
                  stdio.stdout.write("caller");
                  return 42;
                }
                """;
        OresCompiler.parseAndTypeCheckStrictAtto(source);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (var context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID, source,
                    "inline-early-cleanup.atto").mimeType(OresLanguage.MIME_TYPE).build()).asLong());
        }
        assertEquals("inner|branch|outer|caller", output.toString(StandardCharsets.UTF_8));
    }

    @Test void cancellationUnwindsInlineAndScheduledTaskDefersBeforeDone() throws Exception {
        // Exercise the existing explicit-async scheduler lane. This is a
        // cancellation regression, not evidence of strict Atto/AOT admission.
        String source = """
                define class Flag as
                  pub let int value = 0;
                end
                pub async fnc main(): void {
                  val flag = SharedMutex.new(new Flag());
                  let Future<void> child = task {
                    defer stdio.stdout.write("|outer");
                    do sync task<void> {
                      defer stdio.stdout.write("|inline");
                      stdio.stdout.write("started");
                      block {
                        val g = flag.lock();
                        g.value = 1;
                      }
                      loop {
                        rt cooperate;
                      }
                    }
                    stdio.stdout.write("|unreachable");
                    return;
                  };
                  let mut int started = 0;
                  while started == 0 {
                    rt cooperate;
                    block {
                      val g = flag.lock();
                      set started <- g.value;
                    }
                  }
                  child.cancel();
                  val outcome = await child.get_done();
                  stdio.stdout.write("|");
                  stdio.stdout.write(outcome);
                  return;
                }
                """;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        OresCompiler.parseAndTypeCheck(source);
        try (var context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source,
                    "inline-cancellation.ores").mimeType(OresLanguage.MIME_TYPE).build());
        }
        assertEquals("started|inline|outer|#cancelled", output.toString(StandardCharsets.UTF_8));
    }

    @Test void inlineTaskNumericProvenanceIsCheckedAtEveryTypedBoundary() {
        String good = """
                pub fnc main(): int {
                    val int value = sync task<int> { return 42; };
                    return value;
                }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto(good));
        String wrongArm = """
                pub fnc main(): int {
                    val i32 small = 42;
                    return sync task<int> { return small; };
                }
                """;
        String wrongDestination = """
                pub fnc main(): int {
                    val int result = sync task<i32> { return 42; };
                    return result;
                }
                """;
        String overflowArm = """
                pub fnc main(): int {
                    val i32 result = sync task<i32> { return 2147483648; };
                    return 42;
                }
                """;
        for (String source : new String[] { wrongArm, wrongDestination, overflowArm }) {
            assertDoesNotThrow(() -> Parser.parseStrictAtto(source));
            assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
        }
    }
}
