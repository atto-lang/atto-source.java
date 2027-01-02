#!/usr/bin/env bash
# Invoke the checked actor compiler against the given entry, then run its emitted classes.
set -euo pipefail
if [[ $# != 1 || ! -f $1 ]]; then
  echo "usage: $0 ENTRY.atto" >&2
  exit 2
fi
root=$(cd "$(dirname "$0")/../.." && pwd)
test -s "$root/target/native/liboresthread.so"
test -s "$root/target/classpath.txt"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
export LD_LIBRARY_PATH="$root/target/native${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
flags=(--enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow)
compiler="$root/target/classes:$(cat "$root/target/classpath.txt")"
main=$(java "${flags[@]}" -cp "$compiler" dev.oreslang.compiler.ActorProgramAotCli "$1" "$tmp/classes")
[[ $main =~ ^dev\.oreslang\.generated\.ActorProgram_[0-9a-f]{64}$ ]]
test -s "$tmp/classes/${main//./\/}.class"
cd "$tmp"
# The launcher needs no parser, Maven dependencies, input path or generated source.
java "${flags[@]}" -cp "classes:$root/target/classes" "$main"
