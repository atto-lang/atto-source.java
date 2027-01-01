# std.async composition v1 (Java reference runtime)

The operations that combine Futures are library code, written once in Atto and
shared by every backend: [`stdlib/std/future.atto`](https://github.com/atto-lang/atto-common-source/blob/main/stdlib/std/future.atto)
in atto-common-source. This repository carries a pinned copy and no second
implementation. Change the shared file, never a backend.

```atto
import module future from "atto.std/future";

val outcomes = await future.all_settled([fetch(a), fetch(b)]);
val fastest = await future.any([mirror1(), mirror2()]);
val pages = await future.map_limit(urls, 4, fetch);
val done = await future.parallel_limit([step_a, step_b], 2);
val stage = future.map_limit(input, 4, work, output);   // channel to channel
```

The contract is atto-spec `language/std-async-composition-v1.md`, and the header
of the shared file says what each operation owns.

## What this backend supplies

- `Future.all`, `Future.race`, `Future.first` and `Future.settle`. `settle` reports
  how one Future ended: `Ok(value)`, `Err(error)` or `Err(#cancelled)`. A panic is
  never settled.
- `task`, `task scope`, channels, `defer`, and `Sendable<fnc(...) -> U>` slots.
- Typed calls to generic functions of an imported module.

Calling `Future.all_settled`, `Future.any`, `Future.map_limit` or
`Future.parallel_limit` is a compile error that names the module to import.

## Moving from the old built-in operations

- A worker returns its value. Write `susp |string u| : Page -> await fetch(u)` for a
  function that returns a `Future`.
- A worker may capture copyable values only. Pass a channel rather than a
  `SharedMutex`, and pass a declared function or write the lambda in the call.
- A worker must return a value: return 0 from one that has no result.
- An empty list literal needs its type: `future.any<int>([])`.
- Using one channel as both ends is refused when the call runs, not by the compiler.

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
- Callbacks must be synchronous. For asynchronous work use a `future.map_limit` stage.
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
