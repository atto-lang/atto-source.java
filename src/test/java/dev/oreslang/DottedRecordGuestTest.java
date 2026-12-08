package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.PermissionCheckMode;
import dev.oreslang.runtime.RuntimePermissions;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

final class DottedRecordGuestTest {
    @TempDir Path directory;
    // Separate trusted checked-AST carrier. Do not count this as ordinary
    // Truffle source-entry parity; the direct source tests below remain.
    private static void runCheckedAst(String source, String expected) throws Exception {
        var checked = OresCompiler.parseAndTypeCheckStrictAtto(source);
        var out = new ByteArrayOutputStream();
        String id = "record-pun-checked-guest.atto";
        try (var lease = OresLanguage.openPrecheckedProgram(id, source, checked);
             Context context = Context.newBuilder(OresLanguage.ID)
                 .allowAllAccess(false).out(out).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source, id)
                    .mimeType(OresLanguage.MIME_TYPE).cached(false).build());
        }
        assertEquals(expected, out.toString(StandardCharsets.UTF_8));
    }

    @Test void checkedAstNestedRecordPunsRunActualGuest() throws Exception {
        runCheckedAst("""
            pub fnc main(): void {
                const v = .{x: 5};
                const a = .{:v};
                const b = {v: {x: 5}};
                const c = {v: {:v}};
                stdio.stdout.write(a.v.x + b.v.x + c.v.v.x + 27);
                return;
            }
            """, "42");
    }

    private void run(String source, String expected) throws Exception {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto(source));
        var out = new ByteArrayOutputStream();
        Path entry = directory.resolve("dotted-record-guest.atto");
        Files.writeString(entry, source);
        // The production strict source entry validates the file and complete
        // profile before executing it. A .atto filename alone does not select
        // strict grammar in the legacy Polyglot Context entry.
        var policy = new IsolatePolicy(Set.of(IsolatePolicy.Capability.STDOUT),
                128L * 1024 * 1024, 1024, Duration.ofSeconds(30), false);
        var result = LinkedProgramRunner.runStrictStandaloneAtto(entry, policy,
                RuntimePermissions.fromCapabilities(policy.capabilities()),
                PermissionCheckMode.COMPILE, ExecutionProfile.parse("jit", "server"),
                Set.of(), Map.of(), null, out, new ByteArrayOutputStream());
        assertEquals(0, result.exitStatus());
        assertEquals(expected, out.toString(StandardCharsets.UTF_8));
    }

    @Test void nestedPunsAreRealGuestValuesNotFlattened() throws Exception {
        run("""
            pub fnc main(): void {
                const v = .{x: 5};
                const a = .{:v};
                const b = {v: {x: 5}};
                const c = {v: {:v}};
                stdio.stdout.write(a.v.x + b.v.x + c.v.v.x + 27);
                return;
            }
            """, "42");
    }

    @Test void emptyRecordsAndAnonymousArgumentsRun() throws Exception {
        run("""
            fnc sum(record {x: int} a, record {x: int} b): int {
                return a.x + b.x;
            }
            pub fnc main(): void {
                const Record a = {};
                const Record b = .{};
                const x = 21;
                stdio.stdout.write(sum({:x}, .{:x}));
                return;
            }
            """, "42");
    }

    @Test void duplicateAndBareCaptureRejectInProductionParser() {
        for (String expr : new String[]{".{:v, v: 1}", "{v: :v}", ".{v => 5}"}) {
            String s = "pub fnc main(): void { const v = 5; const r = " + expr + "; return; }";
            assertThrows(IllegalArgumentException.class, () -> Parser.parseStrictAtto(s), s);
        }
    }

    @Test void undefinedCaptureReachesSemanticAdmissionAndRejects() {
        String s = "pub fnc main(): void { const r = .{:missing}; return; }";
        assertDoesNotThrow(() -> Parser.parseStrictAtto(s));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheckStrictAtto(s));
    }

    @Test void readonlyCaptureCannotCreateWritableAlias() {
        String s = """
            pub fnc main(): void {
                const v = .{x: 5};
                const r = .{:v};
                r.v.x = 42;
                return;
            }
            """;
        assertDoesNotThrow(() -> Parser.parseStrictAtto(s));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheckStrictAtto(s));
    }
}
