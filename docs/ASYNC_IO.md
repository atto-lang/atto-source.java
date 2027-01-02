# Async standard-library I/O

Standard-library I/O is awaitable by default and returns native Oreslang
`Future<T>` values. `await` suspends the source continuation and releases its
actor/root execution carrier. Completion resumes through the owning scheduler;
I/O workers never execute guest callbacks.

Every compiler must use nonblocking I/O at the system boundary. Awaiting
an operation only describes how the caller suspends. A blocking syscall on
a worker still violates this requirement and can exhaust a bounded pool.
The unsuffixed API is canonical. Keep existing `*_blocking` compatibility
aliases awaitable and route them through the same NIO path.

| API | Awaited result |
| --- | --- |
| `fs.read_text(path)` | `String` (UTF-8) |
| `fs.exists(path)` | `bool` |
| `fs.write_text(path, text)` | `void` |
| `fs.append_text(path, text)` | `void` |
| `fs.remove(path)` | `void` |
| `fs.mkdir_all(path)` | `void` |
| `network.connect(host, port)` | `TcpConnection` |
| `socket.read_line()` | `Option<String>` (`None` at EOF) |
| `socket.write_text(text)` | `void` (flushes the text) |
| `socket.close()` | `void` |
| `http.get_text(url)` | `String` (response body) |
| `http.post_text(url, text)` | `String` (response body) |

`File` aliases `fs`; `net` aliases `network`. Async TCP connections are local
capabilities, not mailbox-sendable values. Await each operation before starting
the next operation in the same direction; TCP reads and writes may run in parallel.

```ores
pub async routine main(): void {
  await fs.write_text("./message.txt", "hello");
  val String text = await fs.read_text("./message.txt");
  stdio.println(text);
  return;
}
```

## Guest TCP

On the JVM, the VM-owned NIO2 group handles connect, read and write.
The TCP aliases ending in `_blocking` use the same path. The caller must have
network authority for the requested endpoint and the selected numeric address.
A hostname is looked up once on a bounded I/O worker, because the platform
resolver blocks. The connection then uses that address. Untrusted actors cannot
open a direct connection.

Each context admits up to 128 concurrent TCP operations by default. Each
connection admits one read and one write at a time. Connect has a 15 second
deadline. Lines and individual writes are limited to 1 MiB of UTF-8. Reads
recognize LF, CR and CRLF and return the final unterminated line before EOF.
Partial writes continue until the bytes have been accepted by the channel.
This does not acknowledge processing by the peer.

Canceling an outstanding operation revokes the socket, including the other
direction. Closing a socket needs no free data slot. Explicitly close sockets
when finished. Shutdown also closes outstanding channels. A canceled Future
cannot free a physical loan before the completion callback and terminal
notifications drain.

For connections opened by an actor, the runtime owns a cancellation hook
for the entire channel lifetime. Stopping that actor revokes the channel
even between operations or after a Task has detached from a pending read.
The hook also keeps an open connection visible to upgrade quiescence checks.
Explicit close releases it. A failed revoker prevents clean retirement.
Connections opened outside an actor retain context ownership.

## Remaining JVM gaps

The legacy filesystem and HTTP client implementations still use synchronous
host operations on workers. These paths do not meet the nonblocking requirement.
File operations still need lexical and canonical permission checks. HTTP
redirects remain disabled. Cancellation cannot promise rollback of a file
write or any bytes already delivered to a peer.

The server-side HTTP API already returns futures for accept, body reads, response
writes and graceful shutdown. Listener setup and synchronous abort/close control
remain separate operations. Stdout/console export and stdin are not migrated by
this change. This implementation does not add physical actor heap isolation.

## Validation

`AsyncNativeIoTest` covers real filesystem operations, permission denial and
symlink escape, untrusted actor authority, HTTP GET/POST and redirect suppression,
TCP write/read/EOF, bounded admission and context shutdown. A delayed TCP peer
withholds its response until a second actor runs on the **same single actor
carrier**, proving that the first actor's pending read does not occupy that carrier.
EOF, errors and future results travel through normal continuation lowering.

The worker exhaustion regression holds 40 reads open and requires the 41st
connection to send a marker before any replies are released. It checks each
guest result. `NioLineSocketTest` also covers cancellation, shutdown, split
CRLF, UTF-8, buffered lines, concurrent read refusal and authorization.

