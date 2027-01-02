# Measuring Atto code on Java

The files come from atto-common-source, so every compiler has the same ones.

| File | What it holds |
| --- | --- |
| `atto.std/perf` | `begin_ns`, `duration_ns` and `should_sample` |
| `atto.core/perf_ids`, `atto.actor/perf_ids` | The fixed numbers of the probes |
| `atto.core/perf_policy` | The rules for sampling and limits |
| `atto.alloc/perf_trace_buffer` | `Buffer`, which keeps a limited number of events |

- `Perf.begin_ns(false)` gives 0 and reads no clock, so a disabled hook costs almost nothing.
- One actor or worker owns a `Buffer`. When it is full, it drops new events and counts them. It does no I/O and starts no thread.
- The program records an event itself. The compiler does not add hooks.

`examples/perf-trace.atto` shows all of this. `ExampleProgramsTest` runs it.
