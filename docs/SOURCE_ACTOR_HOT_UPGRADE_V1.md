# Source actor in-place hot upgrade v1 (Java)

A compiled `.atto` actor can move to new code without losing its identity,
references, supervisor, mailbox or state.

```java
OresContext runtime = OresContext.get(null);            // inside the guest context
ActorCodeExecutor next = runtime.sourceActorExecutor("counter-v2.atto");
ActorUpgrade.Result r = ref.upgrade(ActorUpgrade.source_checkpoint(next)).get();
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

   A changed contract, or a state that cannot be carried over, is refused with
   `IllegalArgumentException`, and nothing is frozen. The message type may
   change if it can be compared (see "Changed messages").
2. **Old mail, freeze and drain.** The running version first handles the queued
   messages that only it can read. This is `ActorUpgrade`'s standard freeze and drain
   (spec ch. 27 §3).
3. **Switch, on the actor's own turn.** The installed executor checkpoints
   actor-owned state; the format is described under "Checkpoint format".
   The candidate then restores it; it does **not** run `on_start` or field
   initializers. Executor, code image and state are published together.
   The messages that are still queued run on the candidate, in order.
4. **Rollback.** A snapshot or restore failure, or a checkpoint over 64 MiB,
   returns `ROLLED_BACK_MIGRATION_FAILED`, and generation N keeps serving
   with its state untouched.

The commit point is the per-actor publication in step 3 (CBC21, atto-spec
#680). After that, an actor that a program started itself keeps its old state for a
while: see [Trial of new code](#trial-of-new-code). Any other actor does not.

## Trial of new code

The rules are atto-spec chapter 27, section 3.5. They hold for the actors that a program
starts with `spawn`, which are also the ones that restart after a failure.

After a switch the actor keeps the last state of its old code, with that code. A trial
begins.

- **New code that fails for good:** the actor goes back to the old code and starts again,
  with a new restart count. Without a trial it would end. "For good" means the fourth
  failure within ten seconds, or a start of the next incarnation that fails.
- **Which state it gets:** if the new code has changed nothing, exactly the kept one.
  Otherwise its present state is carried back, as in any upgrade. If there is no way back,
  it gets the kept state, and the number of lost changes is reported.
- **If the old code then fails for good too:** the actor gets the kept state once. After
  that the trial is over, and the next such failure ends the actor.
- **Messages:** the message that failed is lost, as in any restart. So are waiting messages
  that only the new code can read, and they are counted.
- **Going back on request:** while nothing has changed, the kept state is installed. No way
  back has to be declared. Later, `ActorUpgrade.orKeptState(n)` takes the kept state if the
  present one cannot be carried back and at most `n` changes are lost. `toKeptState(n)` takes
  it in any case, unless more than `n` changes would be lost.
- **Another upgrade during a trial:** the actor still keeps its oldest state.
- **A third version that waits while the new code fails for good:** it comes before the old
  code. The actor starts again on it, with its last committed state, and the trial goes on.
  Waiting messages that it cannot read are counted as rejected by that upgrade. If the state
  does not get there, or the third version does not start, the actor goes back as above.
- **End of the trial:** 100 finished messages and 60 seconds without a failure, or the
  version is promoted.

The kept state is charged to the actor. Before an allocation fails because memory is short,
kept states are given up, and each one is reported:

- **The actor has reached its own limit:** its own kept state goes.
- **All actors together have reached the limit of the runtime:** kept states of any actor go,
  the oldest first. If all of them would not be enough, none goes and the allocation fails.
  The state that another upgrade keeps is such an allocation too.

An actor that is already on its way back to its kept state still gets it.

## Changed messages

The rule is atto-spec chapter 27, rule 19. Two versions share a message if its
type has the same full definition. For an enum message only the sent case
counts: the enum, the case and the payload need the same names and types, and the
position of the case does not matter. An enum inside another message is compared
whole.

A record, list or number does not say which type its sender meant. So if the type
of such a message changes in any way, every queued message is old mail. After the
switch, the new code takes each message that fits its type, as with any other send.

Every accepted message is handled. The actor stays on its old code up to and
including the last queued message that the new code cannot read, and then it
switches. This time is part of the drain deadline. If it runs out, the actor
keeps its old code and all its mail. With `DeadlinePolicy.CANCEL` it may switch
without the old mail that is left. That mail goes to `on_rejected` and is counted
in the result.

A send is checked when it is made:

| The message can be read by | `send` |
| --- | --- |
| the code it runs and the code it is switching to | accepted |
| not the code it is switching to | `ActorMessageClosedException` |
| only the code it is switching to | `ActorMailboxFullException`: try again after the switch |

After the switch the actor still reads messages made by a program on the other
version, if both share them. So upgrade an actor that sends new messages after
the actors that receive them.

Limits:

- The two types must be comparable. `Object`, interfaces and an unresolved
  import can only stay as they are.
- Directly compiled actors cannot change their message type.
- Saved actors (`AttoDurableKeyedActorsV1`) cannot change their message type while
  two versions share a table. Stored messages move with their shard.
- Only messages to an actor are translated. An enum that an upgraded actor
  sends to its own `outputs` belongs to its new version, and a reader on the old
  version does not match it.
- `--check --upgrade-from` applies the same rule. A manifest written by an
  earlier compiler does not have the message types, so there any change is
  refused.

## Checkpoint format

The format is `SourceActorCheckpointCodecV1`:

- header: `ATTOAS01`, then a u32 field count;
- for each field, in effective declaration order:
  - u16 name length, then the UTF-8 name;
  - a tag and its value:

| Tag | Type | Value |
| --- | --- | --- |
| 1 | `int` | i64 big-endian |
| 2 | `bool` | one byte |
| 3 | `string` | u32 length, then UTF-8 |
| 4 | an enum of the types above | u16 length and UTF-8 name of the case, then a tag and value for each part of its payload |
| 5 | `ActorRef` | u32 position in a table that exists during this one upgrade |
| 6 | `Array` of `int`, `bool`, `double`, `String` or an enum without values | one column, as below |
| 7 | `InvertedArray` of a class with such fields | u16 number of columns, then for each, sorted by name, u16 length and UTF-8 name, and the column |
| 8 | `double` | its 64 bits, big-endian |

A column is the tag of its elements, a u32 count and the elements. For an enum, a u16
number of cases and their names come before the elements, and each element is a u16
position among those. The bytes are the same on LLVM and .NET.

Any other field type is refused, with no silent serialization of capabilities or
handles. A checkpoint that is stored or moved to another shard cannot hold an
`ActorRef`.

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
runtime.upgrade(ref, ActorUpgrade.source_checkpoint(image.code())).get(); // or one actor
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

A Native Image cannot load class files, so this needs a JVM.

### From the command line

`atto-deploy` can do this for a worker pool while it serves requests. Start the
compiled program with a control socket:

```sh
java ... Main --allow-net-listen=127.0.0.1:8080 --actor-control-service=shop

