#!/usr/bin/env bash
# Compile every generated source on both emitters. Never rewrite the guest.
# The existing suites first check actual Wasm against the independent oracles.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
frontend="$(cd "${1:?atto-source.rs}" && pwd)"
tensor="$(cd "${2:?atto-tensor}" && pwd)"
autograd="$(cd "${3:?atto-autograd}" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
export DENSE_JAVA_BATCH="$work/batch" DENSE_JAVA_EMITTER="$work/atto-java-array" WASM_EMITTER="$work/attoc"
mkdir "$DENSE_JAVA_BATCH"
bash "$here/build.sh" "$frontend" "$DENSE_JAVA_EMITTER" "$WASM_EMITTER"
cp "$here/collect.mjs" "$work/collect.mjs"
chmod +x "$work/collect.mjs"
(cd "$tensor" && node tests/fp64-dense.mjs "$work/collect.mjs" wasm)
(cd "$autograd" && node test/fp64-tape.mjs "$work/collect.mjs" wasm "$tensor")
cd "$DENSE_JAVA_BATCH"
cp "$here/Frame.java" .
node "$here/batch.mjs"
jdk="${JAVA_HOME_21_X64:-${JAVA_HOME:?JDK 21 or newer required}}"
mkdir classes
"$jdk/bin/javac" --release 21 -proc:none -g:none -Xlint:all -Werror -d classes ./*.java
"$jdk/bin/jar" --create --file guests.jar --main-class dev.oreslang.fp64.dense.Batch -C classes .
# Only the compiled classes and java.base are available to the guest.
sha256sum guests.jar | tee digest
"$jdk/bin/java" -version
echo 'JAR mode -Xint'
"$jdk/bin/java" -Xint -Xverify:all --limit-modules java.base -jar guests.jar | tee int.log
sha256sum --check digest
echo 'JAR mode default'
"$jdk/bin/java" -Xverify:all --limit-modules java.base -jar guests.jar | tee jvm.log
cmp int.log jvm.log
if [[ -n "${ATTO_DENSE_NATIVE_IMAGE:-}" ]]; then
  sha256sum --check digest
  "$ATTO_DENSE_NATIVE_IMAGE" --version
  "$ATTO_DENSE_NATIVE_IMAGE" --no-fallback -Ob --parallelism=2 -J-Xmx4g -jar guests.jar -o "$work/dense"
  file "$work/dense" | grep -F "ELF 64-bit"
  sha256sum "$work/dense"
  timeout 120 "$work/dense" | tee native.log
  cmp int.log native.log
fi
