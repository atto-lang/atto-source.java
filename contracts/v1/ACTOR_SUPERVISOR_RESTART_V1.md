# Actor Supervisor Restart Circuit v1

Status: runtime policy contract under review.

This contract defines the fail-closed restart-admission policy used after a
generation-fenced terminal child CONTROL notice has been accepted. It is
separate from actor creation, timers and guest callback execution.

## Invariants

1. **Generation fencing.** A failure can affect restart state only when its
   child index and actor generation equal the currently live generation.
   Duplicate/stale notices return STALE and consume no restart budget.
2. **No partial group restart admission.** `one_for_all` and `rest_for_one`
   calculate the complete replacement span before consuming budget. If the full
   span does not fit, the decision is ESCALATE and no replacement is admitted.
3. **Budget is charged per replacement generation.** Restarting N selected
   children costs N entries in the intensity window. Large group strategies
   cannot disguise resource amplification as one restart.
4. **Monotonic time only.** Runtime orchestration supplies a monotonic timestamp.
   Clock regression fails closed and consumes no restart budget.
5. **Deterministic window boundary.** Restarts exactly at `now-window` still
   count. Entries expire only after they are strictly older than the cutoff.
6. **Exponential bounded delay.** Repeated unstable generations increase the
   delay exponentially up to the configured cap. Arithmetic must saturate
   instead of overflowing. The circuit itself rejects replacement admission
   until the full admitted delay has elapsed since the restart decision.
   The comparison uses modulo monotonic elapsed time, not a signed absolute
   deadline. All selected children share the episode's minimum delay.
7. **Deterministic dephasing.** A reproducible generation/child/attempt hash may
   add at most 12.5% spread without exceeding the cap. No RNG or ambient entropy
   is required, so traces are replayable while simultaneous supervisors are
   less likely to herd.
8. **Stable-period reset.** A generation that runs for at least the configured
   stable interval resets the next restart attempt to one.
9. **OTP policy semantics.**
   - permanent: restart for normal, shutdown and abnormal child exits;
   - transient: restart abnormal exits only;
   - temporary: never restart.
   Parent/supervisor shutdown must bypass restart admission and tear the tree
   down directly.
10. **OTP strategy spans.**
    - one_for_one: failed child only;
    - one_for_all: every declared child;
    - rest_for_one: failed child and all younger declared children.
    The v1 fixed-roster circuit requires every selected sibling to be live and
    every selected generation to have a representable successor. Inactive or
    exhausted selected members escalate before budget reservation; no implicit
    resurrection or fabricated quiescence is permitted. Dynamic roster and
    per-sibling eligibility policy require a separately specified runtime layer.
11. **Physical quiescence is proven before replacement.** A RESTART decision
    logically fences all selected old generations. The failed child's terminal
    CONTROL receipt is itself the physical-finalization proof for that child.
    Selected live siblings require explicit generation-fenced quiescence
    acknowledgements before replacement admission.
12. **Ordering is enforced, not merely documented.** Selected old siblings must
    quiesce in reverse declaration order. Replacement generations must then be
    admitted in declaration order. Out-of-order orchestration fails closed.
13. **Restart episodes cannot overlap silently.** If a new strategy span
    intersects an already-admitted pending restart episode, the new episode
    escalates instead of overwriting fences, double-charging ambiguously, or
    coalescing without a proof. An admitted replacement remains a member of
    its episode until every selected child has been admitted. Its terminal
    exit during that interval escalates even if the exit policy would otherwise
    decline a restart; no additional restart capacity is charged.
14. **Escalation beats thrash.** Restart-intensity exhaustion or an overlapping
    restart episode escalates to the parent supervisor/root CONTROL plane. The
    runtime must not silently reset counters, evict old budget entries early,
    or continue restarting. Escalation is sticky for this circuit instance:
    reject every later generation admission, including previously pending
    replacements, even if the intensity window expires. Physical quiescence
    acknowledgements remain accepted for cleanup. Recovery requires a fresh
    circuit under authenticated parent/root lifecycle authority; there is no
    local reset method.
15. **Bounded allocation-free history.** Child tables are bounded by the
    declared child count (maximum 4096). Restart timestamps live in a fixed
    primitive ring sized to the configured maximum restart count; a failure
    storm does not allocate boxed timestamp nodes.
16. **Arbitrary monotonic clock origin.** A separate presence bit tracks clock
    initialization; no signed timestamp value (including Long.MIN_VALUE on the
    Java substrate) is reserved as a sentinel.
17. **Deterministic observability.** Every decision has a monotonically
    increasing decision sequence. Host snapshots expose accepted replacement
    restarts, window occupancy, pending/quiesced replacements, escalations,
    overlap escalations, stale terminal notices, stale quiescence receipts,
    no-restart decisions and clock regressions. Long-lived counters saturate
    rather than wrapping negative.

## Orchestration boundary

The circuit does not sleep, create actors, allocate a carrier, invoke guest
code, or own a timer thread. A supervisor implementation must:

