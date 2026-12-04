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

## Counter-free local settlement and strict typed recovery (proposed)

A JVM-local delivery is the exact active Delivery object in its owning lane and reservation Slot, bound to the immutable notice. A retained stale reference cannot alias a new object. Removing the redundant numeric delivery ticket eliminates its exhaustion failure without removing generation or runtime-global event sequence checks. Receipt construction still precedes dequeue. This does not define a remote identifier or authorize unbounded external retention of receipts.

For this draft, strict root polling is an irreversible opt-in. A new STOP, RESTART or ESCALATE requires explicit invocation admission. Observation retry changes delivery identity but retains the original typed invocation identity until trusted applied evidence settles it or fenced nonapplication retires it. Legacy transferred callbacks carry a recovery-only unknown invocation. STOP transfers queued sibling notices immediately; an active local callback retains its receipt until local turn exit. Normal synchronous return settles the local policy disposition; an unresolved callback transfers as unknown. Neither return nor local turn exit establishes asynchronous physical fencing or crash persistence. Ordinary ACK must reject uncertainty in strict mode; legacy observation-only ACK is not effect evidence. Remote profiles remain unqualified.

This reconciles the local counter removal from #2568 with #2590's typed invocation and deferred handoff. The overlapping branches must not be independently merged without semantic reconciliation of their distinct host recovery APIs.

### Typed decision admission (proposed strict root path)

A policy computes a closed RootControlDecision value (ACKNOWLEDGE, STOP, RESTART, ESCALATE). RootControlLease.submitDecision validates the exact current delivery in strict mode. ACKNOWLEDGE settles a clean observation; STOP/RESTART/ESCALATE reserve and return a typed invocation without executing it. The result is materialized before changing the ledger. No decision callback runs under the ledger monitor and no decision may resolve prior uncertainty. A trusted executor must establish an actual applied or fenced-not-applied outcome before settling the invocation. This is not a purity proof for arbitrary host policy code, nor migration of legacy parent callbacks or a compiler-visible ADT. Existing host beginEffect and legacy observation APIs remain distinct compatibility paths.

### Typed local parent policy slice (proposed)

DecisionBehavior opts a trusted host behavior into a context-free policy value hook on the parent carrier. The initial supported parent decisions are ACKNOWLEDGE and ESCALATE; STOP and RESTART are not offered without a qualified executor. ACKNOWLEDGE settles local observation. ESCALATE admits a typed invocation under the lifecycle gate, records the cause-free parent failure, then uses the existing fail-stop executor. If STOP already won the admission gate, no escalation is initiated. Typed uncertainty transfers to root without losing invocation identity; legacy poll/ACK/retry cannot erase it. Strict recovery still requires trusted evidence. Existing Behavior and compiler ActorCodeExecutor callbacks retain their old semantics. No host purity, async physical effect, compiler syntax, durable recovery or remote wire claim.

### Runtime-owned failed-leaf STOP evidence (proposed)

A strict root lease can settle an already-admitted STOP using a retained local ActorRef only after its final retirement latch opens and its runtime-owned leaf cleanup qualification succeeds. The exact runtime, immutable terminal notice object, actor ID, generation, active delivery and original STOP invocation must agree. This confirms an already-achieved terminal state; it does not issue a new STOP or certify which operation caused termination. Guest failure and cleanup failure are tracked separately; cleanup failures, host-fatal notices and actors that ever admitted children are excluded. A completed done Future, actor-map absence or timeout alone is insufficient. The existing host-asserted reconciliation path remains explicitly trusted, not runtime proof. This local leaf-only slice does not establish descendant, external-resource, asynchronous remote or durable fences, and does not enable typed parent STOP or RESTART.

### Structured subtree STOP evidence (proposed)

The subtree evidence ledger reserves one outstanding descendant edge before each child becomes visible, independently of the live child registry. Each node reports its qualified local result only after its own final retirement latch opens; the aggregate becomes qualified only after all registered edges complete successfully. Child removal, parent DONE, and parent local retirement alone do not authorize subtree settlement. A failed descendant qualification is sticky even when the child has long since been removed. Upward propagation releases each node monitor before acquiring the next and is iterative, with no retired child list, callbacks, or new worker. Spawn rollback after edge registration without a retirement receipt conservatively leaves the edge unresolved; counter overflow fails admission rather than wrapping. This is a runtime-owned local structured-tree claim assuming the runtime's existing cleanup contracts, not external fencing, a proof against broken host callbacks, restart authority, or causal proof of a specific STOP command. The exact root delivery/invocation and failed target identity remain mandatory. Leaf-only API stays compatible. Typed parent STOP/RESTART remain disabled.

