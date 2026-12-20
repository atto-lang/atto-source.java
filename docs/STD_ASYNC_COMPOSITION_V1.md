# std.async composition v1 (Java reference runtime)

Status: **Implemented (source), tested** in this backend
(`StdAsyncCompositionTest`). Cross-backend parity has NOT_EXECUTED status.
Design references: atto-spec#905, atto-spec#907 (`proposals/std-async-composability-v1.md`),
atto-platform-conformance#2327/#2328, `FUTURE_TASK_COMPOSITION_V1.md`.

The guest `Future` namespace already had `all`, `race` and `first`. This adds the
missing settle/any operations and the first **owned, bounded** orchestration
(caolan/async `mapLimit`/`parallelLimit`, Vert.x `Future.join`, Akka
`mapAsync(parallelism)`).

## Two kinds of operation

| Kind | Operations | Owns the work? | Cancels inputs? |
| --- | --- | --- | --- |
| Observe started Futures | `all`, `race`, `all_settled`, `any` | No | Never |
| Start lazy work | `first`*, `map_limit`, `parallel_limit` | Yes | Its own children |

\* `first` cancels losing `task { }` handles only.

Passing a started Future where lazy work is required is rejected:
`Future.parallel_limit([one()], 1)` fails because `one()` is already running.

## Observation

```atto
val outcomes = await Future.all_settled([fetch(a), fetch(b), job]);
// [Ok(v), Err(Error{message=...}), Err(#cancelled)]
val fastest_ok = await Future.any([mirror1(), mirror2()]);
```

- `all_settled(fs)`: each input becomes the `Result` that `trap await f` would
  produce, in input order. Use it to observe async failures as values;
  `trap await` itself is not yet admitted.
  - `Err(#cancelled)` only when the runtime authenticated the cancellation. A
    thrown error that happens to be named cancellation stays an ordinary `Err`.
  - A panic or other failure that `trap` would not convert (authority,
    timeout, host fault) is never settled. It fails the aggregate immediately.
  - Empty input gives `[]`.
- `any(fs)`: first success wins. The aggregate skips ordinary failures and
  cancellations, but a panic fails it at once. If every input is cancelled, the
  aggregate is cancelled. Otherwise, when every input fails, it fails with an
  ordinary, settleable error ("none of N futures succeeded (F failed, C
  cancelled)"). Empty input is rejected.

## Bounded orchestration

```atto
val pages = await Future.map_limit(urls, 4, fetch);        // fetch: async fnc or fnc
val done  = await Future.parallel_limit([step_a, step_b], 2); // zero-arg callables
```

- `limit` must be an `int` of at least 1. A larger limit than the input size is
  allowed.
- At most `limit` children are active at once, and results keep input order.
  `void` results are `null` slots.
- The runtime calls each worker on its own child task's first turn, never on
  the coordinator or a producer thread.
- The first failure stops admission. The operation cancels admitted siblings
  and reports the earliest-index genuine failure.
- `await` returns only after every admitted child has physically retired: its
  defers have run and its guards are released. Code after `await` never
  overlaps leftover work it started.
- Cancelling the tracked task that called `map_limit`, or the returned Future,
  cancels the whole operation.
- The operation is not yet admitted inside actor turns. It fails closed with a
  diagnostic there.

### Known gap: async fnc workers are not cancelled

A worker that returns a `task { }` handle is owned by its child task, so the
operation cancels it. A worker that is an `async fnc` returns a Future that
the runtime starts as an untracked task. Cancelling the child stops waiting
for it, but the callee keeps running. The same thing happens with plain
`await f()` inside a cancelled task today, so this is a runtime-wide gap. The
concurrency bound still holds, because nothing is admitted after the failure.
Use `task { }` workers when work must be cancellable. Closing the gap means
propagating cancellation into awaited `async fnc` callees.

## Mapping to the conformance plan (atto-platform-conformance#2328)

| ID | Covered by |
| --- | --- |
| A02 all_settled with failure | `allSettledReportsEveryInputInInputOrder` |
| A03 parallel_limit peak active <= limit | `mapLimitPreservesInputOrderAndNeverExceedsTheLimit` (peak == 2) |
| A04 map_limit ordered output | same test, out-of-order completion |
| A05 invalid limit | `mapLimitRejectsANonPositiveLimit` |
| A08/A18 cancellation and cleanup | `mapLimitFailFast...`, `cancellingTheParentTaskUnwindsEveryAdmittedChild` |

### Runtime-only qualification

Run the JUnit test AsyncPrimitiveTest or launch dev.oreslang.runtime.AsyncPrimitiveProbe
from compiled test and production classes with dependencies, adding
`-XX:+UnlockExperimentalVMOptions -XX:+UseEpsilonGC -Xms128m -Xmx128m` for
a finite no-collection smoke test. Includes 1 and 4 scheduler workers, a
physically held child during direct result cancellation, bounded admission,
10,000 waiter withdrawals and 200 competing publish/cancel schedules.

AsyncPrimitives is package-private. Join drives two lazy stackless branches
on the caller, with failFast selecting try_join. A branch must retire before
returning true or throwing. The driver owns wake delivery and must keep
polling through cleanup. The once-cell scheduler adapter must use unique
domain and task identities, invalidate on restart, and deliver retirement
only after initializer cleanup. This prototype accepts non-null payloads.
The immutable waiter snapshot costs O(n) per change. TaskGroup delegates
retirement to TaskScope. OneShot grants one receipt. Guest effect checks,
affine use, actor capability validation, and lowering of these new helpers
remain outstanding. These host tests cannot certify guest execution or AOT.
