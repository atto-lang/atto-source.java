#!/usr/bin/env bash
# Isolated class-level test of the historical standalone lease, not ActorRuntime integration.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT
src=src/main/java/dev/oreslang/runtime/HttpTransportLease.java
cd "$root"
test "$(git hash-object "$src")" = f92cbf0d4584d2488983db469542230589f38e4d
cp "$src" "$tmp/HttpTransportLease.java"
cat > "$tmp/ActorRuntime.java" <<'JAVA'
package dev.oreslang.runtime;
// Interface-only host context shim: no actual actor, scheduler or transport.
final class ActorRuntime {
    record ActorId(int id) {}
    static boolean inActorExecution() { return false; }
    static boolean inRootExecution() { return false; }
}
JAVA
cat > "$tmp/LeaseProbe.java" <<'JAVA'
package dev.oreslang.runtime;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
final class LeaseProbe {
    static void check(boolean b, String msg) {
        if (!b) throw new AssertionError(msg);
    }
    static void denied(Runnable action) {
        try { action.run(); }
        catch (IllegalStateException e) {
            check(e.getMessage().contains("cannot upgrade an active I/O lease"), "wrong diagnostic: " + e);
            return;
        }
        throw new AssertionError("expected reentrant rejection");
    }
    public static void main(String[] args) throws Exception {
        var owner = new ActorRuntime.ActorId(1);
        var other = new ActorRuntime.ActorId(2);
        var lease = new HttpTransportLease();
        lease.transferToActor(owner);
        var executor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        });
        try {
            for (Runnable operation : new Runnable[] {
                () -> lease.revokeFromActor(owner),
                lease::close,
                () -> lease.transferToActor(other)
            }) {
                var result = executor.submit(() ->
                    lease.withActorOperation(owner, "nested", () -> {
                        denied(operation);
                        check(lease.actorOwner().orElseThrow().equals(owner), "owner changed");
                        return 7;
                    }));
                try { check(result.get(2, TimeUnit.SECONDS) == 7, "wrong operation result"); }
                catch (TimeoutException e) {
                    System.err.println("REENTRANT_UPGRADE_TIMEOUT");
                    System.exit(42);
                }
            }
            try {
                lease.withActorOperation(other, "wrong-owner", () -> {
                    throw new AssertionError("unauthorized action ran");
                });
                throw new AssertionError("wrong owner accepted");
            } catch (SecurityException expected) { }
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var revokeStarted = new CountDownLatch(1);
            var retired = new AtomicBoolean();
            var io = executor.submit(() -> lease.withActorOperation(owner, "hold", () -> {
                entered.countDown();
                try { check(release.await(5, TimeUnit.SECONDS), "release timeout"); }
                catch (InterruptedException e) { throw new AssertionError(e); }
                return 19;
            }));
            check(entered.await(2, TimeUnit.SECONDS), "I/O did not start");
            var revoke = executor.submit(() -> {
                revokeStarted.countDown();
                lease.revokeFromActor(owner);
                retired.set(true);
            });
            try {
                check(revokeStarted.await(2, TimeUnit.SECONDS), "revoke did not start");
                try {
                    revoke.get(100, TimeUnit.MILLISECONDS);
                    throw new AssertionError("revoked before I/O released");
                } catch (TimeoutException expected) { }
                check(!retired.get(), "retired during I/O");
            } finally { release.countDown(); }
            check(io.get(2, TimeUnit.SECONDS) == 19, "I/O result");
            revoke.get(2, TimeUnit.SECONDS);
            check(retired.get(), "revoke did not complete");
            check(lease.owner().kind() == HttpTransportLease.OwnerKind.RELEASED, "not released");
            try {
                lease.transferToActor(other);
                throw new AssertionError("released lease reused");
            } catch (IllegalStateException expected) { }
            System.out.println("HTTP_LEASE_CLASS_ONLY_PASS reentrant=3 wrong_owner=1 external_revoke=1 reuse=1");
        } finally { executor.shutdownNow(); }
    }
}
JAVA
mkdir "$tmp/classes"
javac --release 17 -Xlint:all -Werror -d "$tmp/classes" "$tmp/"*.java
timeout 20s java -cp "$tmp/classes" dev.oreslang.runtime.LeaseProbe | tee "$tmp/positive"
grep -Fx 'HTTP_LEASE_CLASS_ONLY_PASS reentrant=3 wrong_owner=1 external_revoke=1 reuse=1' "$tmp/positive"
# Remove only the newly introduced lock-upgrade guard; require the specific deadlock witness.
sed -i '/^        rejectReadLockUpgrade();$/d' "$tmp/HttpTransportLease.java"
javac --release 17 -Xlint:all -Werror -d "$tmp/classes" "$tmp/"*.java
set +e
timeout 20s java -cp "$tmp/classes" dev.oreslang.runtime.LeaseProbe > "$tmp/mutant.out" 2> "$tmp/mutant.err"
status=$?
set -e
test "$status" = 42
grep -Fx 'REENTRANT_UPGRADE_TIMEOUT' "$tmp/mutant.err"
echo 'HTTP_LEASE_CLASS_ONLY_MUTATION_PASS'
