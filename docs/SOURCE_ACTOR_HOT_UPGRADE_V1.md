# Source actor in-place hot upgrade v1 (Java)

A compiled `.atto` actor can move to new code without losing its identity,
references, supervisor, mailbox or state.

```java
OresContext runtime = OresContext.get(null);            // inside the guest context
ActorCodeExecutor next = runtime.sourceActorExecutor("counter-v2.atto");
ActorUpgrade.Result r = ref.upgrade(ActorUpgrade.sourceCheckpoint(next)).get();
```

Both code units must be linked into the **same** context. Each
`HotReloadManager` generation has its own context, so this API does not
move an actor between generations.

## Steps

1. **Check identities (before any freeze).** The installed and candidate
   executors each declare an `ActorRuntime.SourceUpgradeIdentity`. Each part
   is SHA-256:
   - `codeSha256`: may differ;
   - `stateSchemaSha256`: the effective persistent fields;
   - `messageAbiSha256`: the `receive(ActorMail<T>)` parameter and result;
   - `controlContractSha256`: kind, serial receive, `tear_down`, and the
     child-failure policy.

   A mismatch is refused with `IllegalArgumentException`, and nothing is
   frozen. `messageAbiSha256` may differ if both versions can compare their
   messages one by one; see "Old mail".
2. **Finish the old mail.** The installed version handles the queue up to and
   including the last message that the candidate cannot read.
3. **Freeze and drain.** This is `ActorUpgrade`'s standard freeze and drain
   (spec ch. 27 §3).
4. **Switch, on the actor's own turn.** The installed executor checkpoints
   actor-owned state; the format is described under "Checkpoint format".
   The candidate then restores it; it does **not** run `on_start` or field
   initializers. Executor, code image and state are published together.
   The mail still in the queue then runs on the candidate, in order.
5. **Rollback.** A snapshot or restore failure, or a checkpoint over 1 MiB,
   returns `ROLLED_BACK_MIGRATION_FAILED`, and generation N keeps serving
   with its state untouched.

