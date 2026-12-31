package dev.oreslang.types;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class BorrowReportCacheTest {
    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final String SRC = "define class C as pub let int x = 1; end\n"
            + "fnc get(C c): int { return c.x; }\n"
            + "pub fnc main(): int { val c = new C(); return get(c); }\n";

    private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    @Test
    void hitsReturnTheComputedReportAndAnyInputChangeIsAMiss(@TempDir Path dir) throws Exception {
        BorrowReportCache cache = new BorrowReportCache(dir, new byte[] {1});
        AtomicInteger computed = new AtomicInteger();
        String fresh = BorrowReportV1.report(SRC, "a.atto", SHA);
        java.util.function.Supplier<String> compute = () -> {
            computed.incrementAndGet();
            return BorrowReportV1.report(SRC, "a.atto", SHA);
        };
        assertEquals(fresh, cache.report(bytes(SRC), "a.atto", SHA, compute));
        assertEquals(fresh, cache.report(bytes(SRC), "a.atto", SHA, compute));
        assertEquals(1, computed.get());
        assertEquals(1, cache.hits());
        assertEquals(1, cache.misses());

        // Every key input matters: source bytes, path, stated SHA, compiler identity.
        String k = cache.key(bytes(SRC), "a.atto", SHA);
        assertNotEquals(k, cache.key(bytes(SRC + " "), "a.atto", SHA));
        assertNotEquals(k, cache.key(bytes(SRC), "b.atto", SHA));
        assertNotEquals(k, cache.key(bytes(SRC), "a.atto", SHA.replace('0', 'f')));
        assertNotEquals(k, new BorrowReportCache(dir, new byte[] {2}).key(bytes(SRC), "a.atto", SHA));
        // Length prefixes keep field boundaries unambiguous.
        assertNotEquals(cache.key(bytes("x"), "ab", SHA), cache.key(bytes("bx"), "a", SHA));
    }

    @Test
    void corruptOrForeignEntriesAreMissesAndAreRewritten(@TempDir Path dir) throws Exception {
        BorrowReportCache cache = new BorrowReportCache(dir, new byte[] {3});
        String key = cache.key(bytes(SRC), "a.atto", SHA);
        Path entry = dir.resolve(key.substring(0, 2)).resolve(key + ".jsonl");
        Files.createDirectories(entry.getParent());
        Files.writeString(entry, "#atto-borrow-report-cache-key deadbeef\n{\"forged\":true}\n");
        String fresh = BorrowReportV1.report(SRC, "a.atto", SHA);
        assertEquals(fresh, cache.report(bytes(SRC), "a.atto", SHA, () -> BorrowReportV1.report(SRC, "a.atto", SHA)));
        assertEquals(1, cache.misses());
        assertEquals(fresh, cache.report(bytes(SRC), "a.atto", SHA, () -> fail("must hit after rewrite")));
        assertEquals(1, cache.hits());
    }

    @Test
    void compilerIdentityIsStableWithinOneBuild() throws Exception {
        assertArrayEquals(BorrowReportCache.compilerIdentity(), BorrowReportCache.compilerIdentity());
        assertEquals(32, BorrowReportCache.compilerIdentity().length);
    }

    @Test
    void cliOutputIsIdenticalWithAColdAndAWarmCache(@TempDir Path dir) throws Exception {
        Path a = dir.resolve("a.atto");
        Path b = dir.resolve("b.atto");
        Files.writeString(a, SRC);
        Files.writeString(b, SRC.replace("get(c)", "get(c) + 1"));
        Path cacheDir = dir.resolve("cache");
        String plain = run(dir, "plain.jsonl", null, a, b);
        String cold = run(dir, "cold.jsonl", cacheDir, a, b);
        String warm = run(dir, "warm.jsonl", cacheDir, a, b);
        assertEquals(plain, cold);
        assertEquals(plain, warm);
        assertFalse(plain.isEmpty());
        try (Stream<Path> entries = Files.walk(cacheDir)) {
            assertEquals(2, entries.filter(p -> p.toString().endsWith(".jsonl")).count());
        }
        // Editing one file re-exports only that file.
        Files.writeString(b, SRC.replace("get(c)", "get(c) + 2"));
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertEquals(0, BorrowReportCli.run(new String[] {"--emit-borrow-report", a.toString(), b.toString(),
                "--out", dir.resolve("edit.jsonl").toString(), "--compiler-git-sha", SHA,
                "--cache-dir", cacheDir.toString()}, new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(err, true, StandardCharsets.UTF_8)));
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("1 hits, 1 misses"), err.toString(StandardCharsets.UTF_8));
    }

    private static String run(Path dir, String out, Path cacheDir, Path... sources) throws Exception {
        java.util.List<String> args = new java.util.ArrayList<>();
        args.add("--emit-borrow-report");
        for (Path s : sources) args.add(s.toString());
        args.add("--out");
        args.add(dir.resolve(out).toString());
        args.add("--compiler-git-sha");
        args.add(SHA);
        if (cacheDir != null) {
            args.add("--cache-dir");
            args.add(cacheDir.toString());
        }
        PrintStream sink = new PrintStream(new ByteArrayOutputStream());
        assertEquals(0, BorrowReportCli.run(args.toArray(String[]::new), sink, sink));
        return Files.readString(dir.resolve(out));
    }
}
