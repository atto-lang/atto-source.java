#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cp "$here/compiler.rs" "$tmp/"
for file in diag lexer reactive_plan; do
  cp "$1/frontend/src/$file.rs" "$tmp/"
done
(
  cd "$tmp"
  test "$(git hash-object diag.rs)" = 795cc8081d978a3ae3579627bd2b0a2177b377c3
  test "$(git hash-object lexer.rs)" = 3b515707af73a13cfbdab3aff5643abca82cafa2
  test "$(git hash-object reactive_plan.rs)" = 0ee607d4fcc4157b62b090fb2c476867fb8c023d
)
rustc --edition=2021 -Dwarnings -O "$tmp/compiler.rs" -o "$2"