The standalone JDK 21 checker exhausts all 120 completion orders and 32 qualification masks on a five-node tree, compares each prefix with a descendant-set oracle, rejects duplicate local completion, races 1,000 parent/child completions and exercises a 20,000-edge chain. It is bounded component evidence, not proof of full runtime correspondence. The JUnit report gate separately requires two actual-runtime descendant tests.

### Managed ordinary shared root RESTART (proposed)

After a typed RESTART has been admitted, a host holding the exact failed root ActorRef may initiate a managed ordinary shared replacement only when its qualified subtree retirement has completed. The runtime preserves the original effective policy and admits a stateless replacement factory supplied by the host; this is a new ActorId and strictly newer runtime generation, not proof of identical code or restored virtual identity/group membership. Admission is serialized with strict reconciliation, and the invocation retains one exact replacement reference across observation retry. Once managed admission wins, generic applied and fenced-not-applied assertions are refused. No lifecycle I/O occurs under the lane monitor. Completion requires the exact recorded replacement and its successful runtime-owned initialization milestone, not continuing liveness. A later failure belongs to the new incarnation's own CONTROL slot. The old slot stays reserved until confirmation: capacity exhaustion, exceptions during admission or unsuccessful startup conservatively quarantine the invocation; there is not yet a recovery/fenced rollback protocol for this managed state. Legacy unmanaged trusted-host assertion paths remain compatible. This is not parent strategy migration, durable restart, external fencing or atomic logical identity replacement. Standalone bounded testing races two admissions 2,000 times and checks exact replacement identity and duplicate rejection; runtime correspondence requires the separately gated integration tests.

### Managed RESTART recovery (proposed)

The managed root path checks spare CONTROL capacity under the lane monitor, serialized with ordinary runtime spawn admission by the runtime lifecycle monitor. A full lane defers before any managed executor is admitted. Deferral preserves the old failure notice and exact invocation, blocks generic reconciliation, and permits a later attempt to start once capacity becomes available. A host can abandon a proven deferral through the exact active lease; the old invocation is invalidated and the original notice requeued for a fresh policy decision. At capacity one, the host must reconsider rather than allocate an unbudgeted slot. Exceptions after admission remain uncertain, even if they look like capacity errors. No generic exception is evidence of nonapplication.

An independently identified replacement that failed initialization may be settled as a failed managed restart after its qualified subtree retirement, provided its exact failure notice is still queued without an effect invocation in the root lane. The original slot is released while the replacement's notice remains available for a new decision. This is not proof that startup had no side effects, a rollback of those effects, or permission to replay the original invocation. If the replacement notice has already been consumed or acquired a separate effect after observation reordering, this handoff fails closed. Ambiguous post-admission construction errors, incomplete cleanup, and external effects still require separate recovery protocols. The component checker tests deferral, admission uniqueness and exact replacement identity under 2,000 three-thread races; lane/runtime correspondence remains subject to integration tests.

### Unified bounded lifecycle model and successor-consumption witness

The executable Java 21 model in tools/formal-standalone/supervisor-lifecycle/CheckSupervisorLifecycle.java explores a strict root lane with an original notice, at most one managed replacement, and an optional unrelated reserved actor. It checks capacities 1, 2 and 3, FIFO poll/retry, typed ACK/STOP/ESCALATE/RESTART, trusted unmanaged reconciliation, qualified old retirement, deferral and abandonment, one-shot admission, allocation/recording, readiness or startup failure, qualified failed retirement, and failure handoff. Safety assertions cover capacity, unique queue membership, reservation delta, preservation of uncertain authority and successor notice conservation. Stale authority rejection is abstracted as a no-op, not an executable identity proof. Trusted unmanaged assertions and retirement qualification are assumptions, not proven here.

The baseline graph admits a reachable liveness failure: start replacement, record it, publish its startup failure, retry original observation, poll and acknowledge successor, then poll original. The original invocation cannot complete the failed handoff because the successor reservation is absent. Existing fail-closed behavior prevents unsafe replay but may permanently retain the original slot. A characterization JUnit test records this behavior. The candidate graph prevents polling a successor until its predecessor settles, while allowing the predecessor to bypass the pinned successor; the witness disappears in the explored states and both confirmation paths remain reachable. No production pinning is implemented in this change. A production design must bind the successor before publication (including runtime-close races), conserve queue/capacity accounting, handle multiple independent chains and avoid head-of-line blocking. General liveness, concurrent runtime correspondence, repeated replacement chains, parent transfers, external side effects, readiness-after-failure and durable recovery are not established by this finite model. A deliberately unsafe generic reconciliation mutation is required to be detected.

