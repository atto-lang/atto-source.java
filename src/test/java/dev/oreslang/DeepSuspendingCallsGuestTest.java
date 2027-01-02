package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.PermissionCheckMode;
import dev.oreslang.runtime.RuntimePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Calls that may suspend hold their frames on the heap, up to the heap-frame quota (atto-spec chapter 25). */
@Timeout(180)
final class DeepSuspendingCallsGuestTest {
    @TempDir Path temp;

    private void check(String program, List<String> output, List<String> reports) throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int status = LinkedProgramRunner.runWithInput(Files.writeString(temp.resolve("main.atto"), program),
                IsolatePolicy.developer(), RuntimePermissions.denyAll(), PermissionCheckMode.RUNTIME,
                ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(new byte[0]), out, err).exitStatus();
        assertEquals(output, out.toString(StandardCharsets.UTF_8).lines().sorted().toList(), err::toString);
        assertEquals(reports, err.toString(StandardCharsets.UTF_8).lines().filter(line -> line.startsWith("actor ")).toList());
        assertEquals(0, status);
    }

    /** Case waiting-deep-calls of actor-heap-v1 in atto-platform-conformance. */
    @Test void anActorWaitsInsideThousandsOfCalls() throws Exception {
        check("""
                susp fnc down(int n): int {
                  if (n eq 0) do await process.sleep_async(5); return 0; fi
                  val int rest = await down(n - 1);
                  return rest + 1;
                }
                define actor Worker receives int as
                  susp receive(ActorMail<int> mail): void {
                    val int odd = await down(mail.value);
                    stdio.println(to_string(mail.value) + " " + to_string(odd));
                    return;
                  }
                end
                pub fnc main(): int {
                  val worker = spawn Worker();
                  worker.send(2500);
                  worker.send(2501);
                  return 0;
                }
                """, List.of("2500 2500", "2501 2501"), List.of());
    }

    /** At every depth a failure of the caller's own next step still reaches its handler. */
    @Test void failuresFindTheirHandlerAtEveryDepth() throws Exception {
        check("""
                fnc pick(int at): int { val Array<int> a = Array.of(1, 2); return a.get(at); }
                susp fnc index(int wait): int { if wait > 0 do await process.sleep_async(1); fi return 9; }
                susp fnc fails(int depth, int wait): int {
                  if depth eq 0 do
                    try { return pick(await index(wait)); } catch (e) { return 1000; }
                  fi
                  return await fails(depth - 1, wait) + 1;
                }
                susp fnc thrown(int depth): int {
                  if depth eq 0 do throw! new Error("bottom"); fi
                  return await thrown(depth - 1) + 1;
                }
                pub susp fnc main(): int {
                  let int sum = 0;
                  for (let int d = 0; d < 40; d++) { set sum <- sum + await fails(d, 0) + await fails(d, 1); }
                  stdio.println(to_string(sum));
                  let int caught = 0;
                  for (let int d = 0; d < 40; d++) {
                    try { await thrown(d * 25); stdio.println("no failure"); } catch (e) { set caught <- caught + 1; }
                  }
                  stdio.println("caught " + to_string(caught));
                  return 0;
                }
                """, List.of("81560", "caught 40"), List.of());
    }

    @Test void aChainWithoutAnEndStopsAtTheQuotaAndEndsOnlyItsReceive() throws Exception {
        String report = "actor Worker restarted after a failure: StackOverflow: logical stack 'source-call-chain' exceeded its quota of "
                + dev.oreslang.runtime.LogicalStackQuota.heapFrames() + " guest frames at depth "
                + dev.oreslang.runtime.LogicalStackQuota.heapFrames();
        check("""
                susp fnc forever(int n): int { return await forever(n + 1) + 1; }
                define serial actor Worker as
                  susp receive(ActorMail<int> mail): void {
                    val int n = mail.value;
                    if n == 1 do stdio.println(to_string(await forever(0))); fi
                    stdio.println("still here " + to_string(n));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  w.send(1); w.send(2);
                  return 0;
                }
                """, List.of("still here 2"), List.of(report));
    }
}
