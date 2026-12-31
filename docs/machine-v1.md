# Checked scalar state-machine export

Use the trusted checker from atto-lang/atto-common-source revision
8600b5da1e04c62ebdf82bbeb86e46ad56d4ede6. This explicit host mode accepts
ASCII guest source on standard input. It emits one source file on standard
output for a class named Machine with a static entry method taking one to
four signed 64-bit arguments. The checker validates the complete guest
including ownership, state transitions and branch joins before emission.
The backend validates the version, arity, slots, operation count and stack
shape before emitting code. Semantic failures exit 1 without a guest artifact.

The checker path grants execution authority. It must be an absolute path
chosen by the trusted build environment. Never accept a checker path from
guest source. This mode does not change default parsing or grant actor
authority. Native guest qualification does not qualify the compiler host
itself as a native executable.

From this repository with COMMON set to the absolute checkout path and
COMPILER set to an installed CLI executable, run on Linux x64

```sh
dir="$COMMON/shared/state_machine_v1"
g++ -std=c++20 -Wall -Wextra -Werror "$dir/portable.cpp" -o "$dir/checker"
"$COMPILER" --machine-v1 "$dir/checker" < "$dir/join.atto"
python3 -O verification/machine_v1.py "$COMMON" "$dir/checker" "$COMPILER"
```

The runner accepts a multiword compiler command after the checker argument.
It tests every positive and negative source, batches generated classes under
unique names, then compares runtime results across nine argument tuples per
guest. Missing tools and failed native builds fail the test.
Requires a JDK and GraalVM native-image with no fallback.
