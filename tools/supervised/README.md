# Static JVM supervised actor profile

Run `tools/supervised/run.sh tools/supervised/siblings.atto` with Python 3
and a Java 21+ JDK. Pass the adapter's absolute path to the shared
atto-platform-conformance fixtures/supervised-actor-v1/check.sh to run
the executable cross-compiler cases. The compiler emits Java source on
stdout. The adapter uses javac and executes the compiled main class.

This extension of the static actor pilot accepts one named actor type,
one to eight siblings, an explicit workers owner, a checked nonnegative
i64 increment and one owned scalar mailbox per child. The supervisor
reserves a terminal slot for each child before registration. The receive
gate and logical quota close before the next sibling consumes a reply.
The supervisor validates generation on terminal consumption. Bare spawn
and duplicate or unknown supervisor selections are rejected.

This measures a synchronous JVM fast path. It does not exercise Truffle,
Native Image, overlapping receives or physical heap metering. The prior
static compiler entry and checked exporter retain their own contracts.

## Hosted child budget

The launcher reads `ATTO_WORKERS_MAX_CHILDREN` before starting the group.
An absent setting retains the profile's existing bounds. Accept one ASCII
digit from 1 through 8. A malformed setting yields `E_SPAWN_POLICY` and
excess children yield `E_SPAWN_QUOTA`, both with exit 1 before readiness.
A serial counter consumes one slot across all turns. This policy cannot
increase compiler limits or supply a missing supervisor.

This is hosted behavior. Environment access, output and scheduling stay
outside portable core and alloc. No guest environment capability is granted.

## Direct compiled execution

From the Java checkout with JDK 25 and Maven, build once and run the
shared output corpus using the production compiler and actor scheduler.

```sh
mvn -B -ntp -DskipTests compile dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
tools/supervised/run-direct.sh tools/supervised/siblings.atto
../atto-platform-conformance/fixtures/supervised-actor-v1/check-outputs.sh "$PWD/tools/supervised/run-direct.sh"
```

The direct adapter runs each emitted main in a separate JVM without the
compiler dependencies. Explicit worker admission and mailbox limits use
the VM's policy, including `ATTO_WORKERS_MAX_CHILDREN`. The compiled actor
ABI currently requires outputs of the same scalar type as the inbox.
Use positional arguments for `init`. The adapter emits the program's own
stdout and no synthetic lifecycle events.
