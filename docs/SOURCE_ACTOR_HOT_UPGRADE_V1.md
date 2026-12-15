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

   Any mismatch in the last three is refused with `IllegalArgumentException`,
   and nothing is frozen. This matches LLVM's `atto_actor_<T>_abi_v1`
   staging rule.
2. **Freeze and drain.** This is `ActorUpgrade`'s standard freeze and drain
   (spec ch. 27 §3).
3. **Switch, on the actor's own turn.** The installed executor checkpoints
   actor-owned state; the format is described under "Checkpoint format".
   The candidate then restores it; it does **not** run `on_start` or field
   initializers. Executor, code image and state are published together.
   Mail queued during the drain goes through `admitsQueued`.
4. **Rollback.** A snapshot or restore failure, or a checkpoint over 1 MiB,
   returns `ROLLED_BACK_MIGRATION_FAILED`, and generation N keeps serving
   with its state untouched.

The commit point is the per-actor publication in step 3 (CBC21, atto-spec
#680). The old state is not held after commit.

## Checkpoint format

The format is `SourceActorCheckpointCodecV1`:

- header: `ATTOAS01`, then a u32 field count;
- for each field, in effective declaration order:
  - u16 name length, then the UTF-8 name;
  - a tag and its value: 1 = `int` (i64 big-endian), 2 = `bool` (one
    byte), 3 = `string` (u32 length, then UTF-8).

Only these three scalar types are supported in v1. Any other field type is
refused, with no silent serialization of refs, capabilities or handles.

## Not yet

- **Schema-changing upgrades.** These need the shared field migrator
  (Carry / Initialize / Drop / NeedsHandler, atto-borrow-checker #106, status
  codes 0–6) between snapshot and restore. Until it lands, a schema change
  is refused.
- **Supervisor restart from the routed image.** Code actors have no restart
  path in the Java runtime yet.
- **Moving an actor between `HotReloadManager` generations.** These run in
  separate contexts, so this needs an authenticated cross-context transfer.

## Tests

- `SourceActorHotUpgradeTest`: host executors, covering commit, queued mail,
  rollbacks and refusals.
- `SourceActorHotUpgradeGuestTest`: a real `.atto` Counter v1 → v2 with its
  state kept (8 + 3 + 100 = 111, not v2's initializer), plus a refused schema
  change with v1 still serving.
- `SourceActorCheckpointCodecV1Test`: the checkpoint codec.
