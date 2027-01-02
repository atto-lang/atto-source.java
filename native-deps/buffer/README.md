# Direct native buffer guest

This opt-in compiler entry lowers a closed Atto main from Bytes to Bytes to
a Java compilation unit. It is separate from the numeric and HTTP compilers.
The generated program contains only a direct call with checked constants.
Its classpath needs BufferHost and the JDK. No Atto parser or Truffle runtime
is shipped in the guest. The same classes can be compiled with native-image.

Use Linux, JDK 21 or newer and an empty, trusted build directory. Let src
be the absolute directory containing this README. Only a trusted regular
host may select the grant, tools, source and execution directory.

```sh
set -eu
javac -d build "$src/BufferPlan.java" "$src/EmitBuffer.java"
java -cp build atto.buffer.EmitBuffer regular reverse reverse_blocking \
  "$digest" "$source" > BufferGuest.java
javac -d guest "$src/BufferHost.java" BufferGuest.java
java -cp guest atto.buffer.BufferGuest regular reverse reverse_blocking \
  "$digest" "$manager" "$manifest" "$helper" "$store" "$lock" 3 < input.bin
native-image --no-fallback -cp guest -o direct atto.buffer.BufferGuest
```

Use absolute host paths and the ABI 1.2 native lock documented in
atto-package.rs. Input must contain exactly the declared number of bytes
and EOF. A zero exit publishes the raw result on stdout. The helper alone
loads the module. The 15 second process deadline starts after reading input.
Bound input delivery and the outer process separately. Use a fresh process
and private directory for each call. Never package this tool for tenants.

BufferPlan is the shared build-time operation for the direct and Truffle
adapters. Its only signature is bytes->bytes. It accepts one ASCII import,
one named parameter and one return call, up to 64 KiB without comments.
The program cannot select host paths or issue a second call.
See atto-platform-conformance/native-buffer-v1 for execution tests.
