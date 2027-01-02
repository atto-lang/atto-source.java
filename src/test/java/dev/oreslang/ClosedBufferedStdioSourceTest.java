package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

final class ClosedBufferedStdioSourceTest {
    @Test void actualSourceUsesBothDescriptorsThroughOrdinaryCallers() throws Exception {
        String text = """
                fnc leaf(string msg): void {
                  stdio.out.write(msg);
                  process.stderr.write_line(msg);
                  return;
                }
                fnc middle(string msg): void { leaf(msg); return; }
                pub fnc main(): int {
                  middle("A");
                  process.stdout.write_line("B");
                  stdio.err.write("C");
                  return 42;
                }
                """;
        String id = "buffered-stdio-v1.ores";
        var source = Source.newBuilder(OresLanguage.ID, text, id).cached(false)
                .mimeType(OresLanguage.MIME_TYPE).build();
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                .option("engine.WarnInterpreterOnly", "false")
                .out(out).err(err).build();
             var lease = OresLanguage.openClosedBufferedStdio(id, text)) {
            assertEquals(42, context.eval(source).asInt());
        }
        assertEquals("AB\n", out.toString(StandardCharsets.UTF_8));
        assertEquals("A\nC", err.toString(StandardCharsets.UTF_8));
    }
    @Test void restrictedAdmissionDoesNotReplaceTheOrdinaryCompilerGate() {
        String text = "pub fnc main(): int { stdio.out.write(\"x\"); return 1; }";
        assertThrows(IllegalArgumentException.class, () -> dev.oreslang.compiler.OresCompiler.parseAndTypeCheck(text));
        for (String invalid : new String[]{
                "fnc loop(): void { loop(); stdio.out.write(\"x\"); return; } pub fnc main(): int { loop(); return 1; }",
                "pub fnc main(): int { stdio.out.write(\"x\"); stdio.println(\"y\"); return 1; }"}) {
            assertThrows(IllegalArgumentException.class, () -> OresLanguage.openClosedBufferedStdio("rejected.ores", invalid));
        }
    }

    @Test void acyclicExponentialCallExpansionFailsClosed() {
        StringBuilder source = new StringBuilder("fnc leaf(): void { stdio.out.write(\"x\"); return; } ");
        String prior = "leaf";
        for (int i = 0; i < 12; i++) {
            String name = "f" + i;
            source.append("fnc ").append(name).append("(): void { ")
                    .append(prior).append("(); ").append(prior).append("(); return; } ");
            prior = name;
        }
        source.append("pub fnc main(): int { ").append(prior).append("(); return 1; }");
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OresLanguage.openClosedBufferedStdio("expansion.ores", source.toString()));
        assertTrue(failure.getMessage().contains("BUFFERED_STDIO_CLOSED_PROFILE_UNSUPPORTED"));
    }

    @Test
    @org.junit.jupiter.api.Timeout(40)
    void actualSourceWaitsAtFullOutputCallBeforeExecutingNextStatement() throws Exception {
        String frame = "x".repeat(65_536);
        String text = "fnc fill(string msg): void { "
                + "stdio.out.write(msg); ".repeat(64) + "return; } "
                + "fnc tail(): void { const string next = \"AFTER\"; const string msg = \"TAIL\"; "
                + "const string retained = next; stdio.err.write_line(\"BEFORE\"); "
                + "process.stdout.write_line(msg); stdio.err.write_line(retained); return; } "
                + "pub fnc main(): int { fill(\"" + frame + "\"); tail(); return 42; }";
        String id = "buffered-stdio-pressure.ores";
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var before = new java.util.concurrent.CountDownLatch(1);
        var after = new java.util.concurrent.CountDownLatch(1);
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var gated = new java.io.OutputStream() {
            private void waitForRelease() throws java.io.IOException {
                entered.countDown();
                try {
                    if (!release.await(20, java.util.concurrent.TimeUnit.SECONDS))
                        throw new java.io.IOException("test output gate timed out");
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException(failure);
                }
            }
            @Override public void write(int b) throws java.io.IOException {
                waitForRelease(); out.write(b);
            }
            @Override public void write(byte[] b, int offset, int length) throws java.io.IOException {
                waitForRelease(); out.write(b, offset, length);
            }
        };
        var diagnostic = new java.io.OutputStream() {
            private void observe() {
                String value = err.toString(StandardCharsets.UTF_8);
                if (value.contains("BEFORE\n")) before.countDown();
                if (value.contains("AFTER\n")) after.countDown();
            }
            @Override public void write(int b) { err.write(b); observe(); }
            @Override public void write(byte[] b, int offset, int length) {
                err.write(b, offset, length); observe();
            }
        };
        var host = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var result = host.submit(() -> {
                var source = Source.newBuilder(OresLanguage.ID, text, id).cached(false)
                        .mimeType(OresLanguage.MIME_TYPE).build();
                try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                .option("engine.WarnInterpreterOnly", "false")
                        .out(gated).err(diagnostic).build();
                     var lease = OresLanguage.openClosedBufferedStdio(id, text)) {
                    return context.eval(source).asInt();
                }
            });
            assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(before.await(10, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(after.await(300, java.util.concurrent.TimeUnit.MILLISECONDS),
                    "guest ran beyond a full-buffer admission");
            assertFalse(result.isDone());
            release.countDown();
            assertEquals(42, result.get(10, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(frame.repeat(64) + "TAIL\n", out.toString(StandardCharsets.UTF_8));
            assertEquals("BEFORE\nAFTER\n", err.toString(StandardCharsets.UTF_8));
        } finally {
            release.countDown();
            host.shutdownNow();
        }
    }

    @Test void exactSharedAttoFixtureAndOneShotUncachedAuthority() throws Exception {
        byte[] bytes;
        try (var stream = getClass().getResourceAsStream("/stdio-dual-endpoint-v1/main.atto")) {
            assertNotNull(stream);
            bytes = stream.readAllBytes();
        }
        var sha = java.security.MessageDigest.getInstance("SHA-1");
        sha.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.UTF_8));
        assertEquals("3f7e1c231231c4d85d1d22aace2e06743261e80b",
                java.util.HexFormat.of().formatHex(sha.digest(bytes)));
        String text = new String(bytes, StandardCharsets.UTF_8);
        String id = "stdio-dual-endpoint-v1.atto";
        var source = Source.newBuilder(OresLanguage.ID, text, id).cached(false)
                .mimeType(OresLanguage.MIME_TYPE).build();
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                .option("engine.WarnInterpreterOnly", "false")
                .out(out).err(err).build()) {
            try (var lease = OresLanguage.openClosedBufferedStdio(id, text)) {
                assertEquals(1, context.eval(source).asInt());
            }
            // No cached executable or remaining authority may authorize a
            // second ordinary evaluation of exactly the same source.
            assertThrows(RuntimeException.class, () -> context.eval(source));
        }
        assertEquals("Hello\n", out.toString(StandardCharsets.UTF_8));
        assertEquals("Diagnostic\n", err.toString(StandardCharsets.UTF_8));

        var cached = Source.newBuilder(OresLanguage.ID, text, id).cached(true)
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                .option("engine.WarnInterpreterOnly", "false").build();
             var lease = OresLanguage.openClosedBufferedStdio(id, text)) {
            var denied = assertThrows(RuntimeException.class, () -> context.eval(cached));
            assertTrue(denied.getMessage().contains("requires uncached source"), denied.getMessage());
        }
    }

    @Test void immutableLocalAliasesAreCheckedAndMutableOrShadowingBindingsDenied() throws Exception {
        String text = """
                fnc leaf(string p): void {
                  const string a = p;
                  const b = a;
                  stdio.out.write_line(b);
                  return;
                }
                pub fnc main(): int {
                  const string message = "local";
                  leaf(message);
                  return 42;
                }
                """;
        String id = "buffered-stdio-locals.atto";
        var out = new ByteArrayOutputStream();
        var source = Source.newBuilder(OresLanguage.ID, text, id).cached(false)
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                .option("engine.WarnInterpreterOnly", "false")
                .out(out).build();
             var lease = OresLanguage.openClosedBufferedStdio(id, text)) {
            assertEquals(42, context.eval(source).asInt());
        }
        assertEquals("local\n", out.toString(StandardCharsets.UTF_8));
        for (String binding : new String[]{
                "let mut message = \"x\";", "const int message = 1;",
                "const string stdio = \"x\";", "const string helper = \"x\";"}) {
            String invalid = "fnc helper(): void { return; } pub fnc main(): int { "
                    + binding + " process.stderr.write_line(\"x\"); return 1; }";
            assertThrows(IllegalArgumentException.class,
                    () -> OresLanguage.openClosedBufferedStdio("rejected-local.atto", invalid), binding);
        }
    }

    @Test void actualMetadataAliasesShareStderrInSourceOrder() throws Exception {
        String text = """
                fnc leaf(string value): void {
                  stdio.meta.write_line(value);
                  process.stderr.write("err");
                  process.stdmeta.write_line("😀");
                  return;
                }
                pub fnc main(): int {
                  stdio.out.write_line("out");
                  leaf("é");
                  stdio.err.write_line("end");
                  return 7;
                }
                """;
        String id = "closed-metadata-fallback.atto";
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var source = Source.newBuilder(OresLanguage.ID, text, id).cached(false)
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false)
                .option("engine.WarnInterpreterOnly", "false")
                .out(out).err(err).build();
             var lease = OresLanguage.openClosedBufferedStdio(id, text)) {
            assertEquals(7, context.eval(source).asInt());
        }
        assertEquals("out\n", out.toString(StandardCharsets.UTF_8));
        assertEquals("é\nerr😀\nend\n", err.toString(StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class, () ->
                dev.oreslang.compiler.OresCompiler.parseAndTypeCheck(text));
        for (String bad : new String[]{
                "stdio.meta.read_line();", "process.stdmeta.write_line(4);",
                "stdio.meta.write_line(\"a\",\"b\");", "stdio.stdmeta.write_line(\"x\");",
                "process.meta.write_line(\"x\");"}) {
            String invalid = "pub fnc main(): int { " + bad + " return 0; }";
            assertThrows(IllegalArgumentException.class, () ->
                    OresLanguage.openClosedBufferedStdio("bad-meta.atto", invalid), bad);
        }
    }
}
