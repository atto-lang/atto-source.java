# Backend-owned Atto library policy slice

This repository (atto-source.java) owns its own native `.atto` source.
No dependency on `atto-common-source` is required to build these modules,
and no byte-for-byte source identity with other compilers is mandated.

## Layer boundaries

- `stdlib/core/byte_budget.atto` is freestanding, pure and allocation-free.
- `stdlib/alloc/capacity_plan.atto` is a pure policy helper for an explicit
  allocator. Actual allocation and ownership are NOT implemented by this file.
- `stdlib/alloc/arena_plan.atto` adds overflow-safe reservation and conservative
  rewind/tail-release/close/generation policy. A trusted runtime must enforce
  true ownership, live-loan state, alignment, destructor completion, scrubbing
  and actor incarnation. No heap or arena allocator is exposed by this file.
- `stdlib/std/stream_watermarks.atto` provides stream backpressure decisions.
  Channel admission, actor scheduling, permission checks and I/O are still
  enforced by the runtime.

All public function names are snake_case. Signed byte counts must be nonnegative.
For invalid inputs, predicate functions fail closed, `bytes_left` returns -1,
and `next_capacity` returns -1. Max budgets are inclusive. Growth uses a
backend-local initial capacity floor of 8 items; this value may vary
across compilers without changing safe ownership or streaming contracts.

`arena_can_close` checks only supplied counters; it is **not** a free,
reclamation, destructor, or actor-quiescence authorization. The Java runtime
must authenticate counters and enforce stronger actor-lifecycle gates.

## Verification state

`contracts/atto-library-policy-v1.json` records 23 proposed behavior cases.
`contracts/atto-arena-policy-v1.json` pins 38 additional arena-policy vectors,
including exact i64 boundaries encoded as decimal strings, and its Git blob.
The source-only interpreter gate can be run with:

```sh
node --test tests/atto-arena-policy-source.test.mjs
```

It deliberately accepts only straight-line arithmetic Atto statements. A pass
proves the pinned policy source against those vectors, **not** native guest
compilation, heap allocation, memory-safe destruction or backend parity.
These are source-only fixtures, **not evidence of compiler guest execution**.
Integration requires verified native Atto parsing, local import resolution,
guest execution, and platform/AOT tests before claiming implemented library
availability. An accepted policy decision never authorizes memory or I/O.

Do not turn these `.atto` implementations into Java/C#/C++/JS runtime bodies.
Backends may expose minimal, sealed low-level primitives, and future language
libraries should use those primitives from native Atto code.

## Local stdin Flow and Rx

The compiler admits the bounded source profile of `std.flow` and `std.rx`
through explicit named namespace imports. The source contracts follow
`atto-spec/spec/23-pull-push-and-lazy-collections.md` and
`atto-spec/language/iterator-stream-lazy-v1.md`; the one-credit terminal
protocol is also exercised by `atto-common-source/contracts/v1/reactive-credit-stream.v1.json`.

- `flow.Flow.from_stream(stdio.in.stream(), capacity: 1, max_bytes: N)`
  constructs a cold descriptor. The fixed local descriptor's immediately
  following `subscribe()` creates an exclusive subscription to the admitted
  stdin cursor. `N` is a literal integer in `1..65536`. `request(1)` returns a
  checked result and cannot duplicate outstanding demand. Directly awaited
  `next()` consumes one credit, returning `Result<Option<String>, IoError>`.
  Empty strings are data, EOF is `None`, and a quota or I/O failure is sticky.
  Directly awaited `close()` retires the lease and the owner's registered
  cleanup releases it on ordinary errors or cancellation.
- `rx.Observable.from_ch(stdio.in, strategy: #reliable, capacity: 1,
  max_bytes: N)` is cold. The fixed local chain can use typed `map`, `filter`
  and `concat_map_async(..., max_in_flight: 1)` callbacks. Its directly awaited
  `write_to(stdio.out, demand: 1, flush_on_complete: true)` terminal owns the
  same checked Flow subscription, admits one item after the previous callback
  and output admission, writes raw text, and awaits the physical stdout flush.

These source profiles use checked local compiler lowering, the normal type
and ownership analysis, and the existing source task scheduler. Lease and
read cleanup run in the owning source task. No dedicated input worker or
unbounded reactive queue is introduced. General first-class Flow/Observable
objects, retained pull futures, arbitrary channel adapters, multicast and
competing consumers require additional proofs; unsupported source shapes fail
admission rather than silently dropping or duplicating demand.
