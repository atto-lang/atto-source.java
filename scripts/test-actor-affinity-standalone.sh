#!/usr/bin/env bash
set -euo pipefail
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
work_dir="$(mktemp -d)"
trap 'rm -rf "$work_dir"' EXIT
# The dispatcher uses other runtime classes, so take what Maven compiled
# instead of a list of source files that goes stale.
classes="$repo_root/target/classes"
if [[ ! -f "$classes/dev/oreslang/runtime/ActorAffinityDispatcher.class" ]]; then
  echo "run 'mvn test-compile' first: $classes has no dispatcher" >&2
  exit 2
fi
javac -encoding UTF-8 -Xlint:all -Werror -cp "$classes" -d "$work_dir" \
  "$repo_root/scripts/actor-affinity/SoftLaneSelectorStandaloneCheck.java" \
  "$repo_root/scripts/actor-affinity/ActorAffinityDispatcherStandaloneCheck.java"
java -ea -cp "$work_dir:$classes" dev.oreslang.runtime.SoftLaneSelectorStandaloneCheck
java -ea -cp "$work_dir:$classes" dev.oreslang.runtime.ActorAffinityDispatcherStandaloneCheck
