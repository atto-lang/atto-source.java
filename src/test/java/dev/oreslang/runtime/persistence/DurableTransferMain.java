package dev.oreslang.runtime.persistence;

import dev.oreslang.compiler.EventSourcedActorSourceV1;
import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.persistence.EventSourcedTransactionV1.Command;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * One process that moves money between two accounts until it is killed, for
 * EventSourcedTransactionV1Test. It prints both balances, and then each transfer.
 *
 * Arguments: database, folder of the compiled actor, number of the first transfer, and
 * "run", or "before" or "after" to die at the first commit.
 */
public final class DurableTransferMain {
    public static void main(String[] args) throws Exception {
        EventSourcedProgramV1 bank = EventSourcedActorSourceV1.load(Path.of(args[1]));
        EventSourcedTypeV1 commands = bank.commandType();
        EventSourcedActorV1.Probe probe = new EventSourcedActorV1.Probe() {
            @Override public void beforeAppend(String operation) { if (args[3].equals("before")) Runtime.getRuntime().halt(9); }
            @Override public void afterCommit(String operation) { if (args[3].equals("after")) Runtime.getRuntime().halt(9); }
        };
        try (EventSourcedJournalV2 journal = new EventSourcedJournalV2(Path.of(args[0]), "tenant-a");
             ActorRuntime runtime = new ActorRuntime();
             EventSourcedActorV1 ada = EventSourcedActorV1.open(runtime, journal, "ada", bank, null, probe);
             EventSourcedActorV1 bob = EventSourcedActorV1.open(runtime, journal, "bob", bank, null, probe)) {
            StringBuilder balances = new StringBuilder("READY");
            for (EventSourcedActorV1 account : List.of(ada, bob))
                balances.append(' ').append(bank.stateType().field(account.ready().toCompletableFuture().get(30, TimeUnit.SECONDS).state(), "balance"));
            System.out.println(balances);
            for (long next = Long.parseLong(args[2]);; next++) {
                var reply = EventSourcedTransactionV1.commit("t-" + next, List.of(
                    new Command(bob, commands.value("Deposit", Map.of("amount", 1L))),
                    new Command(ada, commands.value("Withdraw", Map.of("amount", 1L))))).toCompletableFuture().get(30, TimeUnit.SECONDS);
                System.out.println(reply.status() + " " + next);
            }
        }
    }
}
