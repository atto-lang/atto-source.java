package dev.oreslang.runtime;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

// Real host runtime actors, not a compiled Atto guest or a guest supervisor.
// The local test controller binds each claim to the precise retained handle.
// A successful runtime-managed retirement claim is required before replacing.
final class ActorPopulationReplacementTest {
    @Test
    void fourWavesOfSixtyFourActorsRequireExactRetirementBeforeReplacement() throws Exception {
        try (ActorRuntime runtime = new ActorRuntime()) {
            final int capacity = 64;
            final int waves = 4;
            final int baseline = runtime.actorCount();
            var previous = new ArrayList<ActorRuntime.ActorAddress>();
            var seen = new HashSet<ActorRuntime.ActorAddress>();
            int claims = 0;
            for (int wave = 0; wave < waves; wave++) {
                var refs = new ArrayList<ActorRuntime.ActorRef<Integer>>();
                var replies = new ArrayList<CompletableFuture<Integer>>();
                for (int slot = 0; slot < capacity; slot++) {
                    var reply = new CompletableFuture<Integer>();
                    replies.add(reply);
                    var ref = runtime.<Integer>spawn(() -> (message, context) -> reply.complete(message));
                    refs.add(ref);
                    ref.getReady().get(5, TimeUnit.SECONDS);
                    assertTrue(seen.add(ref.address()), "physical handle identity reused");
                    assertFalse(ref.tryClaimCleanRetirement(ref.address()), "early claim");
                    if (wave > 0) {
                        assertFalse(ref.tryClaimCleanRetirement(previous.get(slot)), "stale address");
                    }
                }
                assertEquals(baseline + capacity, runtime.actorCount(), "all 64 actually live");
                for (int slot = 0; slot < capacity; slot++) {
                    refs.get(slot).send(wave * capacity + slot);
                }
                for (int slot = 0; slot < capacity; slot++) {
                    assertEquals(wave * capacity + slot, replies.get(slot).get(5, TimeUnit.SECONDS).intValue());
                }
                for (var ref : refs) ref.stop();
                var retired = new ArrayList<ActorRuntime.ActorAddress>();
                for (int slot = 0; slot < capacity; slot++) {
                    var ref = refs.get(slot);
                    assertTrue(ref.awaitTermination(5, TimeUnit.SECONDS));
                    assertFalse(ref.tryClaimCleanRetirement(refs.get((slot + 1) % capacity).address()), "wrong slot");
                    if (wave > 0) assertFalse(ref.tryClaimCleanRetirement(previous.get(slot)), "stale address after barrier");
                    assertTrue(ref.tryClaimCleanRetirement(ref.address()), "missing retirement claim");
                    assertFalse(ref.tryClaimCleanRetirement(ref.address()), "duplicate claim");
                    retired.add(ref.address());
                    claims++;
                }
                assertEquals(baseline, runtime.actorCount(), "actor registry not drained");
                previous = retired;
            }
            assertEquals(256, seen.size());
            assertEquals(256, claims);
        }
    }
}
