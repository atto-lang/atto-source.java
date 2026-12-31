#!/usr/bin/env bash
# Separate build-time compiler from emitted guest runtime.
set -euo pipefail
root="$(git rev-parse --show-toplevel)"
cd "$root"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mvn -B -ntp -Dmaven.test.skip=true package
mvn -B -ntp dependency:build-classpath -Dmdep.outputFile=target/strict-i32-aot-deps.cp
test -s target/strict-i32-aot-deps.cp
host_cp="target/classes:$(cat target/strict-i32-aot-deps.cp)"
mkdir "$tmp/driver"
javac --release 21 -cp "$host_cp" -d "$tmp/driver" tools/ci/AttoStrictI32InputBuild.java
java -cp "$tmp/driver:$host_cp" AttoStrictI32InputBuild "$tmp/generated" | tee "$tmp/build.log"
grep -Fx 'STRICT_I32_INPUT_BUILD_PASS methods=2 depth=2 deterministic=true negative=1' "$tmp/build.log"
guest="$tmp/generated/runtime"
javac --release 21 -cp "$guest" -d "$guest" tools/ci/AttoStrictI32InputEntry.java
test "$(find "$guest" -type f -name '*.class' | wc -l)" -eq 2
test -f "$guest/RtPrimitiveModule.class"
test -f "$guest/AttoStrictI32InputEntry.class"
java -cp "$guest" AttoStrictI32InputEntry 0 | grep -Fx 'STRICT_I32_INPUT_NATIVE_PASS vectors=65545 rotation=0'
native-image --no-fallback --initialize-at-build-time=RtPrimitiveModule,AttoStrictI32InputEntry -cp "$guest" AttoStrictI32InputEntry -o "$tmp/atto-input-native"
test -x "$tmp/atto-input-native"
file "$tmp/atto-input-native" | grep -F 'ELF 64-bit'
sha256sum "$tmp/atto-input-native"
for rotation in 0 32749 65535; do
  "$tmp/atto-input-native" "$rotation" | grep -Fx "STRICT_I32_INPUT_NATIVE_PASS vectors=65545 rotation=$rotation"
done
echo 'STRICT_I32_INPUT_AOT_PASS executions=3 comparisons=196635 distinct_per_execution=65545 scope=closed_i32'
