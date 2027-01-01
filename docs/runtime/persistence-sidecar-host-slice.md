# Batch persistence sidecar — Java host integration slice

**Status: host adapter implementation, NOT a compiled .ores PersistenceSidecar actor and NOT production durable storage.** Reference design: https://github.com/ores-truffle-oreslang/oreslang-platform-conformance/pull/227

- BatchPersistenceSidecar owns a bounded tenant queue, separate storage worker, per-actor/slot write metadata, scheduled or manual flush and CAS/fencing provider contracts.
- **Durable receipt proof:** `BatchPersistenceSidecar.Store.verifyDurableCommit(write, receipt)` is fail-closed by default. Before a durable success escapes the storage worker, the sidecar checks the expected version and asks the trusted provider to attest the *exact* operation record. `SqlitePersistenceStore` checks tenant/actor/state/op ID, epoch, version, schema, kind, original payload bytes and the current fence in one SQLite read transaction. A fabricated `COMMITTED`/`DUPLICATE` receipt or unexpected version is `OUTCOME_UNKNOWN`, not permission to publish actor state. MemoryStore intentionally cannot claim durable success. This is a host-provenance boundary, not authentication of a compromised storage provider.
- **Commit-before-publication regression:** the real ActorRuntime host fixture now keeps the proposed `long` in actor-local turn variables while its owned serialized snapshot crosses the asynchronous sidecar; it writes `PrivateMemoryBlock` only in the actor continuation after the verified durable receipt. A separate trusted actor fed a forged durable Store receipt must remain at its original value and observe a failed continuation. Neither test is a compiled `.ores` actor or a JDK/JDBC CI pass until executed on the exact source tree.

- Identity and operation names are NFC-normalized, valid UTF-8 scalar strings; malformed unpaired surrogates and control characters fail closed. Queue admission reserves fixed envelope overhead, payload bytes, and variable UTF-8 actor/state/operation identifier bytes (a conservative budget, not total JVM heap accounting).
- `SqlitePersistenceStore.loadFenced(id, trustedEpoch)` is the **actor reactivation** read API: it verifies the current epoch and reads committed state within one SQLite snapshot transaction. An unfenced `load(id)` remains a privileged host inspection/migration operation and must never be lowered as an actor guest API. The new source actor incarnation must not publish restored state before the fence check succeeds.

