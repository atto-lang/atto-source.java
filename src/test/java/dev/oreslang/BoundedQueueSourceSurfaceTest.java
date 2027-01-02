package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import org.junit.jupiter.api.Test;

/**
 * Source-surface contract used by rx-oreslang-channels BoundedQueue<T>.
 *
 * <p>This does not duplicate the library implementation. It pins the language
 * features that the userland queue requires: generic Channel<T> fields,
 * Result-returning generic methods, immediate probes, and a suspending
 * priority select that races cancellation against write admission, plus
 * source-visible Channel.close()/is_closed() terminal handling.</p>
 */
final class BoundedQueueSourceSurfaceTest {

    @Test
    void genericTicketedQueueSurfaceTypeChecksAndPassesOwnership() {
        var program = TypeChecker.check(Parser.parse("""
                define class QueueTicket as
                  val Channel<bool> cancelled;
                  val int generation;

                  constructor(int generation) {
                    self.cancelled = Channel.new<bool>(1);
                    self.generation = generation;
                  }

                  pub cancellation_signal(): Channel<bool> {
                    return self.cancelled;
                  }

                  pub restore_cancelled(): void {
                    val TryWriteResult<bool> outcome = try writech self.cancelled, true;
                    match outcome over
                      on Accepted -> { return; }
                      on Full(rejected) -> { return; }
                      on Closed(rejected) -> { return; }
                    end
                    return;
                  }
                end

                define class QueueSlice<T> as
                  val Channel<T> items;
                  let int generation;

                  constructor(int capacity) {
                    self.items = Channel.new<T>(capacity);
                    self.generation = 1;
                  }

                  pub try_push(rebind T value): Result<bool, String> {
                    if self.items.is_closed(); then
                      return Err("closed");
                    fi
                    val TryWriteResult<T> outcome = try writech self.items, take! value;
                    val bool admitted = match<bool> outcome over
                      on Accepted -> true
                      on Full(rejected) -> false
                      on Closed(rejected) -> false
                    end;
                    if admitted; then
                      return Ok(true);
                    fi
                    return Err("full");
                  }

                  // Waiting methods cannot hold a self loan across suspension,
                  // so waiting is done by functions over the channel handle.
                  pub channel(): Channel<T> { return self.items; }

                  pub close(): void {
                    self.generation = self.generation + 1;
                    self.items.close();
                    return;
                  }
                end

                suspends fnc push_blocking(
                    Channel<int> items,
                    Channel<bool> cancellation,
                    int value
                ): Result<bool, String> {
                  try {
                    do select first {
                      when readch cancellation: const ignored {
                        return Err("cancelled");
                      }
                      when writech items, value: {
                        return Ok(true);
                      }
                    }
                  } catch (err) {
                    if items.is_closed(); then
                      return Err("closed");
                    fi
                    throw new Error("queue operation failed");
                  }
                }

                suspends fnc pop_blocking(Channel<int> items): Option<int> {
                  try {
                    return Some(readch items);
                  } catch (err) {
                    if items.is_closed(); then
                      return None;
                    fi
                    throw new Error("queue operation failed");
                  }
                }
                """));

        assertDoesNotThrow(() -> OwnershipChecker.check(program));
    }

    @Test
    void waitingMethodCannotKeepItsReceiverWritableLoanAcrossSuspension() {
        String source = """
                define class QueueSlice as
                  let int pushed;
                  val Channel<int> items;
                  constructor() { self.pushed = 0; self.items = Channel.new<int>(1); }
                  pub suspends push_blocking(int value): bool {
                    self.pushed = self.pushed + 1;
                    do select first {
                      when writech self.items, value: { return true; }
                    }
                  }
                end
                """;
        var error = assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(TypeChecker.check(Parser.parse(source))));
        assertTrue(error.getMessage().contains("E_LOAN_SUSPEND"), error::getMessage);
    }

    @Test
    void actualChannelCloseFailsUncommittedWriteAndPreservesDrain() throws Exception {
        String source = """
                fnc pending_push(Channel<int> channel): Future<String> { return task {
                  try {
                    do select first {
                      when writech channel, 2: {
                        return "written";
                      }
                    }
                  } catch (err) {
                    if channel.is_closed(); then
                      return "closed";
                    fi
                    throw new Error("unexpected write failure");
                  }
                  return "unreachable";
                }; }

                pub async fnc main(): void {
                  val Channel<int> channel = Channel.new<int>(1);
                  writech channel, 1;
                  val Future<String> pending = pending_push(channel);

                  channel.close();

                  stdio.stdout.write(await pending);
                  stdio.stdout.write("|");
                  stdio.stdout.write(readch channel);
                  stdio.stdout.write("|");

                  try {
                    readch channel;
                    stdio.stdout.write("unexpected");
                  } catch (err) {
                    if channel.is_closed(); then
                      stdio.stdout.write("drained");
                    else
                      throw new Error("unexpected read failure");
                    fi
                  }
                  return;
                }
                """;

        assertEquals("closed|1|drained", SelectNestedReturnContractTest.run(source));
    }

    @Test
    void queueAndTicketCapabilitiesCannotCrossActorCallableBoundary() {
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse("""
                define class QueueTicket as
                  val Channel<bool> cancelled = Channel.new<bool>(1);
                end

                pub actor fnc leak_ticket(QueueTicket ticket): void {
                  return;
                }
                """)));

        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse("""
                define class QueueSlice<T> as
                  val Channel<T> items;

                  constructor(int capacity) {
                    self.items = Channel.new<T>(capacity);
                  }
                end

                pub actor fnc leak_queue(QueueSlice<int> queue): void {
                  return;
                }
                """)));
    }
}
