package dev.oreslang;
import static org.junit.jupiter.api.Assertions.*;
import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
final class BoundedQueueScalarTrialTest {
    @Test void actualGuestFullCancelCloseAndDrain() throws Exception {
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
}
