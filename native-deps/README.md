# Linux native session guest

This opt-in Java backend emits a Java class from a checked archive session
plan. The trusted host sets ATTO_SESSION_CHECKER to the absolute executable
path built from atto-source.llvm/native-deps/session-check.cpp. Only that
build-time checker reads Atto syntax. The emitter embeds the operation
sequence and image digest. The compiled guest rechecks the runtime grant
before loading the C session launcher using the Foreign Function & Memory API.
Binary standard input remains available to the launcher.

Use a Linux JDK with the jdk.compiler module, a C compiler and trusted build
paths. JDK 21 uses preview FFM. JDK 22 and newer provide the final API.
Run from this checkout with absolute paths and a trusted SHA-256.

```sh
export ATTO_SESSION_CHECKER="$LLVM/session-check"
sh driver --native-session-v1 regular archive_store session_blocking "$digest" "$source" > Guest.java
sh native-deps/link.sh Guest.java "$out" "$LLVM"
```

The output and its adjacent .session directory must be fresh paths. Keep
them together under a trusted host. Invoke the generated executable in a
private working directory with the same nine arguments as the LLVM guest.
Keep the JDK, JVM environment, library, checker and grant under host control.
No tenant may access this path. The guest executes on the JVM with a scoped
FFM arena. It is separate from the main Maven CLI and has no Native Image
certification.

Use a built archive_store.so and pinned helper from the ABI checkout,
plus an atto-package binary supporting serve-bytes. Test with

```sh
sh native-deps/check.sh "$LLVM" "$ABI" "$MANAGER"
```

This runs tenant and mismatched grant denial checks plus a real SQLite/zstd
worker with deferred child cleanup for binary and empty inputs.
