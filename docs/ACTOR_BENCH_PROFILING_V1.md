# Built-in benchmarking and profiling v1

Status: **draft, first executable slice** (Java runtime). Feature 9 of the 15
proposals.

## Shipped (`dev.oreslang.runtime.bench`)

### `LatencyHistogramV1`
* Fixed-memory, log-linear (HDR-style) histogram for nanosecond values.
  Values below 2^p are exact. Above that, each power-of-two range has 2^p
  linear sub-buckets, so the **relative error is ≤ 2^-p** (0.78% at the
  default p = 7). The full `long` range uses 7296 counters (57 KiB).
* `record` never allocates or blocks. `percentile` (clamped to the true max),
  `mean`, `min`, `max`, `merge` (precision-checked), `reset`, `summary`.
* Single owner, so it is safe as actor-local state; aggregate by merging.

### `ActorProfilerV1`
* **Allocation budgets:** `withinBudget(bytes, block)` measures bytes
  allocated on the current thread via the JDK's per-thread counter, returning
  `WITHIN`, `EXCEEDED` or **`UNSUPPORTED`** (never a fake pass when the JVM
  lacks the counter).
* **`CostLedger`:** per-actor turns, CPU nanoseconds, allocated bytes, turn
  time and **mailbox latency** (enqueue to turn start). It is driven by two
  scheduler hooks: `enqueued(messageId)` and `turn(actor, messageId, body)`.
  Crashed turns are still charged. `top(n, BY_MAILBOX_P99 | BY_CPU | BY_ALLOCATION)`
  ranks actors. Actor and pending-message tables are bounded (default 4096 pending);
  cancellation releases pending entries, and duplicate enqueues or unknown turns fail closed.
  A rejected actor-table admission preserves the pending message. Mean uses a floating-point sum
  to avoid signed long overflow; counters fail before overflowing.
* **`bench(name, warmup, iterations, op[, clock])`:** warmup is discarded,
  and every measured iteration is recorded into a histogram. The injectable
  clock makes the runner itself testable.

## Tests: `ActorProfilerV1Test` (6 cases)
* percentile error within 2^-7 over 1..10^6, plus exact min, max and mean
* exact small values, merge equivalence, the precision check and `Long.MAX_VALUE`
* a 16 MiB allocation exceeds a 1 MiB budget while a loop stays within 64 KiB
  (it ran on this JVM rather than being skipped)
* ledger mailbox p99 attribution and ranking, plus the bounds and crash-charging rules
* bench warmup exclusion

A bug caught while writing this: a first draft used an off-by-one range
exponent, which overlapped buckets and gave 2.8% error. The relative-error
test caught it and pins the fixed indexing.

## Proposed AttoLang surface

```atto
bench "json parse" warmup 1000 iterations 100000 {
  parse(sample);
} budget alloc 0 bytes, p99 2 us;         // build fails when the budget is exceeded

atto profile --actors --top 10 --by mailbox-p99   // CLI over CostLedger
```

## Next slices
1. Wire the `enqueued`/`turn` hooks into `OresScheduler` behind a runtime
   flag (zero cost when off), and export per-actor cost through the tracing
   drain (java #2135).
2. A `bench` block plus `atto bench` with budget assertions in CI.
3. The same histogram layout in LLVM/.NET, so cross-backend reports are comparable.
