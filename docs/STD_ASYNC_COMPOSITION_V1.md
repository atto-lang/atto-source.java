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
val pages = await Future.map_limit(urls, 4, fetch);        // fetch: susp fnc or fnc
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

### Owned suspending callees

A directly invoked suspending worker runs under its owning child. Cancellation
must reach that callee and finish its cleanup before retirement. The parent
cancellation and suspending callee fixtures check this path. Stored external
Futures still need independent ownership proof before cancellation.

## Channel stage

`Future.map_limit(input: Channel<T>, limit, worker, output: Channel<U>): Future<int>`
is a streaming pipeline stage, like Pekko `mapAsync(parallelism)`:

- It reads `input` lazily and keeps at most `limit` worker children in flight.
- It writes results to `output` in input order and awaits each write. A slow
  consumer backpressures the stage, and a full stage stops reading, so the
  producer is backpressured too: at most `limit` items plus `output`'s capacity
  are ever taken.
- When `input` is closed and drained and every child has retired, it closes
  `output` and resolves with the item count. Stages chain:
  `a -> map_limit -> b -> map_limit -> c`.
- The first worker failure, or cancellation, stops reading, cancels in-flight
  children, waits for them to retire, closes `output`, then fails or cancels.
  An item already read is dropped (at-most-once).
- `await Future.map_limit(input, ...)` owns the stage: cancelling the
  awaiting task retires the stage and closes `output` before `get_done`. A
  stage stored and awaited later is only cancellation-linked; see the open
  question on atto-spec#935.
- To read a stage's output until it ends, use a Stream (below). `readch` and
  `try readch` still raise on a closed, drained channel.

## Streams

```atto
val it = Stream.from_ch(output).async_iter();
for await const v of it {
  process(v);
}
```

- `Stream.from_ch(ch): Stream<T>` is a view, not a buffer. Nothing is read until
  it is pulled, so channel backpressure is unchanged.
- `async_iter(): AsyncIterator<T>` takes the exclusive read lease. A second call
  fails with `E_STREAM_LEASE` until the first iterator is closed.
- `next(): Future<IteratorResult<T>>` has `.done` and `.value`. An item that is
  `None` is data, never the end. Overlapping pulls fail with `E_CONCURRENT_PULL`.
- Closing the iterator, leaving `for await` early or cancelling the reader
  cancels only the pending read. The borrowed channel stays open.
- An iterator cannot be captured by another task. Pass the channel instead.
- The lease covers one Stream value. Direct `readch` calls, or a second Stream
  over the same channel, compete for items.

### Operators

```atto
val total = await Stream.from_ch(ch)
    .filter(|int x| -> x > 0)
    .map(|int x| -> x * 2)
    .take(100)
    .fold(0, |int acc, int x| -> acc + x);
```

| Operator | Result | Notes |
| --- | --- | --- |
| `map(f)`, `filter(p)` | `Stream` | One callback per item it inspects |
| `take(n)`, `skip(n)` | `Stream` | `take` never pulls past `n` |
| `flat_map(f)` | `Stream` | `f` returns a `Stream` or `AsyncIterator`; one layer, in order |
| `fold(init, f)` | `Future<A>` | Sequential |
| `collect(max_items)` | `Future<Result<List<T>, E>>` | Too many items is an `Err`, never a cut-off list |

- Adapters are lazy: nothing is read and no callback runs before the first pull.
- All stages run in one cancellable task per pull, with at most one item in transit.
- Callbacks must be synchronous. For asynchronous work use the `map_limit` stage.
- A callback failure is sticky until the iterator is closed. `fold` and `collect`
  close the source before they settle, and fail if a callback fails.
- Derived Streams share the source's single read lease.
- Pipelines with operators are rejected inside actor turns. A plain
  `async_iter()` is not.
- `collect(max_items=n)` is not accepted yet: this backend has no named arguments
  for built-in calls.

### Combining Streams

```atto
val events = Stream.merge([Stream.from_ch(clicks), Stream.from_ch(keys)]);
val rows = Stream.zip(Stream.from_ch(ids), Stream.from_ch(names));   // Stream<(int, string)>
```

- `Stream.merge([a, b, ...])` takes 1 to 64 Streams of one element type and yields
  whichever is ready, rotating so that no ready source starves. It ends when all
  sources end.
- `Stream.zip(a, b, ...)` takes 2 to 64 Streams and yields tuples. It pulls left to
  right, one source at a time, and ends with the shortest.
- A failure in any source fails the combined Stream.
- While it waits, `merge` keeps one pull open per source, so it can hold up to one
  item per source. Closing it then drops those items.
- When `zip` ends or closes partway through a row, the items already taken for that
  row are dropped.
- Cancelling the consumer revokes the open pulls. The channels stay open.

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
