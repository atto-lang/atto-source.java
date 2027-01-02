package dev.oreslang.runtime;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class SourceStdinGuestTest {
    @TempDir Path temp;

    private int run(String body, byte[] data) throws Exception {
        var entry = Files.writeString(temp.resolve("main.atto"), "pub susp fnc main(): int { " + body + " }");
        return LinkedProgramRunner.runWithInput(entry, IsolatePolicy.developer(), RuntimePermissions.denyAll(),
                PermissionCheckMode.RUNTIME, ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(data), new ByteArrayOutputStream(), new ByteArrayOutputStream()).exitStatus();
    }

    @Test void typedGuestReadSeparatesBlankLineUnicodeFinalFragmentAndEof() throws Exception {
        assertEquals(42, run("""
                val first = readch stdio.in;
                if first.is_err() do return 1; fi
                val empty = (take! first).unwrap();
                if empty.is_none() || empty.unwrap() neq "" do return 2; fi
                val second = try readch stdio.in;
                if second.is_none() do return 3; fi
                val row = (take! second).unwrap();
                if row.is_err() || (take! row).unwrap().unwrap() neq "café" do return 4; fi
                val final_record = readch stdio.in;
                if final_record.is_err() do return 5; fi
                if !(take! final_record).unwrap().is_none() do return 6; fi
                return 42;
                """, "\r\ncafé".getBytes(StandardCharsets.UTF_8)));
    }

    @Test void malformedUtf8AndOverlongRecordsAreErrors() throws Exception {
        String body = "val line = readch stdio.in; if line.is_err() do return 42; fi return 0;";
        assertEquals(42, run(body, new byte[]{(byte) 0x80, '\n'}));
        assertEquals(42, run(body, "a".repeat(65537).getBytes(StandardCharsets.UTF_8)));
    }

    @Test void guestSelectPreservesStdinAndTailAcrossARealPipe() throws Exception {
        Path log = Files.writeString(temp.toRealPath().resolve("live.txt"), "initial\n");
        Path source = Files.writeString(temp.resolve("main.atto"), """
                import namespace fs from std.fs;
                pub susp fnc main() -> int {
                  val opened = fs.open_text_tail("%s", 2);
                  if opened.is_err() do return 2; fi
                  val tail = (take! opened).unwrap();
                  tail.release_initial();
                  stdio.out.write_line("ready");
                  let int count = 0;
                  loop {
                    val selected = await select<Result<Option<String>, IoError>> fair over
                      when readch tail: val line -> take! line,
                      when readch stdio.in: val line -> take! line
                    end;
                    if selected.is_err() do return 3; fi
                    val next = (take! selected).unwrap();
                    if next.is_none() do break; fi
                    stdio.out.write_line(next.unwrap());
                    set count <- count + 1;
                  }
                  if tail.close().is_err() do return 4; fi
                  return count + 38;
                }
                """.formatted(log));
        Path errors = temp.resolve("stderr");
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("surefire.test.class.path",
                    System.getProperty("java.class.path")), "dev.oreslang.launcher.OresMain", "--platform=server",
                "--allow-read=" + log, source.toString()).redirectError(errors.toFile()).start();
        try {
            var output = child.inputReader(StandardCharsets.UTF_8);
            var input = child.getOutputStream();
            assertEquals("ready", line(child, output, errors));
            Files.writeString(log, "l1\n", java.nio.file.StandardOpenOption.APPEND);
            assertEquals("l1", line(child, output, errors));
            input.write(new byte[]{ (byte) 0xc3 });
            input.flush();
            Files.writeString(log, "l2\n", java.nio.file.StandardOpenOption.APPEND);
            // A partial stdin scalar must not block the carrier or steal the tail's turn.
            assertEquals("l2", line(child, output, errors));
            input.write(new byte[]{ (byte) 0xa9, '\n', '\n' });
            input.flush();
            assertEquals("é", line(child, output, errors));
            assertEquals("", line(child, output, errors));
            input.close();
            assertTrue(child.waitFor(10, TimeUnit.SECONDS));
            assertEquals(42, child.exitValue(), Files.readString(errors));
            assertNull(output.readLine());
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
    }

    private static String line(Process child, java.io.BufferedReader input, Path errors) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (!input.ready() && child.isAlive() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(input.ready(), Files.readString(errors));
        return input.readLine();
    }

    @Test void streamLeaseAndLosingArmCannotStealBytes() {
        Object owner = new Object();
        SourceStdin input = new SourceStdin();
        input.bind(new ByteArrayInputStream("one\ntwo\n".getBytes(StandardCharsets.UTF_8)));
        input.beginStream(owner);
        assertThrows(IllegalStateException.class, () -> input.beginRead(new Object()));
        var cancelled = input.beginRead(owner);
        assertEquals("one", cancelled.poll().text());
        assertThrows(IllegalStateException.class, () -> input.beginRead(owner));
        assertThrows(IllegalStateException.class, () -> input.endStream(owner));
        cancelled.close();
        assertThrows(IllegalStateException.class, cancelled::commit);
        var read = input.beginRead(owner);
        assertEquals("one", read.poll().text());
        assertEquals("one", read.commit().text());
        input.endStream(owner);
        var other = input.beginRead(new Object());
        assertEquals("two", other.poll().text());
        other.commit();
    }

    @Test void retrySignalsRunOnTheExistingCarrierAndAreBounded() throws Exception {
        var pool = new LocalityCarrierPool(1, 8, Thread.ofPlatform().factory());
        try {
            pool.prestartAll();
            var started = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            pool.execute(() -> {
                started.countDown();
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            var ready = pool.nextInputTick();
            assertSame(ready, pool.nextInputTick());
            assertFalse(ready.cancel(false));
            release.countDown();
            assertNull(ready.get(5, TimeUnit.SECONDS));
            assertEquals(1, pool.liveCarriers());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
