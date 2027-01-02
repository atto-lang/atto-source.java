#!/usr/bin/env bash
# Run from the repository root. See tests/fixtures/reactive/README.md.
set -euo pipefail
cd "$(dirname "$0")/.."
fixtures=tests/fixtures/reactive
test "$(git hash-object "$fixtures/reactive-diamond.atto")" = 49ebddb9a32213fb1ab97f638bb8308d449335bb
printf 'head=%s tree=%s\n' "$(git rev-parse HEAD)" "$(git rev-parse 'HEAD^{tree}')"
git diff --exit-code HEAD -- "$fixtures" scripts/reactive-guests.sh
mkdir -p target
work=$(mktemp -d "$PWD/target/reactive.XXXXXXXX")
trap 'rm -rf "$work"' EXIT

git diff --exit-code HEAD -- scripts/CompileReactiveGuest.java
cp_build="target/classes:$(cat target/shared-stdlib-classpath)"
# Leave the parser, compiler, evaluator and all Truffle dependencies out.
mkdir -p "$work/support/dev/oreslang"
cp -R target/classes/dev/oreslang/runtime "$work/support/dev/oreslang/"

expect_42() {
    local mode=$1 status=0
    shift
    "$@" || status=$?
    printf '%s %s exit=%d\n' "$guest" "$mode" "$status"
    test "$status" -eq 42
}

for guest in scalar-control reactive-diamond; do
    classes="$work/$guest"
    status=0
    java --enable-native-access=ALL-UNNAMED -cp "$cp_build" scripts/CompileReactiveGuest.java \
        "$fixtures/$guest.atto" "$classes" "$classes.main" || status=$?
    if [[ $guest == reactive-diamond && $status == 3 && ! -e $classes ]]; then
        echo 'reactive-diamond NOT_EXECUTED source rejected before class publication'
        continue
    fi
    test "$status" -eq 0
    main=$(cat "$classes.main")
    cp_run="$classes:$work/support"
    expect_42 direct-jvm-Xint java -Xint -cp "$cp_run" "$main"
    expect_42 direct-jvm java -cp "$cp_run" "$main"
    native-image --no-fallback -Ob -cp "$cp_run" -o "$classes.bin" "$main"
    expect_42 direct-native "$classes.bin"
done
