package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class SourceTextTailGuestTest {
    @TempDir Path temporary;
    private static final IsolatePolicy POLICY = IsolatePolicy.developer()
            .withCapabilities(IsolatePolicy.Capability.FILESYSTEM_READ);

    private static RuntimePermissions grant(Path file) {
        return RuntimePermissions.denyAll().withAllowed(RuntimePermissions.Permission.READ, file.toString());
    }

    private int run(Path path, String body, RuntimePermissions permissions) throws Exception {
        Path entry = temporary.resolve("main.atto");
        Files.writeString(entry, """
                import namespace fs from std.fs;
                pub susp fnc main(): int {
                  val result = fs.open_text_tail("%s", 2);
                  %s
                }
                """.formatted(path, body));
        LinkedProgramRunner.validate(entry, Map.of());
        return LinkedProgramRunner.runWithExitStatus(entry, POLICY, permissions,
                PermissionCheckMode.RUNTIME, ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayOutputStream(), new ByteArrayOutputStream()).exitStatus();
    }

    @Test void guestSeesOnlyCompleteRecentLinesAndRetiresHandle() throws Exception {
        Path log = Files.writeString(temporary.toRealPath().resolve("log"), "old\ncafé\r\nlast\npending");
        assertEquals(42, run(log, """
                if result.is_err() do return 1; fi
                val tail = (take! result).unwrap();
                if tail.initial_count() != 2 do return 2; fi
                if tail.initial_at(0) neq "café" || tail.initial_at(1) neq "last" do return 3; fi
                tail.release_initial();
                if tail.initial_count() != 0 do return 4; fi
                if tail.close().is_err() do return 5; fi
                if !tail.close().is_err() do return 6; fi
                return 42;
                """, grant(log)));
    }

    @Test void guestRequiresExactExplicitGrantAndRejectsAlias() throws Exception {
        Path log = Files.writeString(temporary.toRealPath().resolve("log"), "one\n");
        Path alias = Files.createSymbolicLink(log.resolveSibling("link"), log);
        String body = "if result.is_err() do return 42; fi return 7;";
        assertEquals(42, run(log, body, RuntimePermissions.denyAll()));
        assertEquals(42, run(alias, body, grant(alias)));
    }

    @FunctionalInterface interface Probe { void check(OresContext runtime, Path file) throws Exception; }
    private void probe(Probe test) throws Exception {
        Path log = Files.createFile(temporary.toRealPath().resolve("log"));
        try (var engine = POLICY.restrictedContextBuilder(ExecutionProfile.serverJit(),
                Set.of(), grant(log), PermissionCheckMode.RUNTIME).build()) {
            engine.initialize(OresLanguage.ID);
            engine.enter();
            try { test.check(OresContext.get(null), log); }
            finally { engine.leave(); }
        }
    }

    @Test void losingSelectionPreservesLineAndSplitScalar() throws Exception {
        probe((runtime, file) -> {
            Files.write(file, new byte[] { 'x', '\n', (byte) 0xc3 });
            try (var tail = SourceTextTail.open(runtime, file.toString(), 1)) {
                assertEquals("x", tail.initialAt(0));
                assertNull(tail.poll());
                Files.write(file, new byte[] { (byte) 0xa9, '\r' }, StandardOpenOption.APPEND);
                assertNull(tail.poll());
                Files.writeString(file, "\nnext\n", StandardOpenOption.APPEND);
                var loser = tail.poll();
                assertNotNull(loser);
                assertThrows(IllegalStateException.class, tail::poll);
                assertFalse(tail.retire());
                loser.close();
                var winner = tail.poll();
                assertThrows(IllegalStateException.class, loser::commit);
                assertEquals("é", winner.commit());
                assertThrows(IllegalStateException.class, winner::commit);
                assertEquals("next", tail.poll().commit());
                assertNull(tail.poll());
                assertTrue(tail.retire());
                assertFalse(tail.retire());
            }
        });
    }

    @Test void rejectsTruncationReplacementAndInvalidEncoding() throws Exception {
        probe((runtime, file) -> {
            Files.writeString(file, "abc\n");
            try (var tail = SourceTextTail.open(runtime, file.toString(), 2)) {
                Files.writeString(file, "");
                assertThrows(IOException.class, tail::poll);
            }
            try (var tail = SourceTextTail.open(runtime, file.toString(), 1)) {
                Files.move(file, file.resolveSibling("rotated"));
                Files.writeString(file, "new\n");
                assertThrows(IOException.class, tail::poll);
            }
            Files.write(file, new byte[] { (byte) 0x80, '\n' });
            assertThrows(IOException.class, () -> SourceTextTail.open(runtime, file.toString(), 1));
        });
    }

    @Test void boundsWindowsPayloadBytesAndCrLf() throws Exception {
        probe((runtime, file) -> {
            assertThrows(IllegalArgumentException.class, () -> SourceTextTail.open(runtime, file.toString(), 0));
            assertThrows(IllegalArgumentException.class, () -> SourceTextTail.open(runtime, file.toString(), 10_001));
            String full = "é".repeat(32_768);
            Files.writeString(file, full + "\r\n");
            try (var tail = SourceTextTail.open(runtime, file.toString(), 1)) {
                assertEquals(full, tail.initialAt(0));
                Files.writeString(file, full + "!", StandardOpenOption.APPEND);
                assertThrows(IOException.class, tail::poll);
            }
            assertThrows(IOException.class, () -> SourceTextTail.open(runtime, file.toString(), 1));
        });
    }

    @Test void fileAuthorityCannotBeForgedCopiedSharedOrUsedAfterTransfer() throws Exception {
        Path entry = temporary.resolve("main.atto");
        String open = "val result = fs.open_text_tail(\"ignored\", 2); val tail = (take! result).unwrap(); ";
        for (var test : Map.of(
                "val forged = new fs.TextTail();", "private to its declaring module",
                "val wrong = fs.open_text_tail(\"ignored\", false);", "BOOL but expected INT",
                open + "val handle = tail.handle;", "private field 'TextTail.handle'",
                open + "val alias = copy! tail;", "E_COPY_FORBIDDEN",
                open + "val alias = copy!! tail;", "E_COPY_GRAPH_UNPROVEN",
                open + "val alias = share! tail;", "E_SHARE_ALIAS",
                open + "val owned = take! tail; tail.initial_count();", "E_MOVED").entrySet()) {
            Files.writeString(entry, "import namespace fs from std.fs; pub susp fnc main(): int { "
                    + test.getKey() + " return 42; }");
            Exception failure = assertThrows(Exception.class,
                    () -> LinkedProgramRunner.validate(entry, Map.of()), test.getKey());
            assertTrue(failure.toString().contains(test.getValue()), failure::toString);
        }
    }
}
