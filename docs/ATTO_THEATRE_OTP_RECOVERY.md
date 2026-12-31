# Atto Theatre recovery against Erlang/OTP

[Atto Theatre](https://github.com/atto-lang/atto-spec/blob/07386bffd76c5269df3d4625c7d220d88ba158bb/architecture/atto-theater-v1.md)
combines **Director** for lifecycle policy and **Ensemble** for groups, typed
topics, routing and subscriptions. The runtime owns isolation, scheduling,
mailboxes, physical retirement and authenticated CONTROL. A [TenantVM](TENANT_VM_NAMING_V1.md)
owns one tenant incarnation. Multiple communication edges and memberships can
cross a supervision tree without granting a second parent or a right to restart.

This is a Java/GraalVM qualification plan for [#114](https://github.com/atto-lang/atto-source.java/issues/114).
The Java host installs Director policies and bridges the graph. Guest tests execute
Atto actor bodies. Source-declared supervisor trees and continuous pipe lowering
remain separate compiler work under [#459](https://github.com/atto-lang/atto-source.java/issues/459).
No Native Image, zero-GC, hostile-tenant or cross-backend certification follows.

## A recovery that must work

1. A live ingress counter forwards 2 to a worker. A suspended subscriber in
   the payments group is listening on a bounded reliable topic.
2. Upgrade the worker in place from incrementing by the input to incrementing
   by ten times the input. Sending 3 must produce 32. The host publishes the
   actual result and checks what the subscriber receives.
3. Suspend another read, hold a native I/O registration on the subscriber,
   then divide by zero in the upgraded guest. The director acknowledges the
   failure and requests cancellation in reverse order. While that registration
   remains outstanding, the earlier ingress must advance to 3 and the worker
   must have no replacement.
4. Release the registration. The old worker ref must reject sends. The new
   subscriber must have no inherited membership. Join explicitly and publish
   before subscribing. That event must never appear on the fresh subscription.
5. Ingress advances to 4. The new worker must reply 40 and its subscriber
   must receive that result. This distinguishes a restart with the committed
   image and fresh state from an in-place upgrade preserving state or a
   restart using the initial image. Shutdown must drain membership.

[TheatreRecoveryTest](../src/test/java/dev/oreslang/runtime/TheatreRecoveryTest.java)
implements this case. [SupervisorStrategyTest](../src/test/java/dev/oreslang/runtime/SupervisorStrategyTest.java)
separates failure acknowledgment, done callbacks and physical retirement.
It withholds two independent releases, tries a foreign receipt, covers a
temporary child, extends a pending restart with an earlier failure on a
single carrier, and races parent shutdown with a pinned descendant. A
failed cleanup cannot authorize a restart. A sibling that holds a
resource past the retirement limit (5 seconds by default) fails its supervisor.
No replacement starts and the resource stays quarantined. The parent supervisor is
told only once that child lets go, because the failed supervisor cannot finish
retiring before then. A crashed child that never releases its own resources is
still not reported at all, so the limit does not cover it.

## What would establish an advantage

| Area | Executable evidence today | Next comparison and failure condition |
| --- | --- | --- |
| Supervision and fault isolation | [OTP restart strategies and intensity](https://www.erlang.org/doc/system/sup_princ.html), the Erlang probe below, Java strategy tests and CONTROL conservation tests | Saturate DATA, crash a child and stall cleanup. Require one disposition per failure, zero overlap, bounded time to escalate, no stale route and continued sibling service. Check reverse **completion** order separately from the order cancellation was requested. |
| Hot reload | [OTP code replacement](https://www.erlang.org/doc/system/code_loading.html), `HotReloadServingGuestCurrentMainTest` and `HotReloadCurrentMainTransactionTest` | Keep traffic on a working image during a bad startup and a third load with old frames pinned. Measure rejected calls, longest serving gap and retained bytes. Fail on exposure of an unstarted image. |
| Stateful hot upgrade | [OTP release handling](https://www.erlang.org/doc/system/release_handling.html), `SourceActorHotUpgradeGuestTest`, `ActorRouteCoordinatorV1Test` and `DirectorInventoryTest` | Upgrade and roll back a mixed-version graph with a suspended request and a delayed old reply. Compare the acknowledged write history to replay. Reject an incompatible migration before visibility. No duplicate effect or rollback of an acknowledged write. |
| Actor graphs | `SourceActorGraphGuestRoutingTest` and the recovery case above | Drive a bounded diamond with a slow branch and a feedback edge. Count fan-in replies by request ID. Require bounded queues, exactly one terminal outcome per admitted edge, and restart confined to the declared tree. |
| Ensemble | [OTP process groups](https://www.erlang.org/doc/apps/kernel/pg.html) plus explicit sends, `ActorPubSubConcurrencyTest` and `SourceActorPubSubExecutionTest` | Compare equivalent bounded admission and delivery semantics. Fill one recipient and revoke another during fanout. Verify all-or-none reliable admission, FIFO per publisher, stale subscription rejection, byte-credit recovery and p99 slow-consumer impact. OTP group lookup alone provides no such fanout protocol. |
| TenantVMs | `TenantIsolateManagerTest` runs same-named Ensembles in two trusted contexts, retires one on another host thread, refuses untrusted fallback and checks stale handles. `TenantIsolateRetirementRaceTest` checks admission sealing. | Require a validated untrusted guest, CPU and memory limits, targeted termination under load and independent tenant progress. Reuse a tenant name, replay old actor, topic and I/O handles, and require rejection. Measure neighbor tail latency, kill delay and memory returned. A trusted Context cannot qualify this profile. |
| Distributed recovery | [Erlang process signals](https://www.erlang.org/doc/system/ref_man_processes.html), `IpcActorRuntimeIntegrationTest`, forked IPC below and `TheatreActorSettlementTest` with independent local stores | Partition a three-node cluster, lose an ACK after commit, move ownership, then heal and replay the old writer. Disconnection cannot establish death. Require stale-epoch rejection at the effect sink, no dual writer, durable deduplication where promised and an explicit unknown outcome elsewhere. Measure convergence, availability and recovery point. |

## Reproduce locally

Use GraalVM JDK 25, Maven and Erlang/OTP 29. From the repository root run

```sh
mvn -B -ntp -Dores.runtime.carriers=native \
  '-Dtest=ActorCleanRetirementClaimTest,ActorEventBus*Test,ActorGroup*Test,ActorPhysical*Test,ActorRoute*Test,ActorRuntime*Test,ActorSupervisor*Test,ActorTurnWatchdogTest,AsyncNative*Test,HotReload*Test,Supervisor*Test,TenantIsolate*Test,Untrusted*Test,Theatre*Test,DirectorInventoryTest,RootExitSupervisorFaultInjectionTest,SourceActorGraphGuestRoutingTest,SourceActorHotUpgradeGuestTest,ActorPubSub*Test,SourceActorPubSubExecutionTest,IpcActorRuntimeIntegrationTest,TrustedUntrustedNetworkQuotaTest,NativeOtpSupervisorPolicyTest,PipelineStopBangAdmissionTest,ReverseDirectionalPipelineParityTest' test
java -cp target/classes:target/test-classes dev.oreslang.runtime.IpcAuthenticatedSocketTwoProcessSelfTest
mkdir -p target/otp
erlc -Werror -o target/otp src/test/erlang/supervisor_retirement_tests.erl
erl -noshell -pa target/otp -eval 'case eunit:test(supervisor_retirement_tests, [verbose]) of ok -> halt(0); _ -> halt(1) end.'
```

The forked test runs two Java processes on loopback and checks both successful
and stale-generation receipts. A separate multi-host partition test is still
required. The Erlang test traps shutdown in C and checks the old C's liveness
from each new child start callback in the real OTP supervisor. The deliberate
death of B produces an expected supervisor report.

## Compare latency after correctness passes

Run each command in a fresh process at least five times, alternating which
implementation goes first. Use the same host, record versions, core budgets,
power settings, commit, fixture blobs and per-run percentiles. Keep timings
out of pass/fail assertions on shared machines.

```sh
mvn -B -ntp -Dores.runtime.carriers=native -Dtest=TheatreRecoveryTest surefire:test
erl -noshell -pa target/otp -eval 'supervisor_retirement_tests:bench(), halt().'
```

Both programs use three permanent counters under `rest_for_one`, 50 warmup
cycles and 500 measured cycles. Each cycle checks A's continuing state,
fails B, checks A again, verifies old B and C have retired, and checks the
first replies from both fresh counters. The largest permitted failure count
equals the cycle count. A missing reply, wrong value or extra restart fails
the run. Timings are nearest-rank nanoseconds.

| Metric | Start | End |
| --- | --- | --- |
| `healthy` | Send to A before failure | Validated A reply |
| `neighbor` | Send failure trigger to B | Validated next A reply |
| `recovery` | Same trigger | Both replacement replies validated, including the intervening A request |

This is a serial, closed-loop application test. A can respond before B has
actually failed. The pinned correctness case above separately forces service
during recovery. Java uses guest division by zero, host lookup of child refs
and output futures. OTP uses an explicit exit, start notifications and
process messages. Expected OTP crash logging is disabled during measurement.
Results include these differences. They cannot isolate scheduler cost or
predict sustained throughput. For a performance claim, repeat at fixed
offered loads with identical payloads, quotas and durability, account for
missed deadlines and rejected work, and compare recovery tails together
with unaffected traffic, CPU and peak memory. Require a repeatable advantage
on that workload with no correctness failures.

## First local comparison

On an Apple M4 Max with 16 logical CPUs and macOS 26.7.3, five fresh
processes per implementation completed 2,500 measured recoveries each.
The table shows the median of five per-run percentiles in microseconds.
The programs ran sequentially and alternated launch order. Both used
their default scheduler sizing. Power mode and CPU placement were
uncontrolled. These are observations for this workload on one host.

| Interval | Implementation | p50 μs | p95 μs | p99 μs |
| --- | --- | ---: | ---: | ---: |
| healthy | Atto Java | 35.750 | 83.458 | 188.750 |
| healthy | Erlang/OTP | 0.459 | 0.667 | 1.459 |
| neighbor | Atto Java | 55.875 | 109.250 | 173.209 |
| neighbor | Erlang/OTP | 1.708 | 3.458 | 6.709 |
| recovery | Atto Java | 197.041 | 545.250 | 880.542 |
| recovery | Erlang/OTP | 5.542 | 10.792 | 15.125 |

OTP finished the recovery sequence sooner in all five runs. Even the
healthy exchange is slower on the Java path. Profile mailbox admission,
output futures and the Java/guest transition separately before optimizing
Director. Repeat with equivalent failure triggers, notification mechanisms
and CPU budgets before attributing a difference to supervision itself.

The [individual runs](theatre-recovery-samples.txt) used commit
`06ed38b87cbf0644fb84442e1a55395fa43ee1f9`, GraalVM CE 25.3.4.1 with
native carrier threads on the JVM and Erlang/OTP 29.1.2. The embedded
counter comes from `DirectorInventoryTest` and the probe from
`TheatreRecoveryTest`. Loading a native carrier library does not compile
the guest to a native executable.

## I/O on the restart path

A Java Flight Recorder comparison on this host tracked file and socket
events across 50 warmups and 500 measured recoveries per fresh JVM. Three
runs at `b68a464e1aef62464a67f3c230c24c5c0f035e5e` each recorded 68 reads
of `/dev/urandom` on the actor restart path. The stacks passed through
`UUID.randomUUID`, `ActorId.create` and `Supervisor.resumeRestarts`.
Summed event durations were 0.471, 0.469 and 0.402 ms per run. These reads
cannot explain most of the recovery time.

The runtime now initializes an instance of the JDK
[DRBG provider](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/security/DrbgParameters.html)
at startup and uses it for new actor UUIDs. Bootstrap requires that provider.
The change leaves group secrets and capability checks alone. Three equivalent
runs showed zero random-device reads on actor threads. All six recordings
showed 356 class-file reads on runtime threads and zero socket events there.
Class loading still needs separate cold-start measurement. The provider and
its reseed behavior are platform-dependent. This is a JVM observation. Full syscall coverage and Native Image
behavior require separate evidence.

Reproduce in a compiled checkout, keeping the recording separate from the
latency samples. The default event throttle can hide most short reads.

```sh
jfr configure --input default.jfc --output target/recovery.jfc \
  jdk.FileRead#threshold=0ms jdk.FileWrite#threshold=0ms \
  jdk.SocketRead#threshold=0ms jdk.SocketWrite#threshold=0ms \
  jdk.FileRead#throttle=1000000/s jdk.FileWrite#throttle=1000000/s \
  jdk.SocketRead#throttle=1000000/s jdk.SocketWrite#throttle=1000000/s
mvn -B -ntp -Dores.runtime.carriers=native \
  "-DargLine=-XX:StartFlightRecording=filename=$PWD/target/recovery.jfr,settings=$PWD/target/recovery.jfc,dumponexit=true" \
  '-Dtest=TheatreRecoveryTest#repeatedCrashToFirstUsefulReplies' surefire:test
jfr print --events jdk.FileRead,jdk.FileWrite,jdk.SocketRead,jdk.SocketWrite \
  --stack-depth 32 target/recovery.jfr
```

## Follow-up recovery comparison

After moving actor ID initialization to runtime startup, the same five-pair
protocol at `e93e8d868a49bb15f0b9137a7716334becd33b7b` gave the following
medians of per-process percentiles. Recordings were off for these runs.
Raw runs are appended to [the samples](theatre-recovery-samples.txt).

| Interval | Implementation | p50 μs | p95 μs | p99 μs |
| --- | --- | ---: | ---: | ---: |
| healthy | Atto Java | 34.750 | 81.083 | 154.459 |
| healthy | Erlang/OTP | 0.459 | 0.666 | 1.750 |
| neighbor | Atto Java | 54.292 | 103.000 | 215.667 |
| neighbor | Erlang/OTP | 1.708 | 3.834 | 6.792 |
| recovery | Atto Java | 193.750 | 537.791 | 923.750 |
| recovery | Erlang/OTP | 5.542 | 11.333 | 16.667 |

The before and after Java samples overlap. No causal speedup is established.
OTP still has a substantial lead on this workload. For transport pressure,
[the stalled-peer test](https://github.com/atto-lang/atto-source.java/pull/3999)
exercises the separate connection-pool exhaustion problem.

The sustained mailbox comparison measured changes to the Truffle evaluator, so it
lives in [atto-source.graal](https://github.com/atto-lang/atto-source.graal).

## LLVM comparison

[LLVM #2587](https://github.com/atto-lang/atto-source.llvm/pull/2587) ran
compiled native actors using the checked incarnation ID ABI. Its Rust
source actor suite exercised 16 guest programs and 49 negative cases.
The frame quota probe ran compiler-generated actor handlers in a host
driver. At both O0 and O2, 20 trials each observed two panic notices
and a healthy peer returning 42. The macOS driver omitted the guest
main with `llvm-extract` to run the host sequence.

For a direct comparison, feed the same Java test inputs to
`oreslang-llvmc --check` and then to `oreslang-llvmc` without that flag.
The compiler at `ba666f6f65258d6a0544fd82194bb50d0a78af56` rejected
each input in both modes and emitted zero bytes of IR.

| Guest input | First LLVM diagnostic |
| --- | --- |
| `DirectorInventoryTest.counterSource` with multipliers 1 and 10 | Expected an initializer after the integer field |
| `theatre/recovery-subscriber.atto` and `contracts/v1/fixtures/actor-pubsub-v1.atto` | Requires a scalar field |
| `actor-graph/v1/three-stage-explicit-coordinator.ores` | Actor implements requires additional lowering |

These are the first admission failures. Fixing them alone cannot prove
Director, Ensemble or stateful upgrades. The native scheduler's latency from send to
callback excludes the crash, physical retirement, replacement
and guest replies. Keep it out of the recovery comparison until both
backends execute the full trace. For tenant admission, require the same
untrusted guest to pass isolation, termination and neighbor progress
checks. Both backends currently deny that execution profile in the tested
entry points.