Local JDK 21 run: baseline 210 state/configuration pairs and 934 transitions; candidate 186 state/configuration pairs and 836 transitions; 7,531 total assertions including mutation detection. These are bounded model results, not runtime coverage. The full runtime characterization test still requires executed JUnit evidence.

### Production managed successor pinning (proposed; supersedes baseline witness)

For an admitted managed ordinary shared root restart, reserve the successor slot with an exact reciprocal predecessor edge under the root lane monitor before publishing the actor into the runtime registry. The executor's original delivery may have been retried, but the predecessor Slot, immutable notice and exact invocation must still match, and the invocation must have an unrecorded admission. At most one successor reservation may ever be created for that invocation, even if the unpublished successor reservation is subsequently retired. Ordinary spawn paths remain unpinned. Root polling finds the first eligible queued notice, skipping pinned successors without changing their order or decrementing their pending count. Poll receipt construction is still before queue mutation, including when removing a non-head or tail slot. Independent managed chains and unrelated notices remain eligible in FIFO order relative to each other. The bounded queue scan is O(capacity) in the worst case, without additional queue allocations.

Successful managed confirmation and failed-startup handoff release the predecessor and unpin its exact successor atomically; the failure handoff additionally requires the reciprocal edge and exact queued successor notice. Unpublished successor rollback or graceful retirement drops only the edge and the successor slot, not the predecessor invocation or its one-shot reservation flag. A child-to-root transfer cannot target a pinned reservation. The pin is installed before the actor becomes visible, not after ready or failure publication. Thus the baseline counterexample is addressed in production lane code, not merely in the candidate model. General liveness still depends on an authoritative settlement path, including construction exceptions or failed physical qualification, and no new capacity or automatic replay authority is created.

Verification: the exact production lane and managed admission sources were compiled on JDK 21 with -Xlint:all -Werror against an isolated identity/notice/attempt stub. The independent list oracle in tools/formal-standalone/pinned-control-lane/CheckPinnedControlLane.java ran 4,000 deterministic seeded scenarios (one to four independent chains), 498,766 assertions, including failed receipt construction, retry, duplicate reservation, stale leases, reference identity, both lane confirmation branches and complete accounting. All four local source Git blob hashes matched committed blobs. The prior bounded model was rerun (7,531 assertions), and new direct JUnit lane and actor-runtime tests are required by the report gate. Stub evidence does not establish ActorRuntime readiness, physical retirement, concurrent spawn/close behavior, external fences, or durable recovery; full runtime JUnit execution remains required.

### Managed RESTART preconstruction failure receipts (proposed)

After managed execution admission, the runtime may record a typed preconstruction rejection (FACTORY_REJECTED, RUNTIME_SEALED or ACTOR_CAPACITY) only at explicit validation or capacity gates before actor-slot reservation, incarnation allocation, ActorCell construction or carrier startup. Factory validation rejection is limited to the SecurityException from the stateless-factory validation boundary; it is not an audit of host reflection/class-initialization side effects. Runtime shutdown and linked-exit sealing are checked under the runtime lifecycle monitor, which also serializes spawn admission. The exact predecessor Slot, notice, invocation and unrecorded admission must match, even if the executor's original observation was retried. A successor reservation, including one subsequently rolled back, permanently precludes a preconstruction receipt. Recording a rejection fences replacement recording and reservation, but does not clear the original CONTROL notice. Host inspection returns the typed reason through the exact active lease; explicit confirmation invalidates the old invocation and reoffers its original notice. Generic reconciliation stays forbidden. A new policy decision, rather than replay of an old executor, is required. A sealed runtime cannot be reopened by this operation.

Exceptions after actor-slot admission remain uncertain. In particular ActorCell construction currently registers an output stream before heap construction completes, so registry removal alone does not prove physical cleanup. No broad exception-to-receipt conversion is permitted, nor does the protocol assert rollback of external host effects. Further work must qualify each construction resource and its cleanup, including partially constructed cells and shutdown races, before such exceptions can become safely recoverable.

The standalone exact-source JDK21 checker exercised all three reasons with 3,000 three-thread races between receipt creation and replacement recording, 42,000 passing assertions, with warnings as errors. The report gate requires two lane and two runtime regressions, including recovery across stale observation, prior successor reservation, captured-factory rejection, and shutdown-seal rejection. Full runtime execution is not established by the component check.
