# Logging in Atto on Java

Two shared files hold the logging rules. They come from atto-common-source, so every compiler has the same ones.

| File | What it holds |
| --- | --- |
| `atto.std/log` | Severities, thresholds, and the check that a record fits the byte budget of a sink |
| `atto.std/log_buffer` | `LogEntry`, a record with at most two named fields, and `Buffer`, a bounded queue for records |

Neither file does I/O or reads a clock. `stdlib/log_sink.atto` exists only in this compiler. It writes one record to stdout.

## Writing a record

1. Ask `log.enabled(severity, threshold)` before you build an expensive message.
2. Build the record with `log_buffer.entry(…)` or `log_buffer.entry_with_fields(…)`.
3. Put it in the queue with `buffer.offer(take! record)`. The result is 0 filtered, 1 accepted, 2 full, 3 closed or 4 invalid. The queue takes the record in every case.
4. One consumer calls `buffer.peek()`, writes the copy, and calls `buffer.ack_one()` only after the write succeeded.
5. Before the program ends, call `buffer.close()` and write what is left.

A crash between the write and `ack_one` can write a record twice. `ack_one` does not mean that the record is on disk.

## The sink

`await log_sink.write_record(take! record)` writes one line:

```text
severity=WARN|target=guest|message=disk is slow|source_id=12|trace_id=34|span_id=56|field1=ms:250|field2=:
```

It returns `false` and writes nothing when a text holds a control character or one of `|`, `=`, `:` and `\`, because such a text could forge a field. It does not remove secrets. The program needs the right to write to stdout.

## Tests

- `examples/log-namespace-guest-smoke.atto` filters, queues, reads back and writes records. `ExampleProgramsTest` runs it.
- `tests/log_sink_contract.test.mjs` checks the text of the sink.
- atto-common-source tests `std/log` and `std/log_buffer` on every compiler.
