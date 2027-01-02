# Declarative supervisor recovery on Java

This opt-in host API links a supervisor unit to previously loaded Atto actor
types. The ordinary program parser continues to reject supervisor definitions.
The linker accepts a closed startup declaration. It never evaluates arbitrary
guest code or looks up classes by reflection.

```atto
define supervisor Service as
    policy{
        strategy: #rest_for_one,
        max_restarts: 3,
        within_ms: 10000
    }

    async on_start() -> void {
        await self.spawn_actor(Store(), restart: #permanent);
        await self.spawn_actor(Worker(), restart: #transient);
    }
end
```

The embedding application supplies a trusted map of permitted actor names to
their linked executors, a shared actor isolation policy, and a fresh observation
handle. Give each live supervisor its own handle.

```java
var children = new SupervisorStrategy.Children();
var factory = DeclarativeSupervisor.link(source, allowed, isolation, children);
var root = runtime.spawnShared(isolation, factory);
```

The loader accepts one policy followed by one startup block with 1–256
distinct child types. It requires explicit restart modes, zero-argument
constructors and semicolons on the child declarations. Source is bounded at
65,536 UTF-16 units. The runtime accepts 0–4096 restarts per positive
millisecond window representable in signed nanoseconds. Zero escalates the
first failure that would otherwise restart a child. A temporary child stops
without consuming budget. An entire restart span consumes one admission.

Startup statements become ordered child registrations in the existing
SupervisorStrategy. The host requests readiness on each child. It does not
await each child's READY before registering the next one. Callers must
observe each child's ready future before assuming the service is initialized.
General suspending hooks, nested supervisor declarations, arbitrary constructor
data, custom decisions, and delayed retry scheduling are outside this profile.

## Replay

The directory `src/test/resources/supervisor-recovery-v1` is a byte-for-byte
snapshot of `fixtures/supervision/recovery-v1` in atto-platform-conformance
commit `50582ffad380bab8553b0eb244617710ed379f52`. Compare those directories
with `diff -ru` when updating the vectors. Run the following from this checkout.

```sh
mvn -Dtest=DeclarativeSupervisorTest,SupervisorStrategyTest,SupervisorRestartWindowTest test
```

Each trace starts real linked actors, injects a guest division failure and
checks replacement identity, stale references, outputs, counts, escalation,
and memory retirement. An injected monotonic clock controls budget decisions.
Wall time bounds the test waits only.