atto-deploy stage   --service shop --cohort Counter --image counter.image --sha256 HEX
atto-deploy traffic --service shop --cohort Counter --percent 25
atto-deploy canary  --service shop --cohort Counter --steps 25,50,100 --samples 500 --step-timeout 60
```

Each worker pool is a cohort with the name of its actor; further pools of the
same actor are `Counter-2` and so on. `--actor-control-socket=PATH` uses one
socket path instead. The thread that prints the program's output serves the
socket, so there is no extra thread. Without either option nothing listens.

A program that runs from source with the evaluator takes
`--actor-control-socket=PATH` too. The image is then an `.atto` file with a name
of its own that defines the same actor, and the SHA-256 is that of the file:

```sh
java ... dev.oreslang.launcher.OresMain --allow-net=127.0.0.1:8080 --actor-control-socket=/run/shop/ctl shop.atto

atto-deploy stage --socket /run/shop/ctl --cohort Counter --image shop-2.atto --sha256 HEX
```

- The file is checked and linked into the running program. Only its actor is
  used, so its `main` never runs.
- It may import the standard library and unchanged files of the program, but no
  other file, because the SHA-256 covers only the version itself.
- A linked version stays in memory until the program ends.
- One extra host thread serves the socket. `--actor-control-service` and
  `--actor-control-store` need a compiled program.

A host program in Java offers a pool itself, and polls from a thread that runs
no actors:

```java
endpoint.add("counters", "Counter", new AttoPoolDeployTargetV1(http, pool, store, Duration.ofSeconds(5)));
while (running) endpoint.poll(100);
```

A host program in Java can offer a group of ordinary actors in the same way, with
`AttoCohortDeployTargetV1` over an `AttoActorCohortV1`. A compiled program does it by
itself, see [Programs with ordinary actors](#programs-with-ordinary-actors). The rest
of this section is about worker pools.

- **Share:** each listener gives the new version that share of its workers, at
  least one if it is above 0. Requests go to the workers in turn.
- **State:** workers switch one at a time and keep their state. One that is busy
  for longer than the drain deadline is tried again a second later. On the way
  back to the old version, what it still waits for is cancelled.
- **Canary:** a good sample is an answer below 500 from a worker on the new
  version. A failure is an answer from 500 on, a crash, or a worker that could
  not switch. Too many failures, or too few samples in time, roll it back. So a
  pool without requests never promotes a version.
- **One-way versions:** a version whose state cannot go back to the old one takes
  all traffic or none, and cannot be a canary.
- **Afterwards:** the target owns the pool's code, and `Handler.upgrade` is
  refused.

#### Programs with ordinary actors

`ActorProgramAotCli ENTRY.atto OUTPUT_DIRECTORY` compiles a program whose `main` starts
actors with `spawn`, and prints the name of its class. `ActorImageCli` makes images of
such actors too.

```sh
java ... dev.oreslang.generated.ActorProgram_HEX --actor-control-service=shop

