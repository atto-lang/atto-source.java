# Checking actors against the supervisor state machines

With `-Datto.actor.boundary=true` the runtime checks the life of every actor while it
runs. The rules are the
[shared state machines](https://github.com/atto-lang/atto-common-source/tree/main/contracts/v1/supervisor-boundary)
of a supervisor and its child: when an actor starts, takes messages, waits, stops, fails,
restarts and changes its code. At the first step that they do not allow, the process says
what happened and halts with exit code 134:

```text
atto: actor actor-7 Bank: `child.SWITCH_OK` cannot happen here: child=LIVE_UPGRADING_DRAINING_SUSPENDED slot=PRESENT_RUNNING_UPGRADING open=1
atto: before that: slot.SPAWN child.INIT_OK slot.READY child.MAIL child.SUSPEND slot.PROMOTE child.UPGRADE
```

The check is for tests, and off otherwise. It decides nothing. An actor that its
host supervisor replaces counts as one life, and its successor as another.

```sh
mvn test -DargLine=-Datto.actor.boundary=true -Dtest='SourceActor*Test,ProgramActor*Test'
```

The runtime is the supervisor of these actors, so:

| In the machines | In `ActorRuntime` |
|---|---|
| `STOP` of the child | admission is sealed: `stop!`, a graceful stop, or the program drains. Mail that it has is still handled, and a failure meanwhile restarts it |
| `STOP` of the slot | the actor is terminated, its `tear_down` begins, or the program ends. It does not restart |
| `INIT_OK` | `init` and `on_start` are done, also when `on_start` waits |
| `MAIL` | a receive begins |
| `SUSPEND`, `RESUME` | a receive waits and goes on |
| `PROMOTE`, `UPGRADE` | an upgrade waits for the actor, and the mail that only the present code can read is handled |
| `DRAIN_CANCEL`, `DRAIN_TIMEOUT` | the deadline of that upgrade has passed |
| `FAILED` with `BUDGET` | the actor restarts, or goes back to what it was before an upgrade |
| `FAILED` with `EXHAUSTED` | the actor ends with its failure |

Turns that an actor still has while it stops or after a failure count as settling what it owns.

`AttoSupervisorBoundaryV1.java` is generated from the shared table:

```sh
cargo run --release --locked --manifest-path tools/supervisor-boundary/Cargo.toml -- \
  --java contracts/v1/supervisor-boundary/boundary-machine-v1.tsv   # in atto-common-source
```

With `-Datto.actor.boundary.rules=FILE` a process adds the rules that it went through to
that file when it ends.

atto-source.llvm has the [same check](https://github.com/atto-lang/atto-source.llvm/blob/main/docs/ACTOR_BOUNDARY_CHECK_V1.md)
for native programs. `SupervisorLifecycleFsm` is something else: how a supervisor shuts down
its tree.
