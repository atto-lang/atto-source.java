# Declarative supervisor recovery on Java

Ordinary Java evaluation accepts local supervisors interleaved with actors
and routines. The compiler checks the full tree before initialization. After
module initialization the evaluator binds the local actor code and waits for
the root READY before main. Both shared memory and actor spawn permissions
are required. Each code unit can declare one tree. Imports, public supervisor
exports, nonlocal children and arbitrary startup expressions are unsupported.

Child spawns can pass up to 64 signed decimal integer literals to a matching
actor `init` hook. For example, `await self.spawn_actor(Worker(42), restart: #permanent);`
requires a single int parameter. Each incarnation gets the same immutable
argument values. Nested supervisors take no arguments.

The following tree assumes local Worker and Sink actors with explicit
`receive(ActorMail<T> m)` handlers.

```atto
define supervisor Workers as
    policy{strategy: #one_for_one, max_restarts: 1, within_ms: 10000}
    async on_start() -> void {
        await self.spawn_actor(Worker(), restart: #permanent);
    }
    on_panic(ActorFailure f) -> Decision {
        if (f.kind == #failure) { return #escalate; }
        return #default;
    }
end

define supervisor Service as
    policy{strategy: #rest_for_one, max_restarts: 3, within_ms: 10000}
    async on_start() -> void {
        await self.spawn_supervisor(Workers(), restart: #permanent);
        await self.spawn_actor(Sink(), restart: #transient);
    }
end
```

## Separate host linking

The older `OresCompiler.compileSupervised(source)` API accepts ordinary code
followed by a supervisor suffix and zero-argument child spawns.
The host loads `unit.actorSource()` in its language context and supplies
a trusted map from permitted actor names to the linked executors for that
source. Compilation does not spawn anything. Link once per live tree with
a fresh observation handle and a shared isolation policy.

```java
var unit = OresCompiler.compileSupervised(source);
// Load unit.actorSource() and assemble allowed in the embedding application.
var children = new SupervisorStrategy.Children();
var factory = unit.supervision().link(allowed, isolation, children,
        Duration.ofMillis(25), Duration.ofSeconds(1));
var root = runtime.spawnShared(isolation, factory);
var ready = root.ready();
```

For separately loaded actor types, `DeclarativeSupervisor.compile(tree)`
accepts the supervisor suffix alone. The existing convenience method
`DeclarativeSupervisor.link(tree, allowed, isolation, children)` uses
immediate recovery. The host is responsible for authorizing those bindings.

## Startup and recovery

- The supervisor registers each child on its own CONTROL turn after the
  preceding child reaches READY. The root becomes ready after the entire tree.
  A failed initializer aborts the remaining registrations and fails the
  supervisor. The same barrier applies to replacement groups. No carrier
  waits on a child future.
- Each supervisor owns one restart window. A selected span costs one restart.
  A zero budget escalates the first eligible restart. Temporary children
  stop without a charge. A parent handles a failed nested supervisor as one
  direct child. Use `children.nested("Workers")` to inspect its children.
- The optional panic hook permits one return or one equality test on
  `f.kind` against `#failure` or `#quota_exceeded` with a required fallback
  return. Decisions are `#default`, `#stop` and `#escalate`. Stopping or
  escalating consumes no local restart credit. Host fatal errors and
  incomplete cleanup bypass this choice. Arbitrary guest hooks are unsupported.
- The host sets a base delay and cap between zero and one day. A zero base
  disables delay. Otherwise delays double up to the cap and reset after a
  quiet policy window. Overlapping admissions share the latest deadline.
  A monotonic timer wakes the supervisor to recheck readiness and retirement.
  Shutdown cancels the timer. A timer callback cannot create a child.

The separately loaded supervisor suffix is limited to 65,536 UTF-16 units. It requires one
connected acyclic tree up to 32 supervisors deep. Each declaration has one
brace-delimited policy and a startup block with 1–256 distinct child names,
explicit restart modes and zero-argument spawns. A supervisor has one owner
unless it is the root. The budget accepts 0–4096 restarts per positive
millisecond window representable in signed nanoseconds.

## Replay

The directory `src/test/resources/supervisor-recovery-v1` matches
`fixtures/supervision/recovery-v1` at atto-platform-conformance commit
`2717c833c40c77482de8c0275012428e6b5421b8`. Compare with `diff -ru`
when updating the vectors. Run the following from this checkout.

```sh
mvn -Dtest=NativeSupervisorTest,SupervisorRetryClockTest,DeclarativeSupervisorTest,SupervisorStrategyTest,SupervisorRestartWindowTest test
```

Guest traces inject a division failure and check replacement identity,
stale references, outputs, restart counts, escalation and memory retirement.
The budget boundary tests inject a monotonic clock. Integration tests use
the runtime timer. SupervisorRetryClockTest advances a manual clock past
signed wrap, releases a cancelled callback one nanosecond before the new
deadline and checks the exact deadline and post-stop behavior. Latches
hold initial and replacement children before READY. The dispatcher test
checks an expired wait against both a held carrier and a terminated one.

## Ordered shutdown

An actor may declare a synchronous zero-argument `on_stop() -> void` or
`tear_down() -> void`. Both names select the same lifecycle hook. Declaring
both fails admission. Replacements execute startup again with the original
arguments. The supervisor's panic hook handles a terminal failure only while
the tree is running.

The linked executable drains the tree on exit. Embedded hosts can cast the
linked unit to `DeclarativeSupervisor.Owner` and call
`supervision().orElseThrow().shutdown(Duration.ofSeconds(5))` outside actor
and scheduler turns. This seals admission across the subtree, drains accepted
messages and retires descendants before parents in reverse sibling order.
The host waits for physical retirement. A timeout leaves the tree sealed
and reports incomplete shutdown. A host can retry the join. A failed hook
surfaces as a failed shutdown. General context close remains a cancellation
path. No new force-kill authority is granted.
