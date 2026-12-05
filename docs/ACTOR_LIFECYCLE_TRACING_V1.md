# Structured logging and tracing of actor lifetimes v1

Status: **draft, first executable slice** (Java runtime). Feature 4 of the 15
proposals.

## Builds on (does not replace)
* `TraceContextV1`: W3C `traceparent` identifiers, pointer-free across actors.
* `TelemetrySpanScope`: scoped spans at instrumented sites.
* `CoreLog`: allocation-free event-id logs.
* atto-source.llvm #785: per-tenant runtime tracing of actor turns.

What was missing is the **end-to-end actor view**: one trace that follows a
request through spawn, send, receive, crash and restart, with logs correlated
automatically.

## Shipped: `dev.oreslang.runtime.tracing.ActorTraceRecorderV1`

| Event | Span relation |
| --- | --- |
| `spawn(actor, parent)` | Child of the parent's current span, or a new trace for a root actor. |
| `send(from, to, type)` → message id | Child of the sender's current span. The id and context travel in the envelope. |
| `receive(actor, id)` | Child of the SEND span, so the trace continues across hops. |
| `log(actor, level, fields)` | Stamped with the actor's current trace/span. |
| `crash` / `stop` | Terminal events on the incarnation span. |
| `restart(actor, crashedCtx)` | A new incarnation span, linked to the crashed span. |

* **`causalChain(spanId)`** walks parent links back to the root and answers
  "why did this happen": spawn, send, receive, send, receive across actors.
* **Structured fields:** at most 16 per record, validated keys
  (`[a-z][a-z0-9_.]*`), `long`/`boolean`/`String` values only, strings capped
  at 256 chars with a `.truncated` flag.
* **Redaction before storage:** keys containing password, secret, token,
  authorization, cookie or api_key become `[REDACTED]`. This is key-based
  redaction, not detection of sensitive values under other keys.
* **Bounded:** a fixed ring and actor/pending inventories (each bounded by ring capacity),
  with fail-closed admission. Synchronized operations can contend. Receives are fenced to the
  recorded destination incarnation; stop/crash retires its pending messages.
  No I/O; JSON-lines export is an explicit drain (`toJsonLine`, fixed key
  order, RFC 8259 escaping).
* **Deterministic IDs** from a seeded SplitMix64 stream for tests and replay.
  `withSecureSeed` for production.
* **Fail closed:** double spawn, send from a dead actor, double receive,
  invalid actor ids, invalid keys or value types.

## Tests: `ActorTraceRecorderV1Test` (6 cases)
A three-actor request with a single trace ID and exact causal chain, log
correlation plus redaction and escaping, a crash/restart incarnation link,
ring-buffer bounds and drop count, same-seed reproducibility, and the
fail-closed matrix.

## Next slices
1. Wire into the scheduler: `OresScheduler` spawn, mailbox enqueue and dequeue,
   supervisor restart. Carry the message id in the actor envelope; sampling
   comes from the `traceparent` flag.
2. AttoLang surface: `log.info("charged", amount: cents, order: id)` lowering
   to `log(...)` with compile-time key validation; `trace` blocks for spans.
3. An OTLP exporter as a separate, permissioned drain actor (never in the hot path).
4. The same event model in LLVM (#785) and .NET for cross-backend traces.
