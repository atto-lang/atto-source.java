package dev.oreslang.runtime.persistence;

import dev.oreslang.compiler.EventSourcedActorSourceV1;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.util.LibraryLoaderUtil;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Kills the process that owns a durable actor and starts another one.
 * Covers a process crash, not power loss: SIGKILL keeps the kernel's cache.
 */
@DisabledOnOs(OS.WINDOWS)
@Timeout(180)
final class DurableActorCrashTest {
    @TempDir static Path guests;
    @TempDir Path folder;
    private final List<Owner> owners = new ArrayList<>();

    @BeforeAll
    static void compileGuests() throws Exception {
        String source = new String(DurableActorCrashTest.class
            .getResourceAsStream("/durable-actor/bank_account.atto").readAllBytes(), StandardCharsets.UTF_8);
        EventSourcedActorSourceV1.compile(source, guests);
        // Every owner loads this copy. By default the driver unpacks a new one at
        // each start, and macOS can take 15 seconds to check a new library.
        try (var library = DurableActorCrashTest.class.getResourceAsStream(
                LibraryLoaderUtil.getNativeLibResourcePath() + "/" + LibraryLoaderUtil.getNativeLibName())) {
            Files.copy(library, guests.resolve(LibraryLoaderUtil.getNativeLibName()));
        }
    }

    @AfterEach
    void stopOwners() throws Exception {
        for (Owner owner : owners) owner.process.destroyForcibly().waitFor(15, TimeUnit.SECONDS);
    }

    private final class Owner {
        final Process process;
        private final Writer input;
        private final Path errors;
        private final LinkedBlockingQueue<String> output = new LinkedBlockingQueue<>();

        Owner(long epoch) throws IOException {
            String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
            errors = folder.resolve("owner-" + epoch + ".err");
            process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC",
                "-Dorg.sqlite.lib.path=" + guests, "-Dorg.sqlite.lib.name=" + LibraryLoaderUtil.getNativeLibName(),
                "-cp", classpath,
                DurableBankOwnerMain.class.getName(), database().toString(), Long.toString(epoch), guests.toString())
                .redirectError(errors.toFile()).start();
            owners.add(this);
            input = process.outputWriter(StandardCharsets.UTF_8);
            Thread reader = new Thread(() -> {
                try (BufferedReader lines = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    for (String line; (line = lines.readLine()) != null;) output.add(line);
                } catch (IOException closed) { /* the process was killed */ }
                output.add("EXITED");
            });
            reader.setDaemon(true);
            reader.start();
        }

        Owner send(String line) throws IOException {
            input.write(line + "\n");
            input.flush();
            return this;
        }

        void says(String expected) throws Exception {
            String line = output.poll(60, TimeUnit.SECONDS);
            if (!expected.equals(line)) fail("expected <" + expected + "> but the owner said <" + line + ">\n"
                + Files.readString(errors));
        }

