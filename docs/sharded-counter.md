# Sharded counters on the Java backend

Use `ShardedCounter<int>` for signed 64-bit counts or `ShardedCounter<float>` for binary64 measurements that are updated frequently and read infrequently. Construction starts the counter at zero. Tasks in the same Atto context can share its handle through task capture. Creating the counter and calling its methods requires the `SHARED_MEMORY` capability.

```atto
pub async fnc main(): void {
  val requests = new ShardedCounter<int>(4);
  val Future<void> worker = cpu task {
    requests.add(42);
    return;
  };
  requests.add(1);
  await worker;
  requests.set_parallelism(1);
  stdio.stdout.write(requests.value());
  return;
}
```

The active shard count defaults to the JVM's available processor count at construction, capped at 4096. Pass an explicit count to the constructor or use `set_parallelism` to change it later. Both take values from 1 through 4096. The executing Java thread maps to one active shard by thread ID. The JVM may schedule that thread on different physical CPUs, and threads may share a shard. Resizing publishes a layout that retains every allocated shard and its count. An update already in flight can finish on its old shard.

`add` updates one padded atomic cell. `value` walks every shard ever allocated by the counter, including inactive shards. While writes are in flight, `value` can combine readings from different moments. After writers finish and the reader synchronizes with them, it includes all completed writes. Use task joins or another synchronization primitive to publish unrelated data.

Integer totals wrap modulo 2⁶⁴. Floating-point updates round within each shard before the shards are summed, so operation ordering and shard placement can affect the result.

This implementation covers the Java guest evaluator and task capture. Actor mailbox transport, standalone native AOT and other compiler backends remain outside this implementation.
