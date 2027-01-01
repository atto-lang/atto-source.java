#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
# Preserve exact checkout provenance in CI receipts. pull_request checkout
# commonly tests a synthetic merge commit; do not mislabel that as PR head.
if command -v git >/dev/null 2>&1 && git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  printf 'COLLECTION_SHARING_COMMIT=%s\n' "$(git rev-parse HEAD)"
  printf 'COLLECTION_SHARING_TREE=%s\n' "$(git rev-parse HEAD^{tree})"
  printf 'COLLECTION_SHARING_EVENT=%s\n' "${GITHUB_EVENT_NAME:-local}"
fi
javac -version
build_dir=$(mktemp -d)
trap 'rm -rf "$build_dir"' EXIT
# Probe the compiler as Maven builds it. The parser and checkers reach runtime
# classes that need the project's dependencies and its Java release.
mvn -B -ntp -q -Dmaven.test.skip=true compile dependency:build-classpath \
  -Dmdep.outputFile="$build_dir/classpath"
mkdir "$build_dir/classes"
javac -cp target/classes -d "$build_dir/classes" verification/CollectionSharingProbe.java
java -cp "$build_dir/classes:target/classes:$(cat "$build_dir/classpath")" dev.oreslang.types.CollectionSharingProbe