        /** Returns everything the owner said that the test had not read yet. */
        List<String> kill() throws Exception {
            process.destroyForcibly();
            assertTrue(process.waitFor(15, TimeUnit.SECONDS));
            assertEquals(128 + 9, process.exitValue(), "the owner must die from SIGKILL");
            List<String> unread = new ArrayList<>();
            for (String line; !(line = output.poll(15, TimeUnit.SECONDS)).equals("EXITED");) unread.add(line);
            return unread;
        }
    }

    private Path database() { return folder.toAbsolutePath().resolve("bank.sqlite"); }

    private List<Long> journal(long epoch) throws Exception {
        try (SqliteCommandPersistence store = new SqliteCommandPersistence(database(), "tenant-a")) {
            return store.loadFenced(new SqliteCommandPersistence.Identity("tenant-a", "account-42", "BankAccount.account"), epoch)
                .events().stream().map(event -> {
                    ByteBuffer payload = ByteBuffer.wrap(event.payload());
                    return switch (payload.getInt()) { // The position of the case in AccountEvent.
                        case 2 -> payload.getLong();
                        case 3 -> -payload.getLong();
                        default -> 0L;
                    };
                }).toList();
        }
    }

    private Owner fundedOwner() throws Exception {
        Owner owner = new Owner(1);
        owner.says("READY version=0 balance=0");
        owner.send("apply deposit-1 100").says("REPLY deposit-1 version=1 balance=100 duplicate=false");
        return owner;
    }

    @Test
    void retryAfterCrashBetweenCommitAndReplyReturnsTheOriginalReceipt() throws Exception {
        Owner first = fundedOwner();
        first.send("hold-after withdraw-1 -70").says("HOLDING after-commit");
        assertEquals(List.of(), first.kill(), "the caller must not have had a reply");

        Owner second = new Owner(2);
        second.says("READY version=2 balance=30");
        // Deciding again would refuse this: 30 is less than 70.
        second.send("apply withdraw-1 -70").says("REPLY withdraw-1 version=2 balance=30 duplicate=true");
        second.send("apply withdraw-2 -70").says("REFUSED withdraw-2 insufficient funds");
        second.kill();
        assertEquals(List.of(100L, -70L), journal(2));
    }

    @Test
    void retryAfterCrashBeforeCommitAppliesTheCommandOnce() throws Exception {
        Owner first = fundedOwner();
        first.send("hold-before withdraw-1 -70").says("HOLDING before-append");
        assertEquals(List.of(), first.kill());

        Owner second = new Owner(2);
        second.says("READY version=1 balance=100");
        second.send("apply withdraw-1 -70").says("REPLY withdraw-1 version=2 balance=30 duplicate=false");
        second.kill();
        assertEquals(List.of(100L, -70L), journal(2));
    }

    @Test
    void bothEventsOfACommandSurviveACrashOrNeitherDoes() throws Exception {
        Owner first = fundedOwner();
        first.send("hold-before close-1 0").says("HOLDING before-append");
        assertEquals(List.of(), first.kill());

        Owner second = new Owner(2);
        second.says("READY version=1 balance=100");
        second.send("hold-after close-1 0").says("HOLDING after-commit");
        assertEquals(List.of(), second.kill());

        Owner third = new Owner(3);
        third.says("READY version=3 balance=0");
        third.send("apply close-1 0").says("REPLY close-1 version=3 balance=0 duplicate=true");
        third.send("apply deposit-2 5").says("REFUSED deposit-2 the account is closed");
        third.kill();
        assertEquals(List.of(100L, -100L, 0L), journal(3));
    }

    @Test
    void anOldOwnerThatWakesUpCannotWrite() throws Exception {
        Owner old = fundedOwner();
        old.send("hold-before withdraw-old -70").says("HOLDING before-append");

        Owner current = new Owner(2);
        current.says("READY version=1 balance=100");
        old.send("resume").says("OUTCOME_UNKNOWN withdraw-old STALE_EPOCH");
        current.send("apply withdraw-new -60").says("REPLY withdraw-new version=2 balance=40 duplicate=false");
        old.send("apply deposit-1 100").says("UNAVAILABLE deposit-1 CLOSED");
        old.kill();
        current.kill();
        assertEquals(List.of(100L, -60L), journal(2));
    }

    @Test
    void anOperationIdCannotBeReusedForAnotherRequest() throws Exception {
        Owner owner = fundedOwner();
        owner.send("apply deposit-1 500").says("CONFLICT deposit-1 OP_ID_CONFLICT");
        owner.send("apply deposit-1 100").says("REPLY deposit-1 version=1 balance=100 duplicate=true");
        owner.kill();
        assertEquals(List.of(100L), journal(1));
    }

    @Test
    void killsAtRandomMomentsNeverLoseOrRepeatACommand() throws Exception {
        long seed = Long.getLong("durable.crash.seed", System.nanoTime());
        int kills = Integer.getInteger("durable.crash.kills", 3);
        Random random = new Random(seed);
        List<Integer> committed = new ArrayList<>();
        int committedWithoutReply = 0;
        Owner owner = new Owner(1);
        owner.says("READY version=0 balance=0");
        for (int kill = 1; kill <= kills; kill++) {
            Process victim = owner.process;
            CompletableFuture<Void> killer = CompletableFuture.runAsync(victim::destroyForcibly,
                CompletableFuture.delayedExecutor(200_000 + random.nextInt(800_000), TimeUnit.MICROSECONDS));
            while (true) { // Send commands one at a time until the owner dies.
                int change = change(committed);
                try { owner.send(command(committed)); }
                catch (IOException dead) { break; }
                String line = owner.output.poll(60, TimeUnit.SECONDS);
                if ("EXITED".equals(line)) break;
                String expected = reply(committed, change, false);
                assertEquals(expected, line);
                committed.add(change);
            }
            killer.get(15, TimeUnit.SECONDS);
            assertTrue(victim.waitFor(15, TimeUnit.SECONDS));
            assertEquals(128 + 9, victim.exitValue(), "the owner must die from SIGKILL");

            // The last command had no reply. It is stored completely or not at all.
            int change = change(committed);
            String retry = command(committed);
            String expectedReply = reply(committed, change, true);
            owner = new Owner(kill + 1);
            String ready = owner.output.poll(60, TimeUnit.SECONDS);
            int replied = committed.size();
            committed.add(change);
            boolean stored = ("READY version=" + (replied + 1) + " balance=" + sum(committed)).equals(ready);
            if (stored) committedWithoutReply++;
            else assertEquals("READY version=" + replied + " balance=" + (sum(committed) - change), ready);
            owner.send(retry).says(stored ? expectedReply : expectedReply.replace("duplicate=true", "duplicate=false"));
        }
        owner.kill();
        assertEquals(committed.stream().map(Integer::longValue).toList(), journal(kills + 1));
        assertTrue(committed.size() > kills, "the owner must commit commands between kills");
        System.out.println("durable crash seed=" + seed + " kills=" + kills + " commands=" + committed.size()
            + " committed-without-reply=" + committedWithoutReply);
    }

    private static int sum(List<Integer> changes) { return changes.stream().mapToInt(Integer::intValue).sum(); }
    private static int change(List<Integer> committed) { return 1 + committed.size() % 7; }
    private static String command(List<Integer> committed) {
        return "apply op-" + (committed.size() + 1) + " " + change(committed);
    }
    private static String reply(List<Integer> committed, int change, boolean duplicate) {
        int version = committed.size() + 1;
        return "REPLY op-" + version + " version=" + version + " balance=" + (sum(committed) + change) + " duplicate=" + duplicate;
    }
}