- The owned Write record defensively copies payload bytes; raw guest references do not cross an actor/sidecar boundary.
- MemoryStore is deliberately **volatile**, for contract tests only. Receipt \`durable=false\` even for COMMITTED and DUPLICATE. A production durable Store must confirm provider commit transaction and set \`durable=true\` only when justified.
- ActorPersistenceBridge uses real ActorRuntime.OresFuture and continuation APIs. Guest code must never invoke store callbacks on the storage thread. The bridge is **not wired into the Oreslang parser/guest source lowering yet**.
- Trusted host must establish authenticated tenant ID and epoch, derive serialized actor-owned state only through sealed-state access, enforce permissions and sidecar quota, and ensure CAS/dedupe/fencing in the same durable provider transaction. A caller-supplied epoch is not trusted authority.
- A rejected or timed-out provider write may already have committed; the adapter surfaces OUTCOME_UNKNOWN. Retry must reuse operation ID.
- Future completion only settles an OresFuture. The scheduler owns guest await/resumption. Cancellation may not cancel an already-committed external effect.
- Host-only contract tests: \`bash scripts/test-batch-persistence-sidecar-host.sh\`; these compile on JDK 21 without dependency on Truffle. The real bridge must compile separately with the full Maven/Graal runtime.
- Missing: native source actor API, durable store connector, authenticated serialization, 10k-actor fairness stress, actor-owned arena drop/fencing, distributed placement/shards, full Maven/Native Image execution, crash/recovery tests and CIL/Wasm/Cranelift backend parity. Do not promote host CI to native Oreslang guest conformance.

## Java host adapter evidence

Locally compiled with OpenJDK 21 using \`javac -Xlint:all\`; 11/11 tests passed through 30 repeat runs after activation-fencing and identity-hardening changes. This does NOT prove GitHub Actions runner admission or the entire Maven build. A separate stub-signature compile checks ActorPersistenceBridge against API shapes; exact native ActorRuntime classes require the full backend build.

## Security audit (2026-10-29)

- Deduplication now follows the provider epoch fence, so an old activation cannot obtain a prior commit receipt after migration; retries under the new epoch with reused operation IDs fail as conflicts.
- Epoch ownership uses a typed `(tenant, actor)` record, not a delimiter-joined string. Tenant/actor/state/operation IDs reject ISO control characters including NUL.
- In-flight requests retain admission quota while the storage worker is committing. A blocking-store regression proves no extra requests can bypass the outstanding quota.
- Local JDK 21 host contract: **11/11 passed, 30 consecutive runs**. The dedicated Java PR GitHub Actions run currently failed with zero recorded steps, so runner-executed test evidence remains NOT_EXECUTED. Full Maven/GraalVM and source actor integration remain unproven.


## SQLite WAL durable provider — 2026-10-29

`SqlitePersistenceStore` is an actual on-disk JDBC SQLite provider implementing `BatchPersistenceSidecar.Store`. It uses `PRAGMA journal_mode=WAL`, `synchronous=FULL`, transaction-scoped per-actor fencing, per-state CAS, durable operation deduplication, snapshot recovery, and ordered event replay. `BatchPersistenceSidecar` itself runs storage work on a dedicated host worker; do not call the blocking JDBC store from an Oreslang actor execution carrier. The database path is trusted host configuration, never a guest or tenant-controlled string.

The SQLite file schema matches the native LLVM host provider (`fences`, `state`, `ops`, `events`) but **cross-backend file interchange has not yet been executed**. Journal-first state must have snapshot_version=0, snapshot_schema=0 and no snapshot bytes.

- **Verified locally:** JDK 21 `javac -Xlint:all -Werror` compiled the real JDBC provider and real-database test main. The Maven Central SQLite JDBC driver is not available in the local test environment; **no Java JDBC database execution happened locally**.
- **CI prepared, but not yet executed:** `.github/workflows/persistence-sidecar-sqlite-durable.yml` fetches pinned `org.xerial:sqlite-jdbc:3.53.4.0` and `slf4j-api:2.0.17`, compiles sources with strict flags, and runs actual 1,000-actor snapshot/reopen/event/epoch/process-halt tests. Only a nonzero-step runner can validate this.
- This is not compiled Oreslang `.ores` guest persistence, actor arena reclamation, native GraalVM Image validation, nor a secure Graal/OS tenant isolate.
- Required next step: compile and execute an authentic `.ores` actor via the native compiler, pass serialized state to the trusted bridge, await provider-confirmed receipt, deactivate and reconstruct into a fresh arena. Enforce tenant and epoch using host-side directory authority.


## Authentic Java ActorRuntime scheduling and actor-private memory integration

Added `src/test/java/dev/oreslang/runtime/persistence/ActorRuntimePersistenceIntegrationTestMain.java` as a **full runtime integration target** (not a fake actor model). It creates a private actor with the real `ActorRuntime.spawnPrivateTrusted` host admission, allocates an owner-checked `PrivateMemoryBlock`, mutates a balance during a serialized mailbox turn, uses `ActorPersistenceBridge` to enqueue a snapshot through `OresFuture`, receives the provider receipt via the real actor continuation lane, and terminates. A new `ActorRuntime` and actor allocation restore state from the on-disk SQLite snapshot, with a new activation epoch. The test asserts stale heap reclamation and stale-epoch denial.

The bridge now binds an immutable **activation capability** to the actual current runtime actor ID, a trusted stable `(tenant,actor,state)` identity and activation epoch. Guest call sites can pass state bytes and operation ID only through that owned binding; they cannot supply an arbitrary `BatchPersistenceSidecar.Write` to this bridge. The trusted VM/supervisor must authenticate the tenant/epoch and install the provider fence *before* minting a binding. The host bridge is NOT a real standalone sandbox, and guest Java interop must remain denied absent explicit permissions.

The test is intentionally run only under full Java/Truffle dependency compilation. Workflow `.github/workflows/persistence-actor-runtime-integration.yml` builds the project, obtains pinned JDBC dependency, and runs the exact `ActorRuntime` program. **Test NOT_EXECUTED:** source-org GitHub Actions fails before step 1, Maven tooling/third-party dependencies are unavailable in the local sandbox. This is not an Oreslang `.ores` guest compiler test; genuine guest source lowering into this bridge remains a P0 blocker.


## Versioned logical command JDBC path — November 2026

**Host runtime implementation in draft PR #2282**, not source-compiled AttoLang: `SqliteCommandPersistence` implements an additive `command_v2_*` ledger alongside the legacy `SqlitePersistenceStore` snapshot/event API, preserving the latter's activation-specific operation semantics. The v2 ledger binds the trusted tenant, canonical actor name and state slot to a durable command identity, SHA-256 command hash, contiguous committed event versions and durable result bytes.

**Transaction and epoch contract:** `append(Command)` uses `BEGIN IMMEDIATE` under a trusted provider, checks actor epoch before *any* dedup receipt, then recognizes previously committed canonical command bytes **across new epochs and changed expected-version values** without appending again. New commands use a stream-head CAS, and their multi-event journal writes, head, result and idempotency record share one SQLite COMMIT. `verify` and `loadFenced` also execute a short IMMEDIATE transaction under the epoch fence. New tables are separate from the legacy `ops` and `state` tables; `fences` is shared. This is deliberately **not** a silent migration of existing legacy records.

**Ownership and actor safety:** nested command/event/result byte arrays are defensively copied on admission and on public access. The v2 provider has a dedicated bounded single-thread JDBC worker with 256 permits for queued + in-flight asynchronous operations. The host-only `ActorPersistenceBridge.onCommandCompletionInCurrentActor`, `onCommandProofInCurrentActor` and `onCommandRecoveryInCurrentActor` adapt the async provider into `OresFuture` and enqueue callbacks under the original ActorRuntime continuation target. Guest code must never receive raw `SqliteCommandPersistence`, direct JDBC write access, or epoch-grant authority. A `Receipt.duplicate=true` is authoritative confirmation of an existing logical operation, **not permission to apply its reducer events a second time**.

**Testing shipped on this branch:** zero-dependency `SqliteCommandIdentityTestMain` (15 executed local JDK 21 checks); real JDBC `SqliteCommandPersistenceTestMain` (multi-event append, corrupt/forged receipts, CAS conflict, rollback on second event, stale epoch and abrupt process halt after COMMIT); real ActorRuntime `ActorRuntimeCommandPersistenceIntegrationTestMain` (private owned state, async actor-lane commit, fenced replay, provider proof, epoch-2 retry with no reapply). Both new integration test classes are wired into the existing opt-in Java GitHub Actions workflows.

**Verification status:** `javac -Xlint:all -Werror` passed locally for the new v2 provider and standalone tests using JDK 21; **15/15** ownership checks executed. SQL initialization statements extracted from the exact Java provider were checked with Node 22 `node:sqlite`: **5/5** table/immutability checks passed. Full Xerial SQLite JDBC and real ActorRuntime integration have **not executed** in this environment. GitHub Actions for this commit also failed before starting any steps; do not interpret the failure as code test failure or a passing guest proof.

**Remaining critical gaps:** no Java v2 indexed snapshot/compaction/migration yet; full journal load fails closed after 65,536 events, so production requires periodic bounded checkpointing. Command receipt index has no archival/retention protocol and must never be pruned opportunistically. Distributed lease issuance and malicious database-controller authentication are not provided. Full compiler lowering, borrow-checker enforcement, actual `.atto` guest execution and GraalVM Native Image are NOT_VERIFIED. The companion conformance #666 host SQLite suite passed 120/120 locally; that does **not** prove Java backend equivalence.

Keep this PR draft; execute pinned JDBC and real ActorRuntime tests on an approved runner before merger.

## Event-sourced actors written in Atto (2026-12-31)

A durable actor can now be declared in Atto and compiled to a class file:

```sh
java -cp ... dev.oreslang.launcher.OresMain --event-sourced-actor-v1 bank_account.atto -o DIRECTORY
```

The complete example is `src/test/resources/durable-actor/bank_account.atto`. It
defines a record for the state, enums for the commands and events, and two pure
functions: `decide` turns a command into events or refuses it, and `apply_event`
folds one event into the state.

`EventSourcedActorSourceV1` compiles it. `EventSourcedActorV1` runs it and fixes
the order of steps:

1. Fence older owners, then recover the state (see below).
2. Look the operation ID up. If it is stored, return the original result.
3. Call `decide`.
4. Call `apply_event` on the new events, in memory. If that overflows, refuse the
   command. Otherwise the event would be stored and every later replay would fail.
5. Store the events and the resulting state in one transaction.
6. Publish the new state and reply.

One command is in flight at a time. At most 256 more can wait.

How the state is recovered:

- Every command stores the state after it, in the same transaction as its events.
  A new owner reads the last one, so there is no separate snapshot to write.
- A stored state carries a SHA-256 of the state type, the initial state and the
  compiled `apply_event`. If that differs from the running program, the owner ignores the
  stored state and replays every event with the new rules. Renaming a parameter of
  `apply_event` also counts as a change; that costs a replay but is safe.
- Replay reads pages of at most 65,536 events, so a stream can be any length.
- The last command and its events are checked at every start. Older events are
  checked only when they are replayed.

What the compiler accepts:

- State, command and event can each be `int`, `bool`, `string`, or a record or enum
  defined in the same file. Fields are `int`, `bool` or `string`. The error is a
  `string`. The signatures must match exactly.
- Bodies can use `const`, `if`, `match` on an enum, `return`, record and enum
  values, field reads, `+ - *` on `int`, comparisons and boolean operators. They
  cannot call anything, so they cannot have effects. A `match` must cover every case.
- Other members, such as `receive`, and other declarations in the file are rejected.
- Constant overflow is rejected with `E_CONST_OVERFLOW`. Overflow at run time
  refuses the command with `ArithmeticOverflowError`.

What can change between versions of an actor:

| Change | Result |
|---|---|
| `decide`, or the command type | No replay. A retry of an old command must still have the same case and fields |
| `apply_event`, the state type or the initial value | The next start replays every event |
| A new event case at the end | Allowed. It is recorded with the first command that stores an event |
| Any other change to the event type | The actor does not start: `EVENT_TYPE_CHANGED` |
| The actor or state field is renamed | The actor starts with an empty stream |

An older version can take over again, until the newer one stores an event that the
older one does not know. Fields are stored in order of name, so their order in the
source does not matter.

What callers need to know:

- `OUTCOME_UNKNOWN` means the command may be stored. The actor stops. Ask the next
  owner with the same operation ID and the same command.
- Build commands with `commandType().value(case, fields)`, and read a state with
  `stateType().field(state, name)`. A command of another type is refused.
- A command, its events and the state after it can take 1 MiB together.
- Refusals and empty decisions are not stored, so a retry decides again and can
  get a different answer.
- The host must authenticate the tenant and the entity, and give each owner a
  higher epoch than the one before. Two owners with the same epoch are not fenced
  from each other.
- Starting is fast at any stream length, except after a change to `apply_event`.
  Then the first start replays the whole stream.
- Building an actor needs a full JDK, because the compiler uses `javac`.

`EventSourcedActorV1Test` covers the compiler and the runtime.
`DurableActorCrashTest` runs the example in its own process, kills it with SIGKILL
between the steps and at random moments, and recovers in a new process. To repeat
a random run, pass `-Ddurable.crash.seed=N -Ddurable.crash.kills=N`.

Not covered: power loss, Native Image, and owners on different machines.