1. consume a child terminal CONTROL notice;
2. obtain one restart decision;
3. if RESTART, stop selected old siblings in reverse declaration order;
4. as each sibling physically finalizes, acknowledge its exact old generation
   to the circuit; never block an actor carrier while waiting;
5. await any remaining deterministic delay on the runtime scheduler; the
   minimum elapsed time is measured from the restart decision and enforced
   by the circuit even when the caller attempts early admission;
6. start replacements in declaration order; circuit admission rejects a start
   whose old generation lacks quiescence proof or whose earlier sibling in the
   same episode has not yet been replaced;
7. if ESCALATE, publish/propagate supervisor failure instead of restarting.

## Cross-backend parity

Java, LLVM and later hardware/runtime targets must produce the same decision
trace from the same child table, generations, exit classes and monotonic time
trace. Scheduler implementation details are not part of this contract.

## Candidate staged activation (not yet wired)

`ActorRestartActivation` is a single-episode host ledger for a fixed selected
span. The caller must authenticate all receipts, reserve restart capacity and
prove old-generation quiescence before construction. Replacement generations
stage in ascending relative roster order. Each staged member must separately
report successful initialization for its exact episode, index and generation.
Duplicate, stale and unstaged readiness receipts are rejected. Readiness
receipts may arrive in any order. No member is visible through the ledger
until one synchronized commit of the fully staged and initialized span.

Aborting before commit requires authenticated physical retirement receipts
in reverse order. Failed retirement quarantines the retained top generation
without reducing ownership or readiness accounting. A later authenticated
physical retirement receipt for that exact generation permits rollback to
continue. Neither quarantine nor rollback permits publication. Escalation
follows only after the retained prefix is empty. Commit and abort are mutually
exclusive. The ledger does not authenticate the producer of a receipt by itself.

This ledger is not yet the runtime registry, does not perform physical
cleanup or DATA admission, and does not replace existing restart-circuit
callers. The runtime must retain actual resource ownership when cleanup
fails; the ledger's retained count alone cannot prove that quota is conserved.
A failed initializer that allocates resources before staging must be cleaned
up by the caller before acknowledging abort.

## Automatic single-slot DATA publication

The opt-in automatic guardian replacement path now installs a one-member
activation ledger on the exact dormant ActorRef before CONTROL attachment
and activation. Its runtime readiness waiter records initialization and
commits the ledger before completing the stronger RestartJob initialization
observer. Ordinary send checks visibility both before reserving the mailbox
slot and again at the final mailbox publication boundary. Manual attachment,
unmanaged spawn, initialization and CONTROL do not use this new DATA gate.
A send to a staged replacement, including a self-send during initialization,
is rejected rather than buffered. The attachment receipt and actor registry
entry may exist before readiness, so this is not atomic registry visibility
or full cohort publication. No physical retirement receipt is inferred from
DONE or cancellation. A failed initialization leaves the gate closed;
physical cleanup and quota quarantine still require a runtime-owned receipt.

## Runtime-bound cohort member DATA gate

Each dormant replacement can now bind to an immutable member of a shared
activation ledger, carrying its relative slot and exact generation. Bound
members cannot be staged through another runtime or mixed with an unbound
staging prefix. Normal DATA admission uses the bound member rather than a
hard-coded slot. Runtime-owned readiness records each member's initialization
before its non-cancellable receipt settles. Failure aborts the staging ledger.
The automatic ONE_FOR_ONE path uses this mechanism with a single slot.

The two-member integration tests exercise real readiness and ordinary DATA
admission through host staging and explicit ledger commit. They do not provide
a production group restart coordinator: old-generation quiescence, physical
registry visibility, cancellation versus commit, rollback of every member,
external effects during initialization and authenticated retirement remain
separate obligations. A readiness receipt is historical, not proof that the
member remains alive at cohort commit. No physical quota refund is inferred.

Static audit of ActorRuntime: ordinary DATA uses one mailbox tryWrite path,
guarded at preflight and publication; authenticated IPC delegates to that send
path. Continuation mailbox, actor output channel and group outbox are separate
paths, not covered by the new member predicate as independent side effects.

## Precommit termination fencing

Immediate termination and graceful sealing abort a still-staging member's
ledger before publishing the actor-local terminal fence. Commit and abort
share the ledger monitor: whichever wins determines whether the cohort
was published. A later terminal event does not retroactively undo a commit.
Force-revocation attempts place per-member publication holds before setting
the runtime force fence; a failed revocation clears those holds, while a
successful revocation aborts any still-staging affected ledgers before
logical cancellation. Staging a member during an existing force fence is
denied. This adds no physical retirement receipts or quota refunds.

