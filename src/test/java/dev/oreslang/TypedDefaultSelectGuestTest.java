package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

/** Restricted executable typed-default and checked scalar counted selection. */
@Timeout(20)
final class TypedDefaultSelectGuestTest {
    @Test void literalDefaultIsAlreadySettledWithoutScheduling() throws Exception {
        assertEquals("false|#success|42", run("""
                pub async fnc main(): void {
                  val Future<int> f = select<int> { default: -> { return 42; } };
                  stdio.stdout.write(f.cancel()); stdio.stdout.write("|");
                  stdio.stdout.write(await f.get_done()); stdio.stdout.write("|");
                  stdio.stdout.write(await f);
                  return;
                }
                """));
    }

    @Test void literalDefaultAndDistinctAliasRotationAreDeterministic() throws Exception {
        String code = java.nio.file.Files.readString(java.nio.file.Path.of(
                "tests/fixtures/select-source-v2/counted-distinct-alias-projection.atto"));
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            for (int i = 0; i < 64; i++) {
                assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID, code,
                        "counted-distinct-alias-projection.atto")
                        .mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong(),
                        "distinct alias trial " + i);
            }
        }
    }

    @Test void inferredAndExplicitFutureBindingsKeepResultType() throws Exception {
        assertEquals("42|43|44",run("""
                pub async fnc main(): void {
                  const selection = select { default: -> { return 42; } };
                  val Future<int> typed = select<int> over default: -> { return 43; } end;
                  val Channel<int> incoming = Channel.new<int>(1);
                  writech incoming, 44;
                  const Future<Array<int>> counted = select(1) {
                    when readch incoming: int n -> { return n; }
                  };
                  val Array[int] values = await counted;
                  stdio.stdout.write(await selection); stdio.stdout.write("|");
                  stdio.stdout.write(await typed); stdio.stdout.write("|");
                  stdio.stdout.write(values[0]);
                  return;
                }
                """));
    }

    @Test void localRawFutureBindingCannotEraseAnUnrelatedType() {
        for (String body : new String[]{
            "const Future selection = 42;",
            "const Future selection = select { default: -> { return 42; } }; val bool wrong = await selection;",
            "const Future selection = select<int> { default: -> { return true; } };",
            "const Future selection = select(1) { when readch incoming: int n -> { return n; } }; val int wrong = await selection;"
        }) assertThrows(IllegalArgumentException.class,
            () -> OresCompiler.parseAndTypeCheck("pub async fnc main(): void { val Channel<int> incoming = Channel.new<int>(1); "+body+" return; }"),body);
    }

    @Test void exactSharedFutureDefaultGuestAndDenials() throws Exception {
        var fixtures = java.nio.file.Path.of("tests/fixtures/select-source-v2");
        String code = java.nio.file.Files.readString(fixtures.resolve("future-default.atto"));
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID, code, "future-default.atto")
                    .mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong());
        }
        for (String name : new String[]{"reject-select-implicit-await", "reject-select-missing-result"}) {
            String negative = java.nio.file.Files.readString(fixtures.resolve(name + ".atto"));
            assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(negative), name);
        }
    }

    @Test void inferredDefaultSelectProducesSameTrackedFutureAsTypedForm() throws Exception {
        assertEquals("42|43|44",run("""
                pub async fnc main(): void {
                  val Future<int> first = select { default: -> { return 40 + 2; } };
                  val Future<int> second = select over
                    default: -> { return 43; }
                  end;
                  val int third = await select { default: -> { return 44; } };
                  stdio.stdout.write(await first); stdio.stdout.write("|");
                  stdio.stdout.write(await second); stdio.stdout.write("|");
                  stdio.stdout.write(third);
                  return;
                }
                """));
    }

    @Test void inferredDefaultSelectDoesNotBroadenUnsupportedProfiles() {
        for (String body : new String[]{
            "val int result = select { default: -> { return 42; } };",
            "val Future<bool> result = select { default: -> { return 42; } };",
            "val Future<int> result = try select { default: -> { return 42; } };",
            "val Future<int> result = select { default: -> { return true; } };",
            "val Future<int> result = select { default: -> { return missing; } };",
            "val Future<int> result = select { default: -> {} };"
        }) assertThrows(IllegalArgumentException.class,
            () -> OresCompiler.parseAndTypeCheck("pub async fnc main(): void { val Channel<int> incoming = Channel.new<int>(1); "+body+" return; }"),body);
    }

    // #2118 admitted general block-arm value-select lowering through a checked
    // lambda. Its normal expression rules are distinct from the restricted
    // counted projection's 64-node cloning budget.
    @Test void generalBlockDefaultExecutesButOversizedCountedProjectionRejects() throws Exception {
        String expression = "1" + " + 1".repeat(64);
        assertEquals("65", run("pub async fnc main(): void { val Future<int> result = "
                + "select { default: -> { return " + expression
                + "; } }; stdio.stdout.write(await result); return; }"));
        String projection = "n" + " + 1".repeat(64);
        String source = "pub async fnc main(): void { val Channel<int> incoming = Channel.new<int>(1); "
                + "val Future<Array<int>> result = select<int>(1) { when readch incoming: int n -> { return "
                + projection + "; } }; val Array[int] values = await result; return; }";
        var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(failure.getMessage().contains("restricted scalar read/Future slice"), failure::getMessage);
    }

    @Test void typedSelectBraceAndOverFormsReturnTrackedFuture() throws Exception {
        assertEquals("42|42",run("""
                pub async fnc main(): void {
                  val Future<int> first = select<int> over
                    default: -> { return 42; }
                  end;
                  val Future<int> second = select<int> { default: -> { return 42; } };
                  stdio.stdout.write(await first);
                  stdio.stdout.write("|");
                  stdio.stdout.write(await second);
                  return;
                }
                """));
    }
    // Preserve the legacy shared fixture verbatim. Its canonical migration
    // is a distinct local guest test; it is not an exact shared-byte pass.
    @Test void retiredNbSelectFixtureRejectsAndCanonicalReplacementExecutes() throws Exception {
        String legacy = java.nio.file.Files.readString(java.nio.file.Path.of(
                "tests/fixtures/select-source-v2/counted-alias.atto"));
        assertTrue(legacy.contains("nb select<int>(1)"));
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(legacy));
        assertTrue(failure.getMessage().contains("nb select"), failure::getMessage);
        String migrated = legacy.replace("nb select<int>(1)", "select<int>(1)");
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID, migrated,
                    "counted-canonical-migration.atto")
                    .mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong());
        }
    }

    @Test void rawFutureAndRetiredNbSelectFormsReject() {
        for (String body : new String[]{
                "const Future f = select { default: -> { return 42; } };",
                "val Future<int> f = nb select<int> { default: -> { return 42; } };",
                "val Future<int> f = nb select over default: -> { return 42; } end;"
        }) assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck("pub async fnc main(): void { "+body+" return; }"), body);
    }

    // Current compiler accepts this value-position form. Verify it executes,
    // rather than silently dropping the former rejection assertion. This is
    // not qualification of the distinct suspending statement form.
    @Test void inferredSingleReadValueSelectExecutes() throws Exception {
        assertEquals("42", run("""
                pub async fnc main(): void {
                  val Channel<int> incoming = Channel.new<int>(1);
                  writech incoming, 42;
                  val Future<int> result = select {
                    when readch incoming: int n -> { return n; }
                  };
                  stdio.stdout.write(await result);
                  return;
                }
                """));
    }

    @Test void canonicalBracketIndexDoesNotAuthorizeMoveOnlyElementConsumption() {
        for (String collection : new String[]{"Array", "List"}) {
            String source = "fnc consume("+collection+"[Bytes] input): Bytes { return input[0]; }";
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(source), source);
            assertTrue(failure.getMessage().contains("E_MOVE_UNPROVEN"), failure::getMessage);
        }
    }

    @Test void explicitAwaitUsesTypedResultWithoutContextualFutureAnnotation() throws Exception {
        assertEquals("42",run("""
                pub async fnc main(): void {
                  const int base = 40;
                  val int result = await select<int> { default: -> { return base + 2; } };
                  stdio.stdout.write(result);
                  return;
                }
                """));
    }
    @Test void selectedDefaultIsScheduledBeforeAwaitAndCapturesScalarAtSubmission() throws Exception {
        assertEquals("41|99",run("""
                pub async fnc main(): void {
                  let int n = 41;
                  val Channel<int> ready = Channel.new<int>(1);
                  val Future<int> pending = select<int> over
                    default: -> { writech ready, n; return n; }
                  end;
                  set n <- 99;
                  val int event = readch ready;
                  stdio.stdout.write(event);
                  stdio.stdout.write("|");
                  stdio.stdout.write(n);
                  await pending;
                  return;
                }
                """));
    }
    @Test void typedDefaultFutureSettlesAfterLexicalCleanup() throws Exception {
        assertEquals("21F42",run("""
                pub async fnc main(): void {
                  val Future<int> pending = select<int> {
                    default: -> {
                      try {
                        defer stdio.stdout.write("1");
                        defer stdio.stdout.write("2");
                        rt cooperate;
                        return 42;
                      } finally {
                        stdio.stdout.write("F");
                      }
                    }
                  };
                  stdio.stdout.write(await pending);
                  return;
                }
                """));
    }

    @Test void typedDefaultRejectsCallerBorrowAndMissingReturnPath() {
        for(String body:new String[]{
          "val Future<int> result = select<int> { default: -> { if true { return 42; } } };",
          "val Future<int> result = select<int> { default: -> { break; return 42; } };"
        }) assertThrows(IllegalArgumentException.class,
            () -> OresCompiler.parseAndTypeCheck("pub async fnc main(): void { "+body+" return; }"),body);
    }

    @Test void explicitTypeCannotBeReplacedByContextOrImplicitAwait() {
        for(String body:new String[]{
          "val bool result = await select<int> { default: -> { return 42; } };",
          "val Future<bool> result = select<int> { default: -> { return true; } };",
          "val int result = select<int> { default: -> { return 42; } };",
          "val Future<int> result = select<int> { default: -> { return true; } };",
          "val Future<int> result = select<int> { default: -> {} };",
          "val Future<int> result = try select<int> { default: -> { return 42; } };",
          "val Future<int> result = select<int>(3) { default: -> { return 42; } };"
        }) assertThrows(IllegalArgumentException.class,
          () -> OresCompiler.parseAndTypeCheck("pub async fnc main(): void { "+body+" return; }"),body);
    }
    @Test void countedSingleReadGuestReturnsExactProjectedArray() throws Exception {
        assertEquals("6|10|26|99",run("""
                pub async fnc main(): void {
                  val Channel<int> incoming = Channel.new<int>(4);
                  writech incoming, 3; writech incoming, 5;
                  writech incoming, 13; writech incoming, 99;
                  val Future<Array<int>> pending = select<int>(3) over
                    when readch incoming: int value -> { return value * 2; }
                  end;
                  val Array[int] result = await pending;
                  stdio.stdout.write(result[0]); stdio.stdout.write("|");
                  stdio.stdout.write(result[1]); stdio.stdout.write("|");
                  stdio.stdout.write(result[2]); stdio.stdout.write("|");
                  stdio.stdout.write(readch incoming);
                  return;
                }
                """));
    }

    @Test void countedSingleReadFutureAndDirectAwaitExecute() throws Exception {
        assertEquals("42|42",run("""
                pub async fnc main(): void {
                  val Channel<int> incoming = Channel.new<int>(2);
                  writech incoming, 21; writech incoming, 40;
                  val Future<Array<int>> first = select<int>(1) {
                    when readch incoming: int value -> { return value * 2; }
                  };
                  val Array[int] result = await first;
                  val Array[int] second = await select<int>(1) over
                    when readch incoming: int value -> { return value + 2; }
                  end;
                  stdio.stdout.write(result[0]); stdio.stdout.write("|");
                  stdio.stdout.write(second[0]);
                  return;
                }
                """));
    }

    @Test void countedUnsupportedSourceFormsAndContextFailClosed() {
        for (String expression : new String[]{
          "select<int>(-1) { when readch incoming: int n -> { return n; } }",
          "select<int>(17) { when readch incoming: int n -> { return n; } }",
          "select<int>(other/2) { when readch incoming: int n -> { return n; } }",
          "select<int>(missing+2) { when readch incoming: int n -> { return n; } }",
          "select<int>(9223372036854775807+1) { when readch incoming: int n -> { return n; } }",
          "select<int>(0-1) { when readch incoming: int n -> { return n; } }",
          "select<int>(8+9) { when readch incoming: int n -> { return n; } }",
          "select<int>(1/0) { when readch incoming: int n -> { return n; } }",
          "select<int>(1) { when readch incoming: int n -> { return n; } default: -> { return 0; } }",
          "select<int>(1) { when readch incoming: int n -> { return n + other; } }"
        }) assertThrows(IllegalArgumentException.class, () ->
            OresCompiler.parseAndTypeCheck("pub async fnc main(): void { val Channel<int> incoming = Channel.new<int>(4); val int other = 1; val Future<Array<int>> result = "+expression+"; return; }"),expression);
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
                pub async fnc main(): void {
                  val Channel<int> incoming = Channel.new<int>(4);
                  val Future<int> result = select<int>(1) { when readch incoming: int n -> { return n; } };
                  return;
                }
                """));
    }

    // Exact bytes from atto-platform-conformance #608, head
    // 62471273cf3d62abdf24bbfbdf312645a08d578e. Keep unsupported targets separate.
    @Test void portableFivePositiveCountedExactBlobsReturn42() throws Exception {
        for (String name : new String[]{"counted-three", "counted-one", "counted-zero", "counted-dynamic", "counted-dynamic-zero"}) {
            String code = java.nio.file.Files.readString(java.nio.file.Path.of("tests/fixtures/select-source-v2", name + ".atto"));
            try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
                assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID, code, name+".atto")
                        .mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong(), name);
            }
        }
    }

    @Test void zeroCountNeverCommitsAndReturnsFreshEmptyArray() throws Exception {
        assertEquals("0|0|42",run("""
                pub async fnc main(): void {
                  val Channel<int> incoming = Channel.new<int>(1);
                  writech incoming, 42;
                  val Array[int] first = await select<int>(0) {
                    when readch incoming: int n -> { return n * 2; }
                  };
                  val Array[int] second = await select(0) over
                    when readch incoming: int n -> { return n; }
                  end;
                  stdio.stdout.write(first.size); stdio.stdout.write("|");
                  stdio.stdout.write(second.size); stdio.stdout.write("|");
                  stdio.stdout.write(readch incoming);
                  return;
                }
                """));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
                pub async fnc main(): void {
                  val Channel<bool> incoming = Channel.new<bool>(1);
                  val Future<Array<int>> bad = select<int>(0) { when readch incoming: int n -> { return n; } };
                  return;
                }
                """));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
                pub async fnc main(): void {
                  val Future<Array<int>> bad = select<int>(0) { when readch missing: int n -> { return n; } };
                  return;
                }
                """));
    }

    @Test void zeroCountHasTerminalControlHandleBeforeAnyAwait() throws Exception {
        assertEquals("false|#success|0|42",run("""
                pub async fnc main(): void {
                  val Channel<int> incoming = Channel.new<int>(1);
                  writech incoming, 42;
                  val Future<Array<int>> pending = select<int>(0) {
                    when readch incoming: int n -> { return n * 2; }
                  };
                  stdio.stdout.write(pending.cancel());
                  stdio.stdout.write("|");
                  stdio.stdout.write(await pending.get_done());
                  stdio.stdout.write("|");
                  val Array[int] result = await pending;
                  stdio.stdout.write(result.size);
                  stdio.stdout.write("|");
                  stdio.stdout.write(readch incoming);
                  return;
                }
                """));
    }

    @Test void portableSevenNegativeCountedBlobsRejectBeforeExecution() throws Exception {
        for (String name : new String[]{"reject-counted-negative", "reject-counted-bool",
                "reject-counted-scalar", "reject-counted-default", "reject-counted-write", "reject-counted-dynamic-bool", "reject-counted-dynamic-unknown"}) {
            String code = java.nio.file.Files.readString(java.nio.file.Path.of(
                    "tests/fixtures/select-source-v2", name + ".atto"));
            assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(code), name);
        }
    }

    @Test void dynamicCountSnapshotAndZeroGuestExecute() throws Exception {
        assertEquals("6|10|26|99|0|42",run("""
                pub async fnc main(): void {
                  val Channel<int> incoming = Channel.new<int>(4);
                  writech incoming, 3; writech incoming, 5;
                  writech incoming, 13; writech incoming, 99;
                  let int count = 3;
                  val Future<Array<int>> pending = select<int>(count) {
                    when readch incoming: int n -> { return n * 2; }
                  };
                  set count <- 1;
                  val Array[int] result = await pending;
                  stdio.stdout.write(result[0]); stdio.stdout.write("|");
                  stdio.stdout.write(result[1]); stdio.stdout.write("|");
                  stdio.stdout.write(result[2]); stdio.stdout.write("|");
                  stdio.stdout.write(readch incoming); stdio.stdout.write("|");
                  writech incoming, 42; set count <- 0;
                  val Array[int] empty = await select(count) {
                    when readch incoming: int n -> { return n; }
                  };
                  stdio.stdout.write(empty.size); stdio.stdout.write("|");
                  stdio.stdout.write(readch incoming);
                  return;
                }
                """));
    }

    @Test void dynamicCountInvalidBeforeTaskAdmission() {
        for (String value : new String[]{"-1", "17", "9223372036854775807"}) {
            var ex = assertThrows(org.graalvm.polyglot.PolyglotException.class, () -> run(
                "pub async fnc main(): void { val int count = "+value+"; val Channel<int> incoming = Channel.new<int>(1); val Future<Array<int>> result = select<int>(count) { when readch incoming: int n -> { return n; } }; return; }"));
            assertTrue(ex.getMessage().contains("SelectCountInvalid"), ex.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
                pub async fnc main(): void {
                  val bool count = true;
                  val Channel<int> incoming = Channel.new<int>(1);
                  val Future<Array<int>> bad = select<int>(count) { when readch incoming: int n -> { return n; } };
                  return;
                }
                """));
    }

    @Test void countedProjectionBudgetAndWrongPayloadRejected() {
        String projection = "n" + " + 1".repeat(64);
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                "pub async fnc main(): void { val Channel<int> incoming = Channel.new<int>(4); val Future<Array<int>> result = select<int>(1) { when readch incoming: int n -> { return "+projection+"; } }; return; }"));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
                pub async fnc main(): void {
                  val Channel<bool> incoming = Channel.new<bool>(4);
                  val Future<Array<int>> result = select<int>(1) { when readch incoming: int n -> { return n; } };
                  return;
                }
                """));
    }

    @Test void constantCountExpressionGuestAndZeroExecute() throws Exception {
        assertEquals("6|10|26|99|0|42",run("""
                pub async fnc main(): void {
                  val Channel<int> incoming = Channel.new<int>(4);
                  writech incoming, 3; writech incoming, 5;
                  writech incoming, 13; writech incoming, 99;
                  val Array[int] result = await select<int>(1+2*1) {
                    when readch incoming: int n -> { return n * 2; }
                  };
                  stdio.stdout.write(result[0]); stdio.stdout.write("|");
                  stdio.stdout.write(result[1]); stdio.stdout.write("|");
                  stdio.stdout.write(result[2]); stdio.stdout.write("|");
                  stdio.stdout.write(readch incoming); stdio.stdout.write("|");
                  writech incoming, 42;
                  val Array[int] empty = await select((2+3)-5) {
                    when readch incoming: int n -> { return n; }
                  };
                  stdio.stdout.write(empty.size); stdio.stdout.write("|");
                  stdio.stdout.write(readch incoming);
                  return;
                }
                """));
    }

    @Test void constantCountExpressionBudgetRejectsBeforeExecution() {
        String count = "1" + " + 0".repeat(64);
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                "pub async fnc main(): void { val Channel<int> incoming = Channel.new<int>(4); val Future<Array<int>> result = select<int>("+count+") { when readch incoming: int n -> { return n; } }; return; }"));
    }

    @Test void lexicalArithmeticCountSnapshotsBeforeSourceCapture() throws Exception {
        assertEquals("6|10|26|99|0|42", run("""
                pub async fnc main(): void {
                  val Channel<int> incoming = Channel.new<int>(4);
                  writech incoming, 3; writech incoming, 5;
                  writech incoming, 13; writech incoming, 99;
                  let int base = 1; let int factor = 2;
                  val Future<Array<int>> pending = select<int>(base+factor*1) {
                    when readch incoming: int n -> { return n * 2; }
                  };
                  set base <- 0; set factor <- 0;
                  val Array[int] result = await pending;
                  stdio.stdout.write(result[0]); stdio.stdout.write("|");
                  stdio.stdout.write(result[1]); stdio.stdout.write("|");
                  stdio.stdout.write(result[2]); stdio.stdout.write("|");
                  stdio.stdout.write(readch incoming); stdio.stdout.write("|");
                  writech incoming, 42;
                  val Array[int] empty = await select<int>(base+factor) {
                    when readch incoming: int n -> { return n; }
                  };
                  stdio.stdout.write(empty.size); stdio.stdout.write("|");
                  stdio.stdout.write(readch incoming);
                  return;
                }
                """));
    }

    @Test void lexicalArithmeticRejectsInvalidCountsAndNonIntegerOperands() {
        for (String input : new String[]{"-2", "16", "9223372036854775807"}) {
            var ex = assertThrows(org.graalvm.polyglot.PolyglotException.class, () -> run(
                "pub async fnc main(): void { val int count = "+input+"; val Channel<int> incoming = Channel.new<int>(1); val Future<Array<int>> result = select<int>(count+1) { when readch incoming: int n -> { return n; } }; return; }"));
            assertTrue(ex.getMessage().contains("SelectCountInvalid"), ex.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                "pub async fnc main(): void { val bool count = true; val Channel<int> incoming = Channel.new<int>(1); val Future<Array<int>> result = select<int>(count+1) { when readch incoming: int n -> { return n; } }; return; }"));
    }

    @Test void countedGuestCancellationAfterCommittedProgress() throws Exception {
        // The second write cannot finish until the counted guest consumes
        // at least one input. The host regression independently proves
        // physical retirement; this checks the compiled guest completion.
        assertEquals("true|#cancelled", run("""
                pub async fnc main(): void {
                  val Channel<int> incoming = Channel.new<int>(1);
                  writech incoming, 10;
                  val Future<Array<int>> pending = select<int>(4) {
                    when readch incoming: int n -> { return n; }
                  };
                  writech incoming, 20;
                  writech incoming, 30;
                  // The third write forces progress beyond the first read.
                  // A fourth read may be pending; it must not steal data
                  // after the task's get_done receipt.
                  stdio.stdout.write(pending.cancel());
                  stdio.stdout.write("|");
                  stdio.stdout.write(await pending.get_done());
                  return;
                }
                """));
    }

    @Test void countedGuestExhaustionUsesAggregateCursor() throws Exception {
        var failure = assertThrows(org.graalvm.polyglot.PolyglotException.class, () -> run("""
                pub async fnc main(): void {
                  val Channel<int> incoming = Channel.new<int>(1);
                  writech incoming, 42;
                  incoming.close();
                  val Array[int] result = await select<int>(2) {
                    when readch incoming: int n -> { return n; }
                  };
                  stdio.stdout.write(result.size);
                  return;
                }
                """));
        assertTrue(failure.getMessage().contains("all counted selection sources exhausted"), failure.getMessage());
    }

    // A tracked default task is not necessarily ready at select construction.
    // Observe its physical completion without consuming the Future's value.
    // This is a distinct readiness-controlled regression, not a replacement
    // for the exact shared fixture or its unresolved scheduling assumption.
    @Test void distinctAliasProjectionWithExplicitReadinessFence() throws Exception {
        String original = java.nio.file.Files.readString(java.nio.file.Path.of(
                "tests/fixtures/select-source-v2/counted-distinct-alias-projection.atto"));
        String anchor = "  val Array[int] values = await select<int>(4) fair over";
        assertTrue(original.contains(anchor));
        String code = original.replace(anchor,
                "  await pending.get_done();\n" + anchor);
        for (int trial = 0; trial < 32; trial++) {
            try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
                assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID, code,
                        "distinct-alias-readiness-fence.atto")
                        .mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong(),
                        "readiness-fenced trial " + trial);
            }
        }
    }

    @Test void portableMixedCountedExactBlobsReturn42() throws Exception {
        for (String name : new String[]{"counted-mixed-future-alias", "counted-multi-channel-fair", "counted-distinct-alias-projection", "counted-mixed-zero"}) {
            String code = java.nio.file.Files.readString(java.nio.file.Path.of(
                    "tests/fixtures/select-source-v2", name + ".atto"));
            try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
                assertEquals(42L, context.eval(Source.newBuilder(OresLanguage.ID, code, name+".atto")
                        .mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong(), name);
            }
        }
    }

    @Test void dynamicMultiChannelCountUsesPersistentFairRotation() throws Exception {
        assertEquals("11|22|13|99", run("""
                pub async fnc main(): void {
                  val Channel<int> a = Channel.new<int>(2);
                  val Channel<int> b = Channel.new<int>(2);
                  writech a, 1; writech a, 3;
                  writech b, 2; writech b, 99;
                  val int count = 3;
                  val Array[int] values = await select<int>(count) fair over
                    when readch a: int n -> { return n + 10; }
                    when readch b: int n -> { return n + 20; }
                  end;
                  stdio.stdout.write(values[0]); stdio.stdout.write("|");
                  stdio.stdout.write(values[1]); stdio.stdout.write("|");
                  stdio.stdout.write(values[2]); stdio.stdout.write("|");
                  stdio.stdout.write(readch b); return;
                }
                """));
    }

    @Test void literalMixedZeroDoesNotCaptureOrConsumeAnySource() throws Exception {
        assertEquals("false|0|20|22", run("""
                pub async fnc main(): void {
                  val Channel<int> incoming = Channel.new<int>(1);
                  writech incoming, 22;
                  val Future<int> f = select<int> { default: -> { return 20; } };
                  val Future<Array<int>> empty = select<int>(0) fair over
                    when await f: int n -> { return n + 1; }
                    when readch incoming: int n -> { return n * 2; }
                    when await f: int n -> { return n; }
                  end;
                  stdio.stdout.write(empty.cancel()); stdio.stdout.write("|");
                  val Array[int] values = await empty;
                  stdio.stdout.write(values.size); stdio.stdout.write("|");
                  stdio.stdout.write(await f); stdio.stdout.write("|");
                  stdio.stdout.write(readch incoming);
                  return;
                }
                """));
    }

    @Test void mixedZeroStillChecksEveryLexicalWitness() {
        for (String arm : new String[]{
                "when readch missing: int n -> { return n; }",
                "when await incoming: int n -> { return n; }",
                "when readch f: int n -> { return n; }",
                "when readch wrong: int n -> { return n; }"
        }) assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                "pub async fnc main(): void { val Channel<int> incoming = Channel.new<int>(1); "
                + "val Channel<bool> wrong = Channel.new<bool>(1); "
                + "val Future<int> f = select<int> { default: -> { return 20; } }; "
                + "val Future<Array<int>> result = select<int>(0) { when readch incoming: int n -> { return n; } "
                + arm + " }; return; }"), arm);
    }

    private static String run(String program) throws Exception {
        var out=new ByteArrayOutputStream();
        try(var context=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()){
            context.eval(Source.newBuilder(OresLanguage.ID,program,"typed-default-select.atto")
              .mimeType(OresLanguage.MIME_TYPE).buildLiteral());
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
