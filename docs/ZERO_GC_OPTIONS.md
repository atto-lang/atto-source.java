# Java backend: zero-GC execution options

Owner-directed design target; not an implementation claim.

| Mode | Host GC | Guest AOT |
| --- | --- | --- |
| HotSpot/Graal JIT with conventional collector | Automatic | Not implied |
| HotSpot Epsilon | No collection | Not implied |
| Native Image Serial/G1 (where available) | Automatic | Must prove separately |
| Native Image Epsilon | No Java heap collection | Must prove separately |

HotSpot example (host flags, not an attoc CLI contract):
```sh
java -XX:+UnlockExperimentalVMOptions -XX:+UseEpsilonGC -Xms256m -Xmx2g -jar app.jar
```
Native Image example (GraalVM 21.2+; qualify exact distribution/target):
```sh
native-image --gc=epsilon --no-fallback -jar app.jar -o app
./app -Xmx2g
```
Verify build output identifies Epsilon. Epsilon never reclaims managed objects; exhaustion is fatal or an OOM outcome, not a collection opportunity. System.gc is not a way to reclaim Epsilon allocations; conventional collectors may run automatically. Xmx is managed heap capacity, not total process capacity. Reserve/commit behavior is runtime-specific.

P0: guest zero tracing-GC using explicit native allocation and compiler ownership/drop. Investigate FFM arenas on supported JDKs and Native Image UnmanagedMemory or native allocator bindings; verify target support and wrapper allocation behavior. Separate long-lived external regions, private heaps, scratch arenas and continuation storage. Audit boxing, closures, exceptions, strings, collections, logging, FFI wrappers, scheduler and message envelopes. Reuse preallocated metadata; strict process zero-GC requires bounded cumulative host allocation over the claimed lifetime, not merely bounded live objects. Native Image Epsilon is the preferred strict AOT investigation, not evidence that guest AOT is already implemented. P1: compare Epsilon against conventional collectors and instrument steady-state host allocations.

Upstream: [JEP 318](https://openjdk.org/jeps/318), [Native Image memory management](https://www.graalvm.org/jdk25.6/reference-manual/native-image/optimizations-and-performance/MemoryManagement/), [build options](https://www.graalvm.org/latest/reference-manual/native-image/overview/Options/). Related legacy implementation [#2590](https://github.com/ores-truffle-oreslang/oreslang-source.java/pull/2590) requires semantic reconciliation before implementation or merge; this document does not duplicate its code.

## Shared Atto contract

See [atto-spec chapter 24](https://github.com/atto-lang/atto-spec/blob/main/spec/24-aot-zero-gc-controlled-dynamism.md), [chapter 27](https://github.com/atto-lang/atto-spec/blob/main/spec/27-actor-heaps-stacks-and-hot-upgrade.md) and proposed [elastic process memory amendment #924](https://github.com/atto-lang/atto-spec/pull/924). Preserve 4 GiB private actor heap addressability and uint32 actor-relative offsets; larger exclusive/shared external regions require checked capabilities and 64-bit logical lengths/offsets or segmentation. Target 108 GiB simultaneously live, touched aggregate guest memory on a provisioned host, not a maximum. Count shared backing once, enforce actor/tenant/process quotas, account for native and host overhead, check overflow, roll back failed admissions, reclaim deterministically while actors live, and retire only after loans/pins quiesce. No raw address transfer. No tracing GC does not mean no allocation, leak freedom or hard real time.

## Qualification gates (NOT_EXECUTED)

P0: compile canonical .atto guests with attoc where available; inspect generated artifacts and reject unsupported strict modes before output, with no interpreter/JIT fallback in sealed full guest AOT. Host AOT alone is insufficient. Test single- and multi-thread modes, state churn, private heap boundary, external accesses beyond 4 GiB, 108 GiB aggregate touched data, quota/OOM failure injection, ownership/drop/cancellation/pin races, shared backing accounting and checkpoint/migration. Measure host cumulative allocations, live guest bytes, reserved/committed/resident memory and GC events independently. Prove bounded allocation and exactly-once reclamation; run long soak tests and negative controls that intentionally allocate managed objects. Record exact source/compiler/runtime/fixture SHA, toolchain, target, build flags, artifact hash and actual executed steps. Zero-step CI is NOT_EXECUTED. Report unsupported configurations explicitly. No backend support is certified by this document.
