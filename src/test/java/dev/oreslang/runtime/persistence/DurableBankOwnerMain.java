package dev.oreslang.runtime.persistence;

import dev.oreslang.compiler.EventSourcedActorSourceV1;
import dev.oreslang.runtime.ActorRuntime;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * One process that owns one durable bank account, for DurableActorCrashTest.
 * The account is declared in bank_account.atto, and EventSourcedActorV1 runs it.
 *
 * Arguments: database, epoch, folder of the compiled actor.
 * Input lines: "apply|hold-before|hold-after OPERATION CHANGE", or "resume". A
 * positive change is a deposit, a negative one a withdrawal, and 0 closes the account.
 */
public final class DurableBankOwnerMain {
    private static final Map<String, String> holds = new ConcurrentHashMap<>();
    private static final LinkedBlockingQueue<String> resume = new LinkedBlockingQueue<>();

    private static synchronized void say(String line) {
        System.out.println(line);
        System.out.flush();
    }

    private static void hold(String when, String operation, String where) {
        if (!when.equals(holds.get(operation))) return;
        say("HOLDING " + where);
        try { resume.take(); }
        catch (InterruptedException error) { throw new IllegalStateException(error); }
    }

    private static final class Holds implements EventSourcedActorV1.Probe {
        @Override public void beforeAppend(String operation) { hold("hold-before", operation, "before-append"); }
        @Override public void afterCommit(String operation) { hold("hold-after", operation, "after-commit"); }
    }

    private static Object command(EventSourcedTypeV1 type, long change) {
        return change == 0 ? type.value("Close", Map.of())
            : type.value(change > 0 ? "Deposit" : "Withdraw", Map.of("amount", Math.abs(change)));
    }

    private static Object balance(EventSourcedProgramV1 bank, EventSourcedActorV1.Reply reply) {
        return bank.stateType().field(reply.state(), "balance");
    }

    public static void main(String[] args) throws Exception {
        EventSourcedProgramV1 bank = EventSourcedActorSourceV1.load(Path.of(args[2]));
        try (SqliteCommandPersistence store = new SqliteCommandPersistence(Path.of(args[0]), "tenant-a");
             ActorRuntime runtime = new ActorRuntime();
             EventSourcedActorV1 account = EventSourcedActorV1.open(runtime, store, "tenant-a", "account-42",
                 Long.parseLong(args[1]), bank, new Holds())) {
            EventSourcedActorV1.Reply start = account.ready().toCompletableFuture().get(30, TimeUnit.SECONDS);
            say((start.status() == EventSourcedActorV1.Status.COMMITTED ? "READY" : "FAILED " + start.detail())
                + " version=" + start.version() + " balance=" + balance(bank, start));
            BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            for (String line; (line = input.readLine()) != null;) {
                if (line.equals("resume")) { resume.add(line); continue; }
                String[] words = line.split(" ");
                holds.put(words[1], words[0]);
                account.submit(words[1], command(bank.commandType(), Long.parseLong(words[2]))).thenAccept(reply -> say(
                    reply.status() == EventSourcedActorV1.Status.COMMITTED
                        ? "REPLY " + words[1] + " version=" + reply.version() + " balance=" + balance(bank, reply)
                            + " duplicate=" + reply.duplicate()
                        : reply.status() + " " + words[1] + " " + reply.detail()));
            }
        }
    }
}
