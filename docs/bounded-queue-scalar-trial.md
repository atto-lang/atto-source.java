# Local immediate scalar queue trial

This staged source binding forwards the synchronous, scalar portion of historical #1321/#1322 to current Java compiler internals and uses the unchanged merged BoundedQueueRuntime. It is not the full generic, asynchronous, move-only, actor or distributed queue API. The earlier source tree 14407a41ad854be8db58f32993f10a2d65e8c264 executed 24 selected JVM tests on public carrier run 48621275885. The expanded guest tests here check wrong-owner rejection without consuming a foreign ticket, cancellation, a full attempt consuming its ticket, stale ticket after close and final drain. Exact-head expanded execution pending.

BoundedQueueImmediate.smt2 is an independent serialized model with one distinguished local ticket and arbitrary other admitted values. Z3 local exact transcript: 11 UNSAT safety obligations and 5 SAT controls; source model blob f6698a0c0c9991edd6dd872311e2a74d27a28d83. The proof abstracts owner identity, a single close-generation transition, exact integer accounting and linearized operations. It does not prove concurrent publication, waiter fairness, FIFO contents, implementation refinement, physical reclamation or generic/async lowering. Keep all existing material gates, including legacy guest failures, visible.

## Scalar payload extension

The local scalar trial now admits explicit int, bool and string only. The evaluator retains construction type in a local queue wrapper and checks the exact runtime payload category before admission; factory construction requires direct explicit type arguments in both invocation paths. Mixed types and unsupported payloads remain rejected. Generic, move-only, async and task transfer support remain out of scope. Exact scalar-extension head c3483c9f0701f49468965e9872a00a5d8a0374c4 passed 28/28 selected JVM tests on carrier run 48625731760, no skips.

## Typed FIFO refinement target

TypedQueueFifo.smt2 (capacity two, arbitrary mathematical payload identities, int/bool/string tags) locally executed: 11 UNSAT obligations, six SAT controls, exact model blob f56224598f7ef3260796b3683ba2b8152e8597a8. It establishes abstract FIFO append/pop and close-preservation, not general capacity, runtime refinement or memory/concurrency safety. Authorization is abstracted from the prior immediate ticket model. Added an actual string guest with capacity two, full rejection, head removal, renewed admission and closed drain. Main integration preserves all current main changes; full exact-head qualification pending.
