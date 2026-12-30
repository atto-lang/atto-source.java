# PostgreSQL durable actor store — implementation v0

This adapter extends the draft `DurableActorStore` API from Java PR #1370. It is **not** yet registered as an `ActorRuntime` component or exposed to Oreslang guest actors.

## Deploy

Apply `docs/runtime/sql/durable_actor_v0.sql` through an operator-controlled migration. Construct `PostgresDurableActorStore` with an application-provided `javax.sql.DataSource` backed by PostgreSQL JDBC (the driver is deliberately **not** required by the compiler/runtime module). All writes use parameterized SQL and per-actor row locks.

The adapter bounds each actor to 256 unconsumed inbox messages and 256 unacknowledged outbox operations by default, with a separate 32 MiB byte budget per queue. Quota checks run while the actor database row is locked, including when accepting mail for a dormant actor. Retried delivery IDs remain harmless even at capacity; exceeding the quota returns a fail-closed admission error, not silently dropped work. A caller should translate this to backpressure and retry with the original delivery ID rather than fabricate a new ID. Each pending message is additionally capped at 16 MiB. Historical consumed/delivered records are retained for deduplication; bounded retention/compaction is still needed before production use.

The host may `initialize(address, snapshot-v0)` exactly once, then `activate(address)`. Activation is refused while another owner holds a live lease; once the lease has expired on the database clock (60 s, `LEASE_SECONDS`), activation **increments a durable epoch**, fencing earlier incarnations, including after an unclean JVM crash. `enqueue` admits mail while dormant. `commitTurn` consumes one inbox message, updates a versioned snapshot, and inserts outbox intents in **one PostgreSQL transaction**. A duplicate outbox intent rolls back the whole transition. `acknowledge` persists receipts after a real external result, not during guest execution.

## Durable external activation wake obligations (v1 extension)

A successful, non-duplicate `enqueue(address, message)` now inserts the inbox row and increments `activation_wake_revision` in the **same PostgreSQL transaction**. A process crash cannot commit the accepted message while losing the corresponding durable wake obligation. Duplicate delivery IDs return false and do not create another revision. Revision exhaustion fails closed and rolls back the inbox insert.

When `hibernate(address, epoch)` releases an execution placement while unconsumed inbox rows remain, it also increments the wake revision in the **same transaction** as the inactive transition. This covers partial-batch shutdown: an older provider wake may already be acknowledged, but the remaining durable inbox is not stranded. Hibernation with an empty inbox does not generate another wake. Enqueue and hibernate lock the actor row, so a racing message is either observed by the hibernate re-arm check or creates its own enqueue revision after hibernation.

A separate control-plane worker periodically calls `claimActivationWakes(limit)`. The store:
- scans only rows where `activation_wake_revision > activation_wake_delivered_revision`;
- uses `FOR UPDATE SKIP LOCKED` and a bounded batch (1..256);
- issues a random claim token bound to the exact revision;
- expires claims using the database clock after 30 seconds;
- allows expired claims to be reclaimed after worker crash.

The adapter calls `acknowledgeActivationWake(claim)` only after the provider or local runtime has **durably accepted** the wake/activation request. That is not an actor-run receipt, inbox acknowledgement, or claim of exactly-once delivery. If dispatch is known to have failed, `releaseActivationWake(claim)` releases only that exact token for retry. A stale token cannot release or acknowledge a replacement claim.

For a placement that is already active, the dispatcher routes the wake to that current placement instead of attempting a competing `activate`. The active placement then calls `pullPending(address, epoch, limit)`, which verifies the current epoch/owner/lease and returns a bounded FIFO prefix. Pull is intentionally non-consuming and repeatable; only `commitTurn` consumes a delivery ID. After hibernation or takeover, the old epoch can no longer pull. This closes the gap where the initial `Activation.inbox` snapshot predates a message enqueued while the actor was running. The store also enforces FIFO at `commitTurn`: a caller cannot commit a later delivery ID while an older unconsumed row exists. A rejected out-of-order commit leaves the inbox and state unchanged; the caller may then commit the oldest delivery and retry the next one.

When enqueue races a claimed wake, the wake acknowledgement advances only through the claimed revision. The newer enqueue remains visible to the next reconciliation scan. This prevents an old in-flight dispatcher from clearing a newer activation obligation. Repeated dispatch after an ambiguous timeout is expected; consumers must treat wake hints as idempotent and recheck the authoritative inbox.

**Important integration boundary:** this is a storage/outbox protocol, not a provider adapter or a connection to `ActorRuntime`. An external worker still needs to route the wake to an already-live placement or start a new one when the process is absent. The store does not poll on behalf of a suspended process, launch AWS/GCP resources, or decide the provider's delivery semantics.

## Safety and non-goals

- The record identifies the tenant, workflow, run, and node. Authorization of that identity is the calling host's responsibility; a valid ID alone is **not** a capability.
- An older runtime may still compute on its carrier after another node steals the activation epoch, but **cannot commit** a stale state/outbox transition. The scheduler must separately provide actor-wide guest execution exclusivity and quiescence.
- Database transactions do not guarantee exactly-once external GitHub/LLM/CI side effects. Dispatchers need idempotency keys, durable receipts, reconciliation, and bounding.
- Snapshot **byte encoding, cryptographic digest, codec upgrades and state/code migrations are not implemented**. Format/schema/generation mismatches are rejected during turn commit. The common-source canonical digest contract remains pending implementation in the guest codec.
- Native file handles, sockets, Java continuations, promises, borrows and private heap pointers must not be serialized. Only explicit application-owned encoded state belongs in `Snapshot`.
- Timers, event log and state-machine definition upgrades are outside this v0 adapter. No automatic merge/deployment policy is provided.
- `activate` only takes over an activation whose lease has expired on the database clock; a healthy owner keeps the actor (`StaleActivationException: live or unverified activation lease`). Turn commits re-check lease ownership inside the same transaction (`requireOwnedActivation`).

## Tested behavior

`tools/durable-actor-test/PostgresStoreSmoke.java` runs against a disposable PostgreSQL service, using only a test-local credential. It exercises restart by reconstructing a fresh adapter against the same database, lease-expiry takeover (`PostgresQuotaSmoke`), inbox deduplication, transactional rollback on outbox conflict, receipt conflict and stale-epoch rejection. `PostgresActivationWakeSmoke.java` exercises atomic inbox+wake revision admission, duplicate suppression, enqueue-during-claim, revision-conditional acknowledgement, claim release/retry, expired-claim takeover and concurrent scanners. The dedicated workflow is `.github/workflows/durable-activation-outbox-v1.yml`.

Validation must run at an **exact pinned source commit**. The private CI carrier tests the scoped adapter and SQL files, not the full GraalVM runtime or JUnit suite. Keep that distinction in PR review.
