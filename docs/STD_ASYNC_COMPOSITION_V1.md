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

Streams, timers and observables are library code too, in
[`stdlib/std/stream.atto`](https://github.com/atto-lang/atto-common-source/blob/main/stdlib/std/stream.atto),
`timer.atto` and `observable.atto`. The header of each file says what it does.

```atto
import module stream from "atto.std/stream";

val evens = stream.filter(stream.from_ch(numbers), |int x| -> x % 2 == 0);
val total = await stream.take<int>(take! evens, 100).fold(0, |int acc, int x| -> acc + x);

for await const event of stream.merge([stream.from_ch(clicks), stream.from_ch(keys)]) {
  handle(event);
}
```

This backend supplies only what the library cannot write for itself:

- `for await` over an object. The object has a suspending `next()` that returns a
  step with a field `item: Option<T>`; the loop ends at `None`. Leaving the loop
  early leaves the object usable.
- A suspending function called through a field or a local owns the task it started,
  so cancelling the caller cancels the callee and no item is lost.

`Stream.from_ch`, `Stream.merge` and `Stream.zip` are compile errors that name the
module to import.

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
