# Java binding for shared sharded counters

Use the [shared API and example](https://github.com/atto-lang/atto-common-source/blob/a0e53067f513f2a695e574f67071003c4f7abd15/docs/SHARDED_COUNTER.md). The Java compiler resolves `atto.std/sharded_counter` and its `atto.core/counter_math` dependency from the packaged sources pinned in `vendor/atto-stdlib/lock.json`. Run the [task example](../tests/atto_libraries/std_sharded_counter.atto) with the Java launcher. It prints `0|8042|3.75`.

Construction and each invocation require `SHARED_MEMORY`. Task capture shares the same handle within an Atto context. Actor mailbox transport is rejected. Java selects the active shard by executing JVM thread ID modulo active width. Threads may share a cell or migrate between CPUs. The no-argument handle constructor uses the JVM's available processor count at construction, capped at 4096. Resize is explicit.

The JVM provides padded atomic cells, thread selection and stable layout publication. Direct handle methods remain available for existing programs. The shared module performs reduction through `retained_shards()` and `load_shard(index)`. Invalid indices fail before narrowing to a JVM array index.
