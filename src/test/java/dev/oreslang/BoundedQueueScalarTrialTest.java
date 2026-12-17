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
            fnc bad(): void { val BoundedQueue<List<int>> q = BoundedQueue.new<List<int>>(1); return; }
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
            fnc bad(): void { val BoundedQueue<List<int>> q = BoundedQueue.new<List<int>>(1); return; }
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

    @Test void actualGuestBooleanAndStringQueues() throws Exception {
        assertEquals("false|true|#full|two|one|#closed_drained",
            SelectNestedReturnContractTest.run("""
                pub fnc main(): void {
                  val BoundedQueue<bool> b = BoundedQueue.new<bool>(1);
                  val QueueTicket bt = b.new_ticket();
                  val QueuePush<bool> bp = b.try_push(false, bt);
                  val QueuePop<bool> br = b.try_pop();
                  stdio.stdout.write(br.take_value().unwrap());
                  stdio.stdout.write("|");
                  val QueueTicket bt2 = b.new_ticket();
                  val QueuePush<bool> bp2 = b.try_push(true, bt2);
                  val QueuePop<bool> br2 = b.try_pop();
                  stdio.stdout.write(br2.take_value().unwrap());
                  stdio.stdout.write("|");
                  val BoundedQueue<string> q = BoundedQueue.new<string>(1);
                  val QueueTicket a = q.new_ticket();
                  val QueuePush<string> first = q.try_push("one", a);
                  val QueueTicket c = q.new_ticket();
                  val QueuePush<string> full = q.try_push("two", c);
                  stdio.stdout.write(full.status);
                  stdio.stdout.write("|");
                  stdio.stdout.write(full.take_value().unwrap());
                  stdio.stdout.write("|");
                  q.close();
                  val QueuePop<string> item = q.try_pop();
                  stdio.stdout.write(item.take_value().unwrap());
                  stdio.stdout.write("|");
                  val QueuePop<string> terminal = q.try_pop();
                  stdio.stdout.write(terminal.status);
                  return;
                }
                """));
    }

    @Test void rejectsMixedScalarPayloadAndQueueIdentity() {
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
            fnc bad(): void { val BoundedQueue<bool> q = BoundedQueue.new<bool>(1);
              val QueueTicket t = q.new_ticket(); q.try_push(1,t); return; }
            """));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
            fnc bad(): void { val BoundedQueue<int> q = BoundedQueue.new<string>(1); return; }
            """));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
            fnc bad(): void { val BoundedQueue<float> q = BoundedQueue.new<float>(1); return; }
            """));
    }

    @Test void actualGuestFifoWrapAndClosedDrain() throws Exception {
        assertEquals("#full|third|first|#admitted|second|third|#closed_drained",
            SelectNestedReturnContractTest.run("""
                pub fnc main(): void {
                  val BoundedQueue<string> q = BoundedQueue.new<string>(2);
                  val QueueTicket a = q.new_ticket();
                  val QueuePush<string> first = q.try_push("first", a);
                  val QueueTicket b = q.new_ticket();
                  val QueuePush<string> second = q.try_push("second", b);
                  val QueueTicket c = q.new_ticket();
                  val QueuePush<string> full = q.try_push("third", c);
                  stdio.stdout.write(full.status);
                  stdio.stdout.write("|");
                  stdio.stdout.write(full.take_value().unwrap());
                  stdio.stdout.write("|");
                  val QueuePop<string> one = q.try_pop();
                  stdio.stdout.write(one.take_value().unwrap());
                  stdio.stdout.write("|");
                  val QueueTicket d = q.new_ticket();
                  val QueuePush<string> again = q.try_push("third", d);
                  stdio.stdout.write(again.status);
                  stdio.stdout.write("|");
                  q.close();
                  val QueuePop<string> two = q.try_pop();
                  stdio.stdout.write(two.take_value().unwrap());
                  stdio.stdout.write("|");
                  val QueuePop<string> three = q.try_pop();
                  stdio.stdout.write(three.take_value().unwrap());
                  stdio.stdout.write("|");
                  val QueuePop<string> terminal = q.try_pop();
                  stdio.stdout.write(terminal.status);
                  return;
                }
                """));
    }
}
