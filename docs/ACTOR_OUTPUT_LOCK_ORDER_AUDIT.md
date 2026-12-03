# Actor output lock-order audit — unresolved implementation obligation

Pinned Java candidate da61c48806f652aac287da2f6fe892427523929b; ActorRuntime blob b819f850a8de9995b41a80d1edc379921f8e8364; ChannelRuntime blob 0393508fa173713cd5adfd14b3430e8cf2835400; ActorChargeLedger blob 9b68d8c532fcfd87399ea8027c3039ad17db1292.

## Source observations

- Host send paths (ActorRuntime lines 8481 and 8755) nest runtimeLifecycleLock (R) then cell.lifecycleLock (A). Force-cancellation paths also enter actor queries while holding R (8201, 8246).
- emitCurrentActorOutput (3416 onward) commits a channel write under A. Channel.tryWrite -> SelectRegistration.start -> runCompletions publishes synchronously after COORDINATOR unlock; the global pump can settle other registered selections. The output next callback takes R (2988). Actor finalization also closes the stream while holding A. Thus A -> R is a potential reentrant callback edge even though the channel coordinator itself is released.
- tryNext takes R, and on successful poll closes the envelope, whose release takes A and the synchronized ledger (L) and runtime budget (B). The async path releases R before envelope close. Memory-budget methods inspected at 7968–8036 do not acquire A or R. This is a scoped audit, not a whole-runtime lock graph.
- A potential lock cycle is host send holding R and waiting for A while the actor output publication holds A and waits for R. The existing cancellation arbitration test intentionally observes a callback blocked on R, but does not reproduce a simultaneous host-send wait. No actual JVM deadlock was reproduced this turn.

## Executed abstract check

{"observed":{"states":27,"transitions":30,"terminal":1,"deadlocks":1,"witness":["0:take R","1:take A"]},"target":{"states":62,"transitions":80,"terminal":1,"deadlocks":0,"witness":null}}

Two fixed thread programs, four exclusive non-reentrant abstract locks, all reachable program-counter/ownership states. The observed-order model has a reachable cycle; the candidate reference moves publication outside the A critical section and models subsequent accounting after releasing R. It is a design constraint, NOT a patch or full runtime deadlock proof. The model omits reentrancy, other actor identities, channel/future internals, callback failures, scheduler interactions, and physical shutdown joins.

## Required implementation work before qualification

Split channel commit from completion publication with explicit ownership of committed notifications. Preserve cancellation winner, FIFO output, sequence advancement, output reservation transfer, callback failure semantics and physical teardown receipts. Avoid simply moving tryWrite outside the actor lifecycle lock (would admit stale output), or taking R around emission (would still allow callbacks under runtime locks and leave finalization paths). Audit channel close during actor finalization and poll-driven global pump as well. Add bounded-time real JVM tests using independently admitted actor/host threads and verify no notification executes with the conflicting locks held; keep the existing cancellation and shutdown regressions. Do not interpret a passing reference job as runtime deadlock freedom. No production change in this round; unresolved lock-order obligation must be reviewed before merge of this stack. Hosted prior allocation jobs are NOT_EXECUTED.

## Incremental remediation (output write only)

The candidate introduces a package-private, single-operation DeferredWrite publication owner. Channel commitment runs under the coordinator and the actor's existing authority lock; successful/failed immediate-write outcomes are captured from the commit rather than inferred from notification delivery. The actor advances its sequence and transfers envelope ownership before closing the publication receipt outside its lifecycle monitor. Try-with-resources preserves the primary failure and drains the batch once. The existing ordinary channel operations remain on the original synchronous publication path. New channel regression covers deferred rendezvous, cancellation before/after commitment, full and closed admission, monitor ownership and idempotent publication. This code is NOT_EXECUTED until a real JVM build runs. Actor finalization close, poll-driven callbacks, and other global coordinator call sites still require remediation; no whole-runtime deadlock-freedom claim. The abstract target witness remains a design check, not a production pass.

## Incremental remediation (output poll)

Generalized the thread-confined write receipt to DeferredCommit, carrying the committed SelectResult for both single and rendezvous selection paths. The nonblocking output poll now commits under runtimeLifecycleLock, then releases the monitor before envelope refund and notification publication; the shutdown decision is still atomic with the read commitment. Added two deferred-read JUnit tests (rendezvous/cancellation and FIFO/close failure), alongside the existing write tests. The asynchronous path already separates the observation monitor from envelope refund. Runtime close may race a committed-but-not-yet-refunded output; physical notification/reclamation joining remains an explicit outstanding obligation. FinalizeStopLocked has many callers and publishes terminal futures and other callbacks under the actor monitor; do not simply defer the channel close without preserving physical retirement and terminal notification receipts. New runtime/JUnit code NOT_EXECUTED. No whole-runtime lock-order or deadlock proof claimed.