atto-deploy inspect --service shop          # arguments  customer:String,number:int
atto-deploy stage   --service shop --cohort Cart --image cart.image --sha256 HEX --key-argument customer
atto-deploy canary  --service shop --cohort Cart --steps 1,10,100 --samples 500 --step-timeout 60
```

`scripts/atto-java` starts the same compilers for `atto-deploy`, which then builds the images
itself and finds out what has changed:

```sh
export ATTO_JAVA=.../scripts/atto-java ATTO_JAVA_CLASSPATH=target/classes:...
atto-deploy changed --service shop --source shop.atto --compiler atto-java
atto-deploy release --service shop --from old/shop.atto --source shop.atto --compiler atto-java
```

- `atto-java print-actor-code-v1 SOURCE` prints a SHA-256 for the code of each actor type and
  for the code outside the actors, and who sends what to whom. Comments and the place of the
  file do not count.
- `inspect` shows the same digests: `main_code`, and `stable_code` and `candidate_code` for
  each type.
- `inspect` also shows `runtime_code`, a SHA-256 of the class files of the Atto runtime that
  the process has. No image changes that. `atto-deploy changed --runtime "$(atto-java
  print-runtime-code-v1)"` says whether the processes have the runtime of this compiler. It
  does not cover the JVM, and a native image has no such line.
- An `ActorRef<T>` says which messages it takes, not which actor it is. So a send counts for
  every type that takes those messages, and `release` can be stricter than needed.

- **Cohorts:** each type of actor in the program is one. It covers all its actors, now
  and later.
- **Share:** a share of the actors. With `--key-argument` it is a share of the values of
  that start argument, so all carts of a customer run the same version, in every process.
  The next version is tried with other ones.
- **State and messages:** an actor keeps its state, its references and its queued
  messages. It switches once the messages it has begun are finished.
- **Other state fields:** a new field starts from its literal. `upgrade from` and
  `downgrade to` blocks say how to rename, retype or compute fields of type `int`, `bool`
  and `String`. If a block fails, the actor keeps its version and its state.
- **Old work that takes too long:** after `--actor-drain-ms=30000` the actor stays on its
  version and is tried again. With `--actor-drain-policy=cancel`, or
  `stage --drain-policy cancel` for one deploy, the old work is cancelled instead.
  `inspect` counts it.
- **Canary:** a good sample is a message that was finished on the new version. A failure
  is a message that failed on it, or an actor whose state could not be moved.
