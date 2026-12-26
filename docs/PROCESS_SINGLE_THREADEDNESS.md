# ROOT / CONTROL reconciliation

The historical single-flight-root-process-turns branch is reconciled against the current VM ownership work (#617). Trusted ROOT turns use two bounded workers by default, or one on a single CPU. Set `--root-workers=N` or `ORES_ROOT_WORKERS=N` to choose between one and ten workers. A suspended ROOT task can resume on any of those workers. CONTROL and Mailman work has an independent scheduler and bounded CONTROL pool. Strict isolates retain the externally supplied caller-thread admission queue for both facades; no new guest carrier is created for that profile.

The VM uses these carriers for TCP and UDP readiness by default. An idle
ROOT worker waits for socket readiness and the VM's next monotonic timer
deadline together. A new earlier timer or newly queued work wakes the
worker. Timer-only waits can park without opening a Selector. Busy
workers check due timers before each dispatch. Strict isolates use an
existing physical CONTROL worker for host polling and still dispatch
guest code through caller admission. Inbound HTTP deadlines share the
VM's wheel and publish timeout work to the existing HTTP I/O executor.
Request completion and shutdown revoke unused deadlines. Set
`-Dores.runtime.nio.shared-selector=false` to use the dedicated Selector,
JDK NIO2 TCP transport, and standalone timer driver.

Set `--ready-queue-policy=fifo` or `--ready-queue-policy=locality` to select a
ready-queue algorithm for all five pools. Per-pool overrides use
`--ready-queue-policy=root=fifo,control=fifo,shared=locality`. The available
pool names are `root`, `control`, `shared`, `isolated`, and `untrusted`.
`ORES_READY_QUEUE_POLICY` supplies the same setting when the flag is absent.
FIFO puts admitted turns on one bounded queue per pool. It orders dequeues;
parallel execution can finish out of order. Locality favors the previous
carrier with bounded stealing. The choices apply to placement after lane
admission, so actor supervision priority and mailbox order still follow
their own contracts. Hard CPU affinity requires locality in the actor
pools. The `*_ready_queue` fields in `process.descriptor` show the selected
algorithms, with `caller` for caller-owned ROOT and CONTROL admission.

VM bootstrap and shutdown retain current carrier quotas, actor retirement receipts, native I/O fencing and physical STOP ordering. Regression tests exercise a blocked ROOT, an independently completing CONTROL turn, a queued second ROOT turn, and strict caller admission. One ROOT worker is a useful debugging configuration. CONTROL and actor work still have separate pools.

This is a scoped reconciliation, not a claim that all historical 78-path changes were replayed. The previous alternate receive-concurrency defaults, independent supervisor process scheduler, process timer/tracing changes, and historical compiler ownership rewrites are intentionally not imported over current implementations. They need separate semantic forward ports and qualification. Existing exact-head CI and independent review requirements remain in force.

Pass the launcher command to the guest proof script.

```sh
python3 scripts/test-source-control-loop.py target/ores-aot
```

The TCP peer waits for the guest timer, channel transfers and actor replies before
sending its byte. The script checks the echo and clean shutdown with one and two
ROOT workers. The JVM test also verifies that the same TCP continuation can
resume on a different ROOT thread. The HTTP client verifies an independent
response while an upload is pending, then checks that an unanswered request
expires with a 504 on the wire and in the guest completion Future.