The commit point is the per-actor publication in step 4 (CBC21, atto-spec
#680). The old state is not held after commit.

## Old mail

This is spec ch. 27 rule 19. Mail that the new version cannot read is finished
by the old version before the switch. It is not discarded.

- **Which messages are old.** An enum message is compared by its own variant:
  same enum name, variant name and payload type. It is delivered as that
  variant even if its position moved. For any other message type, a change
  anywhere in the type makes every queued message old.
- **Sends while an upgrade waits.** The sender is told at once:

  | Old version reads it | New version reads it | Result |
  | --- | --- | --- |
  | yes | yes | accepted |
  | yes | no | `ActorMessageClosedException` (`CLOSED`) |
  | no | yes | `ActorMailboxFullException`: try again after the upgrade |
  | no | no | `ActorMessageClosedException` (`CLOSED`) |

  After the switch, a message that the new version cannot read gives
  `CLOSED`. If the upgrade rolls back, the old version reads its messages
  again.
- **Deadline.** `drainDeadline` covers the old mail and the drain together.
  Under `ROLL_BACK` the old version stays, with all its mail. Under `CANCEL`
  the old mail that is left is lost if the switch happens: each message goes to
  `on_rejected` with its sender and is counted in `Result.rejectedMail`.
- **Host behaviors** have no declared message type. `admitsQueued` says which
  messages the new version can read. It must be pure, because sending threads
  call it too. Without it, the new version is taken to read everything.

Limits:

- Message types built from scalars, strings, enums, lists, tuples, inline
  records, `ActorRef` and local aliases of these can be compared. An upgrade
  that changes any other message type is still refused, and so is one that
  changes the message type of an HTTP actor.
- Whole numbers of every width look the same at run time. After a change from
  `i32` to `i64`, a late sender's `i32` is therefore read as an `i64`. Mail
  that was queued before the switch is not affected.
- `AttoActorCohortV1`, `NativeHttp.Handler.upgrade` and
  `--check --upgrade-from` still refuse a changed message type.

## Checkpoint format

The format is `SourceActorCheckpointCodecV1`:

- header: `ATTOAS01`, then a u32 field count;
- for each field, in effective declaration order:
  - u16 name length, then the UTF-8 name;
  - a tag and its value: 1 = `int` (i64 big-endian), 2 = `bool` (one
    byte), 3 = `string` (u32 length, then UTF-8).

Only these three scalar types are supported in v1. Any other field type is
refused, with no silent serialization of refs, capabilities or handles.

## Directly compiled actors

`HttpReceiveAotCompiler` and `HttpUnaryAotCompiler` emit the upgrade hooks into
each actor class as build-time constants (`CompiledActorUpgradeV1`). An upgrade
between two compiled classes needs no source, AST or interpreter.

- **State:** a field with the same name and type carries over. A new field
  starts at its literal. Removing, renaming or retyping a field is refused
  before anything changes. `on_start` does not run again.
- **Turn:** the candidate's code image is the current turn identity only while
  its state is being allocated. Failure keeps the old image and state.
- **Identity:** the state, DATA and CONTROL ids shared with the other backends
  are unchanged. A Java-only `java.direct` suffix refuses a switch between a
  compiled and an interpreted actor.

- **Worker pools:** `NativeHttp.Handler.upgrade` switches a running pool one
  worker at a time. Each worker keeps its state, and new requests skip the one
  that is switching unless it is the only worker. After the first switch,
  restarted workers start on the new code. The upgrade stops at the first
  worker that rolls back, leaving a mixed pool; calling it again continues.

### Loading a new version into a running program

`ActorImageCli ENTRY.atto ACTOR IMAGE` compiles one actor, packs its class files
into `IMAGE` and prints the SHA-256 of that file. The running program loads it:

```java
var image = ActorImageV1.load(path, sha256, store, http);
pool.upgrade(image.code(), drainDeadline);                               // a worker pool
runtime.upgrade(ref, ActorUpgrade.sourceCheckpoint(image.code())).get(); // or one actor
```

- An image holds compiled classes only. Nothing is compiled or interpreted in
  the running program.
- Only the bytes whose SHA-256 was given are loaded.
- The image is refused if it calls a runtime method or field that this program
  does not have, or if it contains a class outside `dev.oreslang.generated`.
  Its bytecode is verified at the same time. No actor has changed by then.
- An image's classes are collected once nothing uses them. The store keeps the
  small identity record of each image until it closes.
- The digest proves which image it is, not that it is safe. An image runs with
  the authority of the program, so tenant code must not be loaded this way. It
  belongs in its tenant VM.

There is no operator command for this yet; the host program calls the API. A
Native Image cannot load class files, so this needs a JVM.

The path has not been run in a Native Image.

## Director inventory

A trusted Java host can register a linked actor using `SupervisorStrategy.ChildSpec.source`.
Mount `DirectorInventory.handler(runtime, processId, token, groups)` at
`DirectorInventory.PATH_PREFIX` on the host's management HTTP server. Each
group maps to an exact Director parent reference. The preview client uses
`DirectorInventory.processGeneration(runtime)` as the boot UUID together
with the target actor ID and incarnation generation. The handler serves the
linked source code identity as `artifact_sha256` for this Java profile.
`DirectorInventory.capabilitySha256` describes the actor's effective isolate
capabilities and resource limits.

The group generation is the Director parent incarnation. The supervision epoch
advances when it publishes a new ordered child list. Code revision and deployment
epoch report the actor's committed code generation in this single-runtime
profile. Inventory is unavailable while Director replaces part of the tree.
After a same-contract upgrade commits, a Director source slot starts future
incarnations using the committed image and the normal actor initializer.

## Follow-up scope

- **Schema-changing upgrades.** These need the shared field migrator
  (Carry / Initialize / Drop / NeedsHandler, atto-borrow-checker #106, status
  codes 0–6) between snapshot and restore. Until it lands, a schema change
  is refused.
- **Canary routing and rollout controls.** The current source slot tracks the
  committed executor within one Director incarnation. A traffic rollout needs
  per-key assignments and committed operation receipts.
- **Moving an actor between `HotReloadManager` generations.** These run in
  separate contexts, so this needs an authenticated cross-context transfer.

## Tests

- `SourceActorHotUpgradeTest`: host executors, covering commit, queued mail,
  rollbacks and refusals.
- `SourceActorHotUpgradeGuestTest`: a real `.atto` Counter v1 → v2 with its
  state kept (8 + 3 + 100 = 111, not v2's initializer), plus a refused schema
  change with v1 still serving.
- `ActorUpgradeOldMailTest`: old mail on host behaviors: order, sends while an
  upgrade waits, both deadline policies and concurrent senders.
- `SourceActorUpgradeOldMailGuestTest`: the same rule on `.atto` actors: moved,
  removed and retyped variants, a changed nested type, and a restart.
- `SourceActorCheckpointCodecV1Test`: the checkpoint codec.
- `DirectorInventoryTest`: linked source versions under a nested Director,
  authenticated inventory, same-incarnation rollback, and restart after a
  guest failure using the committed executor.
- `CompiledActorUpgradeV1Test`: directly compiled actors over real HTTP: state
  kept across code and schema changes, refusals, a request in progress
  finishing on the old version, a stateless `unary http` actor, and worker
  pools.
