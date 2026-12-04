# Actor Supervisor CONTROL v2

Status: runtime contract under review.

This contract defines Oreslang's terminal-failure control plane. It is intentionally
separate from ordinary actor mail and from source continuations.

## Required invariants

1. **No CONTROL starvation by user mail.** A terminal child failure MUST NOT
   require an ordinary mailbox slot. The runtime reserves one child-generation
   slot before child admission and one root-fallback slot before actor admission.
2. **No silent loss.** Once a terminal notice exists it remains queued or
   in-flight until acknowledged, retried, or transferred to the root supervisor.
   Overwrite/drop-on-overflow is forbidden.
3. **Generation fencing.** Reserve/publish/ack/retry are bound to the exact actor
   generation. Stale or duplicate publication fails closed.
4. **Parent-carrier execution only.** A child failure callback executes only on
   the parent's serialized actor execution lease. The failed child's carrier
   MUST NOT directly invoke parent guest code.
5. **Cause isolation.** CONTROL carries immutable runtime-owned metadata only.
   Raw Throwable/exception graphs, mutable guest objects, stack objects, and
   user message strings MUST NOT cross actor isolation through supervision.
6. **Root fallback.** If a parent is stopping, failed, fenced, or fails while a
   child notice is in flight, the notice transfers to the independently
   pre-reserved root slot before the parent can finalize.
7. **Backpressure instead of dead letters.** If undrained root CONTROL consumes
   all reserved generations, new actor admission fails. The runtime MUST NOT
   discard old terminal notices to admit new actors.
8. **Priority with bounded fairness.** CONTROL has priority over continuations
   and user mail. To avoid an infinite failure storm permanently starving a
   healthy actor, after 64 consecutive CONTROL callbacks one runnable ordinary
   turn may execute before CONTROL priority resumes. A suspended source receive
   keeps its state loan and therefore admits its continuation before any
   supervisor callback that would touch actor state.
9. **Single-flight handling.** At most one supervisor CONTROL callback may be in
   flight per parent lane. A retry retains the same immutable notice. Root
   polling returns a settlement lease: dequeue is never acknowledgement.
   Durable handling must explicitly `ack`; transient failure must `retry`.
   Dropping/closing an unsettled root lease retries by default, so host failure
   after dequeue cannot erase a terminal event.
10. **Deterministic observability.** Every notice has a monotonic runtime-local
    sequence and stable failure class. Host-only metrics expose reserved,
    pending, in-flight, published, acknowledged, retried, transferred,
    reservation-rejected, duplicate-publication-rejected, and fairness-yield
    counts.
11. **Graceful termination is not failure.** A child that stops without a
    terminal cause retires both parent and root reservations without publishing
    a failure event.
12. **Default policy is fail-closed escalation.** A parent without an explicit
    child-failure handler fails with a cause-free runtime wrapper. The original
    child exception remains local to trusted host diagnostics.
13. **No per-actor supervisor thread.** CONTROL shares the existing actor carrier
    system and serialized logical lane. Reservation is metadata, not a thread.
14. **Bounded memory.** CONTROL capacity is bounded by runtime actor admission.
    Failure storms cannot grow an unbounded side queue.

## Why this differs from common actor-runtime failure modes

- A full ordinary mailbox cannot hide a child failure behind user traffic.
- Dead-letter/drop behavior is not accepted for terminal supervision.
- System messages are not executed concurrently with actor state.
- Priority traffic cannot grow without a bound and cannot starve ordinary work
  forever.
- Failure metadata does not smuggle mutable exception graphs across actors.
- Parent shutdown cannot erase an already-published child failure.
- A supervisor that stops draining failures eventually applies admission
  backpressure rather than silently degrading observability.

## Cross-backend parity

Java and LLVM implementations MUST preserve the same externally observable
invariants even if their scheduler internals differ. Backend-specific queue,
pthread, JVM, Graal isolate, or native carrier identities are not language-level
actor identity.

The shared conformance suite should eventually include:

- saturated user mailbox + child terminal failure;
- generation replay/duplicate publication;
- parent failure while child notice is in flight;
- root-sink backpressure and recovery;
- 70-child failure storm with the 64:1 priority/fairness boundary;
- structured cancellation classification;
- supervisor callback execution on the parent logical lane;
- source suspension/continuation interaction;
- stable metrics and monotonic notice sequence;
- Java/LLVM parity for the same event trace.

## Local delivery identity versus remote receipt counters

JVM-local CONTROL settlement uses the exact active opaque Delivery object, owning lane and reservation Slot identity, with the immutable notice retained. A reachable stale Java reference cannot alias a newly allocated object; no numeric delivery counter is necessary for local settlement. Removing the redundant signed-long ticket eliminates an otherwise permanent local dequeue failure at counter exhaustion. A retry or transfer invalidates the old object before a fresh delivery can be admitted. This does not widen runtime event sequences, change generation admission, or authorize remote receipt reuse. Authenticated remote profiles still require separately allocated nonwrapping attempt identifiers, immutable origin/recipient binding and authoritative nonexecution or commit evidence. Existing local callback/transfer semantics are not evidence of remote effect fencing.

## Opt-in root host effect reconciliation (proposed)

Observation-only root leases retain their existing close/retry contract. Before invoking a potentially effectful host STOP, RESTART or ESCALATE operation, a trusted caller must register its effect on the exact root lease. Closing an uncertain lease does not retry or release credit; the runtime retains that one lease for host recovery. Ordinary ACK/retry reject until the trusted caller supplies exact-operation applied or fenced-not-applied disposition. Negative reconciliation retires the old lease before a fresh poll; a stale lease cannot settle the replacement. The recovery handle is not evidence by itself. This is a local API foundation only: host callers must establish actual disposition/fencing, and existing parent callbacks, root fallback transfer, remote sessions and crash persistence are not changed. No automatic replay is safe for unknown outcomes.

## Parent STOP versus active CONTROL callback (proposed)

Seal admission at STOP under the parent lifecycle monitor. Transfer queued notices immediately, but leave the exact in-flight callback receipt reserved in the parent until its local turn exits. A normal synchronous callback return remains the local ACK boundary even if STOP raced it. An unacknowledged in-flight notice transfers at endTurn with prior-callback uncertainty metadata preserved across root retries. The root's opt-in effectful API rejects beginEffect until the trusted host explicitly reconciles nonapplication and fences the previous invocation. Observation-only ACK/retry remain compatible; ACK is not proof that a prior external effect committed. Callback exit is not proof of external quiescence, and no remote authentication, asynchronous effect fencing, or crash persistence is implemented here.

## Irreversible strict root observation settlement (proposed)

The root host may opt into strict settlement through pollRootSupervisionControlStrict even when no notice is pending. Selection is irreversible; legacy polling and outbound transfer are then rejected. A legacy in-flight delivery must settle before selection. In strict mode a notice carrying unresolved prior callback uncertainty cannot be acknowledged as an observation or admitted for a new lifecycle effect. Observation retry retains uncertainty. Exact trusted applied evidence settles the original notice; fenced nonapplication retires the current receipt and requeues the notice before another delivery may start. This integrates the strict observation rule of #2590 with #2568's counter-free local receipts, typed root effect and deferred local callback handoff. The prior-callback negative reconciliation API now retires the lease even in compatibility mode. Legacy polling/observation ACK otherwise retain their weaker contract. No remote authority, persistence, or actual external fence issuer is established by this API.
