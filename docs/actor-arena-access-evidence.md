# Java/GraalVM actor arena observed access evidence v1

This is a host-side, **test-only** diagnostic for the ActorNativeArena
work in PR #1822. It does not assert that full Oreslang programs, arbitrary
object layouts, collections, continuations, or FFI allocations are instrumented.

`enableAccessEvidence(capacity)` is package-private and allowed before
the arena's first native allocation. Capacity must be 1..65536. The
recorder allocates primitive parallel arrays up front, and records no
managed object per access. When disabled it does nothing.

Successful Region byte, long and double reads/writes, approved immutable
ReadOnlyLease reads, and scalar slab read/write helpers generate one record
with an actor-relative offset, width and read/write mode. Neither native
memory pointers nor guest field values appear in the log. Failed checks
do not append success records.

`accessEvidenceSnapshot()` creates an immutable list for inspection
while synchronized on the arena. Exhaustion increments a sticky dropped
count; dropped>0 disqualifies complete evidence. Recorder buffers are wiped
and detached during physical arena close.

Recorder snapshots include a nonzero **JVM class-loader-local scope ID**. These
IDs separate instances of one loaded recorder class, but can repeat across
independent class loaders, processes, GraalVM isolates, or hot reloads. The
trusted runner must bind them to verified run/process/isolate/class-loader
and actor-incarnation identities before comparing allocations. Direct text payload reads and writes now produce one logical byte-span
record for nonempty strings, in addition to scalar slab accesses. The collector
still lacks complete guest memory and scheduler coverage.

The proposed shared admission contract is
[oreslang-test CLI PR #6](https://github.com/ores-truffle-oreslang/oreslang-test.cli/pull/6)
(`docs/RACE_EVIDENCE_V1.md`). Do not treat `completeBuffer()` as runtime
coverage certification.

## Strict limitations

* Region/slot access evidence is **not** full compiler/runtime coverage.
  Dense strided kernels, native collection paths bypassing these helpers,
  external IO and other direct native accesses remain outside the recorder.
  Nonempty text payloads use one logical span rather than per-character events.
* The record does not yet identify the actor incarnation, logical task,
  scheduling edge, or physical execution segment. Actor-relative offsets
  must be combined with trusted actor/arena identities by the host, never
  compared across arenas as global addresses.
* No authentication, source/compiler SHA, event handoff, or synthetic guest
  trace prevention is provided here.
* Actor isolation prevents many invalid accesses but does not prove race
  freedom for allowed shared memory, concurrent actors, or stale state
  across suspension.
* The arrays and snapshot objects live on the host JVM heap in test mode;
  they are not guest state and must not be used as a near-zero-GC benchmark.

These are supporting hooks for a later trusted race evidence protocol.
A quiet or completeBuffer() result is not a `oreslang test --race` PASS.

## Verification

`ActorArenaAccessEvidenceTest` exercises the actual native Region and
lease entry points, offset identities, failed-write exclusions, bounded
snapshots and sticky overflow. Exact branch-head JDK25/GraalVM native tests,
Maven verify, Native Image, and independent review are still mandatory.

Current-parent reconciliation preserves the newer slab lookup, ownership and lease barriers, capability cleanup, and native offset allocation. Byte lease reads use the same observation contract. Scope exhaustion fails permanently rather than wrapping, and dropped-event counts saturate without throwing after a successful native operation. No integrated runtime qualification is claimed.