- **A version that fails at once:** each actor on it goes back by itself before it would end,
  and writes that to standard error ([trial of new code](#trial-of-new-code)). It tries the
  version again only when the traffic changes, and counts as `candidate_unhealthy` until
  then. `--actor-trial-receives=100` and `--actor-trial-ms=60000` say when a version has
  proven itself. With both 0 there is no trial, and such an actor ends.
- **Back to the state from before the upgrade:** `atto-deploy rollback --lose-changes N` gives
  every actor exactly that state, also if the version declares no way back. If one of them has
  changed its state more than `N` times since, or is switching at that moment, nothing
  changes. It also works after a plain `rollback`, until the old version has proven itself.
  Ordinary actors of compiled programs only; saved actors and HTTP workers refuse it.
- **Actors that started on the new version:** they have no earlier code to go back to, unless
  the operator moves them. Then they keep their present state.
- **Refused by `stage`:** an actor with other start values, a state that cannot be carried
  over, and a version that uses an actor which the program does not have or has with other
  messages or start values.

The thread that started the program serves the socket. `--actor-control-store` and
`--actor-control-trust` work as described below.

These programs may use `int`, `bool`, `String` and references to actors as start values,
and the first three as messages. Everything the compiler does not know is refused before
it writes a file. After `main` has returned, the program runs until its actors have
nothing left to do.

A `finally` runs when a receive is cancelled too, and may wait itself. In an actor it does
not run after a `panic!`. `await` can stand inside an expression. It is refused on the right
of `&&` and `||`, in the guard of a `match`, in an arm of a `match` that gives a value, and
next to an object that has no name.

#### After a restart

Without more options, a restarted program runs the versions it was built with.
To start on the promoted ones, give it a directory of its own:

```sh
mkdir -m 700 /var/lib/shop/deploy
java ... Main --allow-net-listen=127.0.0.1:8080 --actor-control-service=shop --actor-control-store=/var/lib/shop/deploy
```

A host program in Java calls `keepPromoted` before its first `add`, and `add`
before the pool gets a request or the cohort its first member:

```java
endpoint.keepPromoted(Path.of("/var/lib/shop/deploy"), BUILD_COMMIT, 10_000, log::warn);
```

- **What is kept:** `stage` copies the image, and `promote` (or a canary that
  succeeds) records its SHA-256. Versions that were only staged are not kept, and
  neither is the state of actors. The files are the same as on LLVM and .NET.
- **One receipt is kept:** that of the `promote` or `canary-start` behind the
  recorded version. After a restart `receipt` still answers for its ID, with
  `before_restart 1`, and the same `promote` sent again runs nothing. All other
  old IDs are `OUTCOME_UNKNOWN`. A runtime built before this existed reports such
  a record as damaged and runs the version that it was built with.
- **Good starts:** each start with a stored version is counted before its code is
  loaded. Ten seconds later, or when the program returns 0, the count goes back to
  zero. After three starts without that, the program uses the version it was built
  with until something is promoted again.
- **Ordinary releases win:** a program with other class files forgets what was
  promoted to the one before it.
- **Damaged files** are reported and never run.
- **Failed writes:** `stage` is refused. `promote` still works, its reply says
  what a restart would run (`after_restart`), and each later request tries to
  write again.
- **One process per directory:** a second one does not start. So several processes
  of one service need one directory each.
- **Saved actors** (`AttoDurableDeployTargetV1`) take part too. What they saved
  survives anyway, see [DURABLE_KEYED_ACTORS_V1](runtime/DURABLE_KEYED_ACTORS_V1.md).
  So for them `stage` also records the version that is being tried, as
  `COHORT+SHA256.record`, until it has left or its promotion is recorded.

The path has not been run in a Native Image.

#### Signed versions

With a file of trusted keys, the program takes only versions that are signed with one
of them:

```sh
atto-deploy keygen --out deploy.pem --name release-2027   # prints the line for deploy.keys
java ... Main --allow-net-listen=127.0.0.1:8080 --actor-control-service=shop --actor-control-trust=/etc/shop/deploy.keys

atto-deploy stage --service shop --cohort Counter --image counter.image --sha256 HEX --sign-with deploy.pem
```

A host program in Java calls `endpoint.trust(Path.of("/etc/shop/deploy.keys"))` before
`keepPromoted` and its first `add`.

- A signature is for one version and one cohort. `stage` refuses anything else before
  any code of the version is loaded.
- The store keeps the signature, and the next process checks it again. If no trusted
  key made it, the program uses the version it was built with.
- Only `stage` needs a key. Whoever can connect can still move traffic, promote, abort
  and roll back versions that were staged.
- The program does not start if the file has no key, more than 16, or a line that is
  not a key, or if its group or others can write it. Keep it, and the way the program
  is started, out of reach of those who only deploy.
- Without trusted keys only the SHA-256 is checked, and a request with a signature is
  refused.

The format is that of every Atto runtime: atto-common-source
`contracts/v1/hot-deploy/README.md`.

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

- **Schema changes of directly compiled HTTP workers** beyond a new field. They
  do not run `upgrade from` and `downgrade to` blocks yet, and the compiler refuses
  such an actor. Ordinary actors of compiled programs do, and so do other compiled
  actors, see [ACTOR_STATE_MIGRATION_BLOCKS_V1](ACTOR_STATE_MIGRATION_BLOCKS_V1.md).
- **Canary rollouts of actors under a Director.** `AttoActorCohortV1` has
  traffic shares and operation receipts, but only for the actors it started
  itself. A Director source slot has one committed version per incarnation.
- **Moving an actor between `HotReloadManager` generations.** These run in
  separate contexts, so this needs an authenticated cross-context transfer.

## Tests

- `SourceActorHotUpgradeTest`: host executors, covering commit, queued mail,
  rollbacks and refusals.
- `SourceActorHotUpgradeGuestTest`: a real `.atto` Counter v1 → v2 with its
  state kept (8 + 3 + 100 = 111, not v2's initializer), plus a refused schema
  change with v1 still serving.
- `SourceActorCheckpointCodecV1Test`: the checkpoint codec.
- `DirectorInventoryTest`: linked source versions under a nested Director,
  authenticated inventory, same-incarnation rollback, and restart after a
  guest failure using the committed executor.
- `CompiledActorUpgradeV1Test`: directly compiled actors over real HTTP: state
  kept across code and schema changes, refusals, a request in progress
  finishing on the old version, a stateless `unary http` actor, and worker
  pools.
