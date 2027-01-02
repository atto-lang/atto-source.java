# Durable keyed actors v1

`AttoDurableKeyedActorsV1` runs one actor per key and keeps its state in storage,
so a key survives the loss of the process that owned it. Use
`AttoKeyedActorShardsV1` instead when state may be lost with its owner: it is
faster and moves live actors in memory.

Both are host APIs: a program cannot start such an actor itself.

## Declaring it

```atto
define durable actor Counter as
  state { let int count = 0; }

  receive(ActorMail<int> mail): void {
    self.handle_state(critical-write |s| -> { set s.count <- s.count + mail.value; });
    return;
  }
end
```

`durable` says that the runtime stores the actor, so it never runs in memory only:

- `spawn Counter()` does not compile. The host starts one actor per key, with this table.
- Any other host API that starts actors refuses it, and a running actor without
  storage cannot be upgraded to a durable version (`E_PERSISTENCE_IO`).
- It needs a `state` block, which may be empty. Its fields are `int`, `bool`
  or `String` (`E_NON_PERSISTABLE_STATE`).
- It may not declare `load_state` or `save_state` (`E_DURABLE_HOOK_OVERRIDE`), and
  `persistent`, for actors that do, is not supported yet.
- `serial durable` is allowed. Transports such as `http` are not.

The table also runs actors without the word, as before. Adding or removing it does
not change the saved state.

## What it guarantees