A force hold denies immediate commit rather than blocking an actor carrier.
The automatic single-slot coordinator now uses one deferred commit request
after all members are ready. Releasing the final hold commits a still-staging
episode and resolves its dependent runtime observer; abort resolves it as
rejected. Exactly one pending request is retained. No polling or retry loop
is required. Notification is outside the ledger monitor, although it may
run under an outer runtime lock, so only runtime Future settlement is allowed.
Physical cleanup orchestration remains required. This is a terminal/sealing ordering
contract, not a guarantee against all external failures or proof that all
physical registries are published atomically. Full runtime close ordering,
postcommit strategy-specific sibling recovery, external initialization
effects and physical resource quarantine remain separate work.

Runtime close snapshots registered actors under runtimeLifecycleLock and
fences their staged ledgers before publishing the closed flag. Staging
shares this lock. Already committed cohorts are not retroactively aborted.
This orders the shutdown flag against staged publication; it is not atomic
physical registry publication or a physical reclamation guarantee.

## Unpublished spawn quarantine

A rollback ticket is allocated before charging an actor slot. Successful
post-construction rollback may return the slot only when registry rollback
and all acquired resource cleanup operations succeed. Cleanup exceptions
(including self-suppression) and ambiguous constructor failure preserve the
charge. Known acquired resources are attempted in reverse order, with
failed cleanup references retained in a bounded-per-admission ticket.
Quarantine records are linked under runtimeLifecycleLock without allocating
another record on the failure path. The exposed quarantine count is a subset
of actorCount, not extra capacity. The normal runtime close path must not
zero actorCount or discard shared resource accounting when these records
remain. Close fails closed after stopping actors, before aggregate cleanup.
No automatic retry, refund, or physical-release authority is introduced:
a close operation may have partially released resources before throwing.
An ambiguous constructor failure conservatively consumes a slot even if
known cleanup succeeded. Recovery needs independently verified reclamation
and a separately specified release protocol. The ticket tests inject cleanup
failures directly; actual ActorCell construction/cleanup fault injection,
active-actor teardown, byte-level physical release, and cohort rollback
qualification remain separate work.

## Private memory slice close accounting

Sealing a slice denies future allocation, but does not certify reclamation.
Close must invalidate known backing blocks, release the aggregate accounting
charge, and only then clear the local byte charge. If close throws, repeated
close calls rethrow the original failure rather than claim success or retry
an uncertain release. A block with a backing buffer still attached is not
skipped merely because its closed flag was set by an earlier failed wipe.
This addresses logical byte accounting; direct-buffer detachment is not
proof of physical release by a native allocator. Recovery of active-actor
teardown faults remains outstanding.

The independent Java and C bounded reference implementations compare
canonical traces across 8450 inputs (local and aggregate charges 0..64,
failure bit 0..1), each with three close observations. The C reference
asserts charge conservation and sticky rejection. These are reference models,
not execution of an Atto compiler or proof of physical reclamation.

## Active actor reclamation quarantine

Carrier exit and stopped admission are necessary but insufficient for finalization.
The actor lifecycle monitor owns a one-shot reclamation barrier: WAITING,
RECLAIMING, CONFIRMED or sticky QUARANTINED. Scheduler, mailbox, output-close,
shard and private-slice cleanup must return normally before the existing
finalization path publishes its terminal receipt and refunds the actor slot.
A failure during these stages retains the actor registry entry, CONTROL binding
and charged slot. The runtime does not retry uncertain cleanup, signal DONE,
or report successful termination. Waiting for finalization may return early
on quarantine, with a false termination result. Runtime shutdown rejects
quarantine instead of resetting aggregate capacity. Previously active
quarantine has its own counter. Fatal VM errors remain fatal.

This barrier does not authenticate external physical allocator receipts, does
not cover all failures in later CONTROL/group unregistration, and does not
prove direct-buffer physical deallocation or pending output reclamation.
Earlier terminateTree operations before this barrier need separate auditing.
No administrative refund authority is introduced.

The Java barrier harness exhausts all 65536 eight-event histories with an
independent scalar oracle. The independent JavaScript memory-accounting
reference also matches the existing Java/C trace over all 8450 inputs;
this is reference parity, not production backend execution.

## Terminal drain before reclamation

Terminal admission has a single drain claim under the actor lifecycle monitor.
The existing reclamation path may begin only after the claimed drain finishes.
Carrier exit, a recursive termination request, or child finalization cannot
bypass this gate. The drain includes mailbox sealing, reservation drainage,
drain-waiter failure settlement, pending Future cancellation attempts and
child cancellation requests. The pending snapshot is retained until those
attempts return. An exception escaping the drain quarantines the charged
actor rather than publishing successful termination. Cancellation attempts
are not external physical reclamation receipts: OresFuture cancellation
hooks may suppress their own exceptions, and noncancellable or asynchronously
owned operations may require separately verified release. Descendants of a
faulted drain are not claimed to have fully cancelled. Later CONTROL/group
unregistration and authorized quarantine recovery remain separate work.

The exact barrier test enumerates all 6^7 seven-event histories and compares
each transition with a six-state oracle. Two runtime regression definitions
inject a delayed cancellation admission and an escaping cancellation admission
fault into actual actor pending operations. These tests require full JDK25
runtime qualification.
