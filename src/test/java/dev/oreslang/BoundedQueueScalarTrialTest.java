package dev.oreslang;
import static org.junit.jupiter.api.Assertions.*;
import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
final class BoundedQueueScalarTrialTest {
    @Test void actualGuestFullCloseAndDrain() throws Exception {
        assertEquals("2|1|#closed_drained", SelectNestedReturnContractTest.run("""
            pub fnc main(): void {
              val BoundedQueue<int> q = BoundedQueue.new<int>(1, 4);
              val QueueTicket a = q.new_ticket();
              val QueuePush<int> first = q.try_push(1, a);
              val QueueTicket b = q.new_ticket();
              val QueuePush<int> full = q.try_push(2, b);
              stdio.stdout.write(full.take_value().unwrap());
              stdio.stdout.write("|");
              q.close();
              val QueuePop<int> item = q.try_pop();
              stdio.stdout.write(item.take_value().unwrap());
              stdio.stdout.write("|");
              val QueuePop<int> end_value = q.try_pop();
              stdio.stdout.write(end_value.status);
              return;
            }
            """));
    }
    @Test void rejectsNonScalarAndAsyncCapabilityTransfer() {
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
            fnc bad(): void { val BoundedQueue<String> q = BoundedQueue.new<String>(1); return; }
            """));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
            pub actor fnc leak(BoundedQueue<int> q): void { return; }
            """));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
            async fnc leak(QueueTicket t): void { return; }
            """));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
            fnc bad(): void { val BoundedQueue<int> q = BoundedQueue.new<int>(1); q.pop_async(); return; }
            """));
    }

    @Test void actualGuestWrongQueueCancelRetryAndStaleTicket() throws Exception {
        assertEquals("#wrong_queue|#admitted|true|#cancelled|#full|20|#ticket_used|#stale_ticket|#closed_drained",
            SelectNestedReturnContractTest.run("""
                pub fnc main(): void {
                  val BoundedQueue<int> left_queue = BoundedQueue.new<int>(1, 4);
                  val BoundedQueue<int> right_queue = BoundedQueue.new<int>(1, 4);
                  val QueueTicket foreign_ticket = right_queue.new_ticket();
                  val QueuePush<int> mismatch = left_queue.try_push(10, foreign_ticket);
                  stdio.stdout.write(mismatch.status);
                  stdio.stdout.write("|");
                  val QueuePush<int> accepted = right_queue.try_push(10, foreign_ticket);
                  stdio.stdout.write(accepted.status);
                  stdio.stdout.write("|");
                  val QueueTicket cancelled_ticket = left_queue.new_ticket();
                  stdio.stdout.write(cancelled_ticket.cancel());
                  stdio.stdout.write("|");
                  val QueuePush<int> cancelled_result = left_queue.try_push(11, cancelled_ticket);
                  stdio.stdout.write(cancelled_result.status);
                  stdio.stdout.write("|");
                  val QueueTicket seed_ticket = left_queue.new_ticket();
                  val QueuePush<int> seed = left_queue.try_push(20, seed_ticket);
                  val QueueTicket full_ticket = left_queue.new_ticket();
                  val QueuePush<int> full_result = left_queue.try_push(21, full_ticket);
                  stdio.stdout.write(full_result.status);
                  stdio.stdout.write("|");
                  val QueuePop<int> popped = left_queue.try_pop();
                  stdio.stdout.write(popped.take_value().unwrap());
                  stdio.stdout.write("|");
                  val QueuePush<int> retry = left_queue.try_push(21, full_ticket);
                  stdio.stdout.write(retry.status);
                  stdio.stdout.write("|");
                  val QueueTicket stale_ticket = left_queue.new_ticket();
                  left_queue.close();
                  val QueuePush<int> stale_result = left_queue.try_push(22, stale_ticket);
                  stdio.stdout.write(stale_result.status);
                  stdio.stdout.write("|");
                  val QueuePop<int> terminal = left_queue.try_pop();
                  stdio.stdout.write(terminal.status);
                  return;
                }
                """));
    }

    private static void reject(String diagnostic, String source) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(error.getMessage().contains(diagnostic), error::getMessage);
    }

    @Test void rejectsUnverifiedCapabilitiesWithSpecificDiagnostics() {
        reject("BOUNDED_QUEUE_SCALAR_TRIAL", """
            fnc bad(): void { val BoundedQueue<String> q = BoundedQueue.new<String>(1); return; }
            """);
        reject("across an actor boundary", """
            pub actor fnc leak(BoundedQueue<int> q): void { return; }
            """);
        reject("concrete owned task-safe data", """
            async fnc leak(QueueTicket t): void { return; }
            """);
        reject("unknown BoundedQueue member", """
            fnc bad(): void { val BoundedQueue<int> q = BoundedQueue.new<int>(1); q.pop_async(); return; }
            """);
    }
}