It follows [chapter 22 of the spec](https://github.com/atto-lang/atto-spec/blob/main/spec/22-persistent-actors-and-storage.md):
each message is one storage transaction.

1. `tell(key, deliveryId, message)` stores the message, then reports `OK`. A
   repeat with the same ID and contents reports `DUPLICATE` and does not run
   again. The same ID with other contents is an error.
2. The key runs one message at a time.
3. When the message is finished, one transaction marks it consumed and saves the
   new state and the outputs.
4. Only then do the outputs go to the sink, and the next message starts.

| Crash | What the next owner does |
|---|---|
| Before the transaction | Runs the message again, from the state saved before it |
| After it, before an output was delivered | Delivers the output; does not run the message again |
| After delivery, before that was recorded | Delivers the output again, with the same ID |

So state changes apply exactly once, and outputs arrive **at least once**. The
receiver should drop an output ID it has already seen.

A receive that waits at an `await` is still one transaction, at its end. Its
outputs are held back until then, so it must not wait for an answer to one of
them. The proposal for [one transaction per step](https://github.com/atto-lang/atto-spec/blob/main/proposals/durable-actor-step-transactions-v1.md)
would change that; it is not decided.

## Changing owner

The next owner reads the key from storage. Activating it raises the key's stored
epoch and reads its state in the same transaction. From then on, the previous
owner's writes are refused, even if it was only slow and not dead.

- `move` waits for running messages to finish. Messages are still accepted
  meanwhile, and run on the new owner.
- `takeOver` does not wait. A message that was running runs again.

Tables in different processes may share a store, and it keeps two of them from
both writing a key. Which one should own a shard is up to the host, or to
`shareShards`: see "Several processes".

## When a key stops

If its actor crashes, or storage fails or refuses a write, the key is `STOPPED`,
with a reason. Accepted messages stay in storage and new ones are still accepted.
It does not restart on its own: a message that always crashes would run forever,
and an owner that was replaced would take the key back.

`resume(key, RETRY)` continues from the saved state. `resume(key, DISCARD)` first
drops the message it stopped on. After a host restarts, call `RETRY` for the keys
that may have unfinished messages; any other key starts with its next message.

## Watching it

`table.report(20)` says how the table is doing: how many keys are in memory, which keys
stopped and why (here the first 20), how many messages wait to run and how many outputs to be
delivered, what each node did, how long the saves take, and why old IDs could not be removed,
if so. It counts in the store, so ask every few seconds and not for every message.

`openMetrics()` gives the numbers as text that Prometheus and others read. Serve it from the
host's own HTTP server:

```java
server.createContext("/metrics", exchange -> {
    byte[] text = table.report(0).join().openMetrics().getBytes(UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/openmetrics-text; version=1.0.0; charset=utf-8");
    exchange.sendResponseHeaders(200, text.length);
    try (var out = exchange.getResponseBody()) { out.write(text); }
});
```

| Watch | It means |
|---|---|
| `atto_durable_keys_stopped` above 0 | Keys wait for `resume`. `report` has their names and reasons |
| `atto_durable_messages_waiting` keeps growing | Messages arrive faster than they run, or their keys stopped, or no process has the shard |
| `atto_durable_outputs_waiting` above 0 for long | The sink fails |
| `atto_durable_save_seconds` gets slower | The drive or the database is the limit |
| `atto_durable_removal_failing` is 1 | The store keeps growing |

Names and reasons of keys are not in the text, as they can be private. What waits is counted for
all processes that share the store, so do not add up these two numbers. The others are for the
process that is asked.

## A new version of the code

State that another version saved is converted by the rules of a
[hot upgrade](../ACTOR_STATE_MIGRATION_BLOCKS_V1.md). If the new version has an
`upgrade from` block that names exactly the saved fields, the block does it.
Otherwise every saved field must still exist with the same type, and every new
one must have a literal. `on_start` does not run again.

A key is converted when it gets its first message on the new version, and the
result is saved in that message's transaction. So:

- a crash, or a block that fails, leaves the stored state as it was;
- keys that got no message are unchanged, and the earlier version can still run
  them;
- a key that was not used for several releases needs a block for the version that
  last saved it, not only for the previous one.

To go back, start the earlier version and pass the later one as `newer`. Keys
that the later version saved are then read through its `downgrade to` block.

A key whose state cannot be converted stops, with the reason, and its data stays
as it is. The same happens if its next message, accepted by another version, is
of a type that this version does not receive. `tell` refuses such a message.

Before deploying, `check` lists every state schema in storage with its number of
actors, and every type of waiting message, and says which of them the new
version would stop on. It only reads, so the current version can keep running:

```java
var check = AttoDurableKeyedActorsV1.check(store, tenant, domain, actorType, newVersion, null);
if (!check.ok()) throw new IllegalStateException("not deployed: " + check);
```

To check going back, pass the earlier version and the later one as `newer`. The
check compares schemas and types, not the values of each actor: a block can
still fail on some of them.

### Some shards first

The nodes of a table may run different versions. Shards start on the nodes that
run the first node's version. Move a shard to a node with the new version to try
it on that shard's keys, and move it back to undo that:

```java
var table = new AttoDurableKeyedActorsV1(store, storage, tenant, domain, actorType, kind, policy,
        64, List.of(oldNode, newNode), sink);
table.move(3, "new", table.placement(3).epoch());
```

The constructor refuses versions that cannot go both ways: each must be able to
convert the other's state, and both must receive the same messages. A change
without a way back is still deployed to all shards at once, by a new table.

`AttoDurableCanaryV1` does this by itself. It moves more shards step by step, and
puts all of them back if keys stop on the new version, if the host's health check
fails, or if a step takes too long. The keys that stopped on the new version are
then tried again on the old one, from the state before the message:

```java
var policy = new AttoDurableCanaryV1.Policy(List.of(100, 1000, 5000, 10_000), 1000, 600, 0, null);
var canary = new AttoDurableCanaryV1(table, List.of("new"), policy, seconds());
// In the host's control loop, until the phase is PROMOTED or ROLLED_BACK:
canary.tick(seconds());
```

The table does not store a rollout. After a restart of the host, a new table starts
on the first node's version again. `startOn` gives it other nodes before its first
message. `atto-deploy` with a store does that by itself, see below.

### Changing the versions of a running table

`addNode` gives a running table another node, with the same requirements as the
constructor. `removeNode` forgets one, and then the host may unload its code:

```java
table.addNode(newNode);
// Roll it out, for example with AttoDurableCanaryV1. Then, once per old node:
var removed = table.removeNode("old").join();
if (removed.status() != Status.OK) report(removed.reason());
```

A node stays, with status `BUSY`, while it owns a shard, is about to get one, or
still starts an actor. It also stays while there are saved actors that the other
versions can read only through its `downgrade to` block, which happens after a
rollout was taken back. Call `convertIdle` and try again.

### Keys that get no messages

They keep their old state, and the code must keep the migration block for it.
`convertIdle` converts them in steps. The host decides how fast, by when it
makes the next call:

```java
String after = null;
do {
    var step = table.convertIdle(after, 100).join();
    after = step.last();      // step.stopped(): keys whose state cannot be converted
} while (after != null);
```

Call it once the old version has ended, and when going back is no longer likely:
afterwards, every key needs the `downgrade to` block. When `check` reports only the
current version's state, older blocks can be deleted.

`AttoPostgresActorStoreV1` supports all of this. The older `PostgresDurableActorStore` refuses
to save a converted state and does not support `check`, `convertIdle` or `removeNode`.

## With atto deploy

`AttoDurableDeployTargetV1` lets an operator do all of this with
[`atto-deploy`](https://github.com/atto-lang/atto-deploy.rs) while the actors run.
The process opens a Unix socket that speaks the protocol of atto-source.llvm
([`docs/ATTO_DEPLOY_CONTROL_V1.md`](https://github.com/atto-lang/atto-source.llvm/blob/main/docs/ATTO_DEPLOY_CONTROL_V1.md)):

```java
var target = new AttoDurableDeployTargetV1(table, nodes, (path, sha256) -> nodesFor(path, sha256), node -> end(node));
try (var endpoint = AttoDeployEndpointV1.open(Path.of("/run/shop/deploy/ctl.sock"))) {
    endpoint.add("orders", "Order", target);
    while (running) endpoint.poll(100);    // on one control thread that runs no actors
}
```

```sh
export ATTO_DEPLOY_SOCKET=/run/shop/deploy/ctl.sock
atto-deploy stage  --cohort orders --image order-v2 --sha256 "$DIGEST"
atto-deploy canary --cohort orders --steps 1,10,50,100 --samples 500 --step-timeout 120
```

With `endpoint.trust(file)` it takes only signed versions, see
[SOURCE_ACTOR_HOT_UPGRADE_V1](../SOURCE_ACTOR_HOT_UPGRADE_V1.md#signed-versions).

- **The host loads the code.** `nodesFor` must check that the file has this
  SHA-256, and return nodes with names that the table does not use. What kind of
  file it is, is up to the host.
- **Polyglot contexts.** Only the thread that made a context may close it, and
  GraalVM can deadlock when one thread closes a context while another makes one.
  Let one thread of the host do both, in `nodesFor` and `end`.
- The members of the cohort are the shards, and a key never changes its shard. So
  all of a key's messages run on one version at a time, and `--key-argument` does
  not apply.
- `stage` runs the check described above, also for the messages that wait. A
  version that would stop an actor, or from which the actors could not come back,
  is refused with the reason.
- A shard moves once its running messages are saved. Taking the version back does
  not wait: what was running there runs again on the old version.
- After an abort or a rollback, state that the new version saved is converted back,
  a few actors at a time. Then its nodes are closed. If that cannot finish,
  `problem()` says why, and it is tried again every 30 seconds.
- The socket's folder must be private to the user of the process, and only that
  user can connect. Whoever can run programs as that user can deploy.
- `AttoDeployEndpointV1.openService("orders")` makes a socket that
  `atto-deploy inspect --service orders` finds, next to those of the other
  processes of the service.

**After a restart** the process continues on the promoted version if the endpoint
has a store. Call `keepPromoted` first, then `add`, and only then send messages or
call `resume`:

```java
endpoint.keepPromoted(Path.of("/var/lib/shop/deploy"), BUILD_COMMIT, 10_000, log::warn);
endpoint.add("orders", "Order", new AttoDurableDeployTargetV1(table, nodes, loader, closer));
```

- The stored version gets all shards before the first actor runs, also if several
  deploys lie between it and the built-in version. The built-in nodes then leave.
- If the table was used before `add`, or the stored version would stop more actors
  than the built-in one, the built-in one runs, and the host's log says so.
- If the process ends while a version is being tried, the next one starts on the version
  before, as after an abort. It also loads the tried version, which gets no traffic: the
  keys that it saved go on through its `downgrade to` block, and it is unloaded once all
  are converted. A crash between a promote and its record ends the same way. If that
  version cannot be loaded, the log says so, and keys that only it can read stop until it
  is staged again.
- Files, counted starts and damaged records: see
  [After a restart](../SOURCE_ACTOR_HOT_UPGRADE_V1.md#after-a-restart).

Without a store, and after a new build, the process runs the version it was built
with. So build the promoted version into the next program, or pass it as `newer` if
it has a `downgrade to` block. Otherwise the actors that it saved stop, with their
data unchanged.

## Several processes

Several processes on one machine can run one actor type on one file, and share its
shards. They may be Java and .NET processes, since the tables and rules are the same:

```java
var table = new AttoDurableKeyedActorsV1(store, ...).share("web-1", Duration.ofSeconds(10));
// again and again, for instance every 10 ms from the host's own timer:
table.shareShards();
```

- **Who runs a shard.** Each process gets the same number of shards, or one more. When one
  joins, the others give it some of theirs, each after its running messages. All processes
  need the same number of shards; `shareShards` refuses another one.
- **Messages.** Any process may accept a message for any key. The process that has the
  key's shard finds it in the file at its next `shareShards`.
- **A process that dies.** It counts as dead when it has not called `shareShards` for the
  time of its lease. Then the others take its shards and run the messages that wait there.
  A process that closes its table gives its shards back at once.
- **A process that was only slow** may still believe that it has a shard. That does no
  harm: a key is activated only if the process has the shard, in the same transaction, and
  activating raises the key's epoch, without which nothing is saved. An output can be
  delivered by both, with the same ID.
- **A key that stopped** is stopped only in the process where it did. When its shard moves,
  the next process tries it again.
- **Code.** Each process has its own nodes and its own deploys. A process with an older
  version cannot continue keys that a newer one saved, unless it was given the newer one.
  They stop there. A canary counts only the messages of its own process: if the shards that try
  the new version are in other processes, it ends without evidence and goes back.

SQLite lets one process write at a time. A process that stands still in the middle of a
write, for instance in a debugger, blocks all others until it goes on or ends. After 30
seconds their calls fail, and the keys that they were saving stop. While one stands
still in a read, the file's log (`-wal`) cannot be reset and grows with every message.

The tables are `durable_processes` and `durable_shards`. A table without `share` does not
look at them, so do not use both kinds on one file at the same time.

## Several machines

`AttoPostgresActorStoreV1` keeps the same tables in PostgreSQL 13 or later, so that the
processes that share the shards can run on different machines:

```java
var store = new AttoPostgresActorStoreV1(dataSource); // from your driver and connection pool
var table = new AttoDurableKeyedActorsV1(store, ...).share("machine-1/web-1", Duration.ofSeconds(10));
```

Everything above applies, with these differences:

- **The program brings the driver and the pool.** Each running call has one connection,
  so give the pool as many as the table has threads and shards, or calls wait for one.
 
- **Keys do not wait for each other.** Only writes to the same key do. Saves share no
  transaction; the server writes the commits of several connections together.
- **Times are the server's**, so the clocks of the machines may differ.
- **A lost connection or a restart of the server** is no failure. The call is tried again
  for 30 seconds, and finds out whether its commit had happened. After that it fails,
  and the key stops until `resume`, or until its shard moves.
- **A process that stands still in the middle of a write** loses it after 10 seconds, and
  the others go on.
- The constructor makes the tables `atto_durable_*` in the first schema of the
  connection's `search_path`. It refuses a server with `fsync` or `synchronous_commit` off,
  as an accepted message could be lost there.
- **Failover.** If a replica that lags behind becomes the primary, what it had not received is
  lost, also messages that were accepted. Use synchronous replication if that must not happen.
- Java only so far. All processes must use this class. Each process still has its own
  deploys, as described above.

## Storage

`SqliteDurableActorStore` keeps everything in one file, in WAL mode with
`synchronous=FULL`, and `fullfsync` for macOS. A message needs one save to
accept, one when it has run, and one per output delivered, and each save waits for the drive.
Saves that wait at the same moment share one transaction, up to 64 of them, so many keys
at once are much faster than one key. If one of them is refused, the others are still saved.
If the transaction itself fails, as with a full disk, all of them fail and none is saved.
A save holds its thread and its shard, so no more of them share than there are
threads and shards.

Payloads are dropped once a message is consumed or an output is acknowledged.
Their IDs stay for 7 days after the message was accepted, because they are what
recognizes a repeat. After that the same ID runs again. `table.remember(Duration)`
sets another time, and null keeps them for ever. An ID also stays until its message
has run and its outputs were acknowledged.

Old IDs are removed while the table accepts messages, 256 at a time, and a search
starts at most once an hour. There is no thread for it, so a table that accepts nothing
removes nothing. The table `durable_inbox_times` notes which message was the newest at
each search. A file that is older than this rule is therefore cleaned 7 days after its
first note. Owners that share a file should use the same time: the shortest one counts
for all. The older `PostgresDurableActorStore` does not remove IDs.

The table `durable_state_schemas` holds the fields and types of every state schema
that was saved, with a fingerprint for each enum. A conversion needs it, because the
saved bytes do not say what an enum's cases were. State with an enum that was saved
before this table existed can be converted once the version that saved it has run
again.

`PostgresDurableActorStore` is an older store with other tables. It implements only a part of
what this table needs and has not been tested with it. Use `AttoPostgresActorStoreV1`.

## Limits

- Messages and outputs are `int`, `double`, `bool` or `String`.
- State is what a hot-upgrade checkpoint supports: `int`, `bool` and `String`
  fields, and enums of them, declared directly in the actor. Methods may declare
  `using state.read` or `using state.write`. A `state { }` block cannot hold an enum
  yet.
- An enum whose cases changed is another type. Keep the old enum, give the new one
  another name, and convert the field in an `upgrade from` block. The order of the
  fields in a payload does not matter.
- Output from `on_start` is refused.
- Mail an actor sends straight to another actor is neither held back nor saved.
- Each shard keeps the actors of up to 256 idle keys in memory; `keepIdle` sets another
  number. Of more, it drops the one that was idle for longest. Its next message loads it
  again, which costs a write.

## Evidence

`AttoDurableKeyedActorsGuestTest` runs compiled Atto actors on a real SQLite file:
restart, order, move, takeover, a replaced owner that commits late, crashes,
storage failures before and after the commit, a waiting receive, and upgrades and
downgrades of saved state. One test kills the owning process with SIGKILL at
random moments, switches between two versions of the code on the way, and checks
that every accepted message was applied once and in order. Set `-Datto.durable.kills=N` for a
longer run and `-Datto.durable.seed=N` to repeat its timing choices.

`AttoDurableDeployGuestTest` changes the code of 48 actors under constant load
through the control socket, with the real command if `ATTO_DEPLOY` names one.

SIGKILL does not show what a power loss would do.

`AttoPostgresKeyedActorsGuestTest` runs the tests of this table on PostgreSQL, and one in which
processes on one server are killed, stand still and lose their connections. It needs a database:

```bash
mvn test -Dtest=AttoPostgresKeyedActorsGuestTest -Datto.durable.kills=40 \
  "-Datto.postgres=jdbc:postgresql://localhost/test?user=test" \
  "-Datto.postgres.crash=docker kill -s KILL pg; docker start pg; until docker exec pg pg_isready; do sleep 0.1; done"
```

The last option is optional. It also crashes the server, and has to wait until the server is back.
Without `atto.postgres` these tests are skipped.
