#!/usr/bin/env bash
# Run after building compiler classes and the independent LLVM list frontend.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
: "${ATTO_LIST_LLVM_DRIVER:?absolute path to build_list_aot.py}"
: "${ATTO_LIST_FRONTEND:?absolute path to list_frontend}"
classes=${1:?Java compiler classpath including OresMain}
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
build() {
    java -cp "$classes" dev.oreslang.launcher.OresMain build --list-llvm "$@"
}
for test in pairs flags filter nested shadow inferred ownership moved_empty reversed; do
    build "ci/list-aot/cases/$test.atto" "$out/$test"
    actual=0
    env -i "$out/$test" || actual=$?
    expected=42
    if [[ $test == reversed ]]; then expected=1; fi
    echo "$test returned $actual"
    test "$actual" -eq "$expected"
done
for test in LC11 LC12 LC13 LC14 LC15; do
    if build "ci/list-aot/cases/$test.atto" "$out/bad"; then exit 1; fi
    test ! -e "$out/bad"
done
printf 'keep' >"$out/existing"
if build ci/list-aot/cases/pairs.atto "$out/existing"; then exit 1; fi
test "$(cat "$out/existing")" = keep
ln -s "$PWD/ci/list-aot/cases/pairs.atto" "$out/link.atto"
if build "$out/link.atto" "$out/bad"; then exit 1; fi
test ! -e "$out/bad"
test -z "$(find "$out" -name '.list-build-*')"