`ActorIoPressureTest` uses one shared carrier. Forty Atto actors start real
TCP reads and fill their four-slot mailboxes. The loopback peers remain
silent until all of these checks pass.

* A fresh guest connects and sends a marker within five seconds. The VM
  may create at most two completion threads over the entire test and must
  never start a legacy data worker. The separate loopback peer runs in the
  test host's asynchronous channel group.
* 2,048 independent guest counters reply once each over 32 batches.
  Each batch also crashes a supervised guest and validates the first
  result from its replacement.
* A blocked reader is cancelled through its full mailbox. Its peer sees
  EOF and its outstanding native operation count reaches zero. The new
  reader connects and receives only its own message.
* The next worker crash exhausts the restart budget. The replacement
  reader's peer sees EOF and an independent counter advances again.

The host then sends distinct replies in reverse order to the other 39
readers. Each must route correctly and retire. Finally, a guest ends with
an idle connected socket and its peer must see EOF. The test failed on the
original stalled read. Binding only pending operations still left the idle
connection open. Run with `mvn -Dores.runtime.carriers=native -Dtest=ActorIoPressureTest test`.
The same sibling also handles 50 warm-up requests and 500 timed replies
in each phase, before, during and after the stall. The fixed phase order
includes JVM warm-up effects. Use these timings to check progress and
inspect the tail, not to infer a causal speedup from stalled I/O.
The reported batch interval starts at the crash trigger and includes 64
neighbor replies and replacement validation. It is a diagnostic, with
no latency pass threshold.

Run `mvn -Dtest=AsyncNativeIoTest,NioLineSocketTest,NativeIoPinnedTcpAuthorizationTest test`
with JDK 25.

## Awaitable blocking-backed directory operations (Oreslang stack CLI)

The Java/Graal interpreter exposes capability-gated awaitable
`fs.list_dir(path): Future<List<String>>`, `fs.is_dir(path): Future<bool>` and
`fs.is_symlink(path): Future<bool>`. The stack CLI deliberately spells these
`fs.list_dir_blocking`, `fs.is_dir_blocking` and `fs.is_symlink_blocking`
and still uses `await`, documenting that the current Java backend performs
blocking host filesystem calls off the guest carrier.

`list_dir` returns only the immediate child **names**, sorted lexically, and
refuses directories with more than 20,000 children. It rejects a symlink at the
input path; callers must check children before descending. Each operation
requires scoped filesystem read permission. These metadata operations are not a
race-free openat-style directory handle and are not sufficient for processing
hostile mutable trees.
The language also exposes `String.split_literal`, `trim`, `starts_with`,
`ends_with`, and `contains_literal` for source-level code generators.

## Audited Oreslang Stack CLI source-generation primitives

`await fs.write_text_atomic(path, value)` (or the explicit
`await fs.write_text_atomic_blocking(path, value)`) uses a temporary UTF-8 file adjacent to
the destination and an atomic move/replace. It requires write permission on
both the lexical path and canonical parent target, refuses an existing symlink
destination, and does not fall back to a non-atomic move. Atomic replacement
is **one file at a time**, not a transaction over all RPC/Lambda outputs.

Awaitable metadata operations `fs.is_dir` and `fs.is_symlink` resolve and authorize
the parent before inspecting a child entry without following its terminal
symbolic link. They can inspect an exactly granted project root even when
its parent directory is not granted; symlinked ancestors cannot extend the
granted read scope. `fs.list_dir` returns immediate names in sorted order,
rejects symlink inputs, and caps enumeration at 20,000 names.

All path-based checks remain subject to time-of-check/time-of-use races when
a different process can concurrently change directory entries. This API is
not a directory-handle sandbox for actively hostile mutable trees. Use it
for locally trusted project source generation; a production hostile-tenant
builder must add race-free directory capabilities and multi-file transaction
admission.

**Validation:** The private mirror of the Java/Graal reference runtime
executed the `NativeCliIoTest` suite (5 passing tests) including the complete
`oreslang-stack-cli/src/main.ores` source, symlink escape denial and atomic
write operations:
https://github.com/ores-stack/ores-stack-cli/actions/runs/37884619591

The downstream generator additionally passed its full real-runtime command
integration:
https://github.com/ores-stack/ores-stack-cli/actions/runs/37884619670
