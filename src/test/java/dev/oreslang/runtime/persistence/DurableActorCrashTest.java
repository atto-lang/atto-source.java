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
        EventSourcedActorSourceV1.compile(EventSourcedTestKit.resource("bank_account.atto"), guests);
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

        Owner() throws IOException {
            String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
            errors = folder.resolve("owner-" + owners.size() + ".err");
            process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC",
                "-Dorg.sqlite.lib.path=" + guests, "-Dorg.sqlite.lib.name=" + LibraryLoaderUtil.getNativeLibName(),
                "-cp", classpath,
                DurableBankOwnerMain.class.getName(), database().toString(), guests.toString())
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

    /** The change of each event. This takes the account, so the owner must have stopped. */
    private List<Long> journal() {
        try (EventSourcedJournalV2 store = new EventSourcedJournalV2(database(), "tenant-a")) {
            byte[] stream = store.stream("demo.bank", "BankAccount.account", "account-42");
            List<Long> changes = new ArrayList<>();
            for (long at = 0, epoch = store.take(stream).epoch(), head = 1; at < head;) {
                EventSourcedJournalV2.Page page = store.read(stream, epoch, at);
                for (EventSourcedJournalV2.Event event : page.events()) switch (event.kind()) { // The position in AccountEvent.
                    case 0 -> {} // The event type.
                    case 2 -> changes.add(ByteBuffer.wrap(event.payload()).getLong());
                    case 3 -> changes.add(-ByteBuffer.wrap(event.payload()).getLong());
                    default -> changes.add(0L);
                }
                at += page.events().size();
                head = page.head();
            }
            return changes;
        }
    }

    private Owner fundedOwner() throws Exception {
        Owner owner = new Owner();
        owner.says("READY version=0 balance=0");
        owner.send("apply deposit-1 100").says("REPLY deposit-1 version=2 balance=100");
        return owner;
    }

    @Test
    void retryAfterCrashBetweenCommitAndReplyReturnsTheOriginalReceipt() throws Exception {
        Owner first = fundedOwner();
        first.send("hold-after withdraw-1 -70").says("HOLDING after-commit");
        assertEquals(List.of(), first.kill(), "the caller must not have had a reply");

        Owner second = new Owner();
        second.says("READY version=3 balance=30");
        // Deciding again would refuse this: 30 is less than 70.
        second.send("apply withdraw-1 -70").says("DUPLICATE withdraw-1 version=3");
        second.send("apply withdraw-2 -70").says("REFUSED withdraw-2 insufficient funds");
        second.kill();
        assertEquals(List.of(100L, -70L), journal());
    }

    @Test
    void retryAfterCrashBeforeCommitAppliesTheCommandOnce() throws Exception {
        Owner first = fundedOwner();
        first.send("hold-before withdraw-1 -70").says("HOLDING before-append");
        assertEquals(List.of(), first.kill());

        Owner second = new Owner();
        second.says("READY version=2 balance=100");
        second.send("apply withdraw-1 -70").says("REPLY withdraw-1 version=3 balance=30");
        second.kill();
        assertEquals(List.of(100L, -70L), journal());
    }

    @Test
    void bothEventsOfACommandSurviveACrashOrNeitherDoes() throws Exception {
        Owner first = fundedOwner();
        first.send("hold-before close-1 0").says("HOLDING before-append");
        assertEquals(List.of(), first.kill());

        Owner second = new Owner();
        second.says("READY version=2 balance=100");
        second.send("hold-after close-1 0").says("HOLDING after-commit");
        assertEquals(List.of(), second.kill());

        Owner third = new Owner();
        third.says("READY version=4 balance=0");
        third.send("apply close-1 0").says("DUPLICATE close-1 version=4");
        third.send("apply deposit-2 5").says("REFUSED deposit-2 the account is closed");
        third.kill();
        assertEquals(List.of(100L, -100L, 0L), journal());
    }

    @Test
    void anOldOwnerThatWakesUpCannotWrite() throws Exception {
        Owner old = fundedOwner();
        old.send("hold-before withdraw-old -70").says("HOLDING before-append");

        Owner current = new Owner();
        current.says("READY version=2 balance=100");
        old.send("resume").says("STALE withdraw-old STALE_EPOCH");
        current.send("apply withdraw-new -60").says("REPLY withdraw-new version=3 balance=40");
        old.send("apply deposit-1 100").says("UNAVAILABLE deposit-1 CLOSED");
        old.kill();
        current.kill();
        assertEquals(List.of(100L, -60L), journal());
    }

    @Test
    void anOperationIdCannotBeReusedForAnotherRequest() throws Exception {
        Owner owner = fundedOwner();
        owner.send("apply deposit-1 500").says("CONFLICT deposit-1 OPERATION_CONFLICT");
        owner.send("apply deposit-1 100").says("DUPLICATE deposit-1 version=2");
        owner.kill();
        assertEquals(List.of(100L), journal());
    }

    @Test
    void killsAtRandomMomentsNeverLoseOrRepeatACommand() throws Exception {
        long seed = Long.getLong("durable.crash.seed", System.nanoTime());
        int kills = Integer.getInteger("durable.crash.kills", 3);
        Random random = new Random(seed);
        List<Integer> committed = new ArrayList<>();
        int committedWithoutReply = 0;
        Owner owner = new Owner();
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
                String expected = reply(committed, change);
                assertEquals(expected, line);
                committed.add(change);
            }
            killer.get(15, TimeUnit.SECONDS);
            assertTrue(victim.waitFor(15, TimeUnit.SECONDS));
            assertEquals(128 + 9, victim.exitValue(), "the owner must die from SIGKILL");

            // The last command had no reply. It is stored completely or not at all.
            int change = change(committed);
            String retry = command(committed);
            String expectedReply = reply(committed, change);
            owner = new Owner();
            String ready = owner.output.poll(60, TimeUnit.SECONDS);
            int replied = committed.size();
            committed.add(change);
            boolean stored = ready(replied + 1, sum(committed)).equals(ready);
            if (stored) committedWithoutReply++;
            else assertEquals(ready(replied, sum(committed) - change), ready);
            owner.send(retry).says(stored ? "DUPLICATE op-" + committed.size() + " version=" + (committed.size() + 1) : expectedReply);
        }
        owner.kill();
        assertEquals(committed.stream().map(Integer::longValue).toList(), journal());
        assertTrue(committed.size() > kills, "the owner must commit commands between kills");
        System.out.println("durable crash seed=" + seed + " kills=" + kills + " commands=" + committed.size()
            + " committed-without-reply=" + committedWithoutReply);
    }

    private static int sum(List<Integer> changes) { return changes.stream().mapToInt(Integer::intValue).sum(); }
    private static int change(List<Integer> committed) { return 1 + committed.size() % 7; }
    private static String command(List<Integer> committed) {
        return "apply op-" + (committed.size() + 1) + " " + change(committed);
    }
    /** The event type takes the first version, so the version is one more than the number of commands. */
    private static String reply(List<Integer> committed, int change) {
        int number = committed.size() + 1;
        return "REPLY op-" + number + " version=" + (number + 1) + " balance=" + (sum(committed) + change);
    }
    private static String ready(int commands, int balance) {
        return "READY version=" + (commands == 0 ? 0 : commands + 1) + " balance=" + balance;
    }
}
