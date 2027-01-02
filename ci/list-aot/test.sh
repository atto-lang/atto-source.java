#!/usr/bin/env bash
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
export GRAALVM_HOME="${GRAALVM_HOME:-${JAVA_HOME:?set JAVA_HOME to GraalVM}}"
# The parser and type checker reach most of the compiler, so Maven builds all of it.
mvn -B -ntp -q test-compile
mvn -B -ntp -q dependency:build-classpath -Dmdep.outputFile="$dir/classpath"
classes="target/classes:target/test-classes:$(cat "$dir/classpath")"
java -cp "$classes" dev.oreslang.parser.ListComprehensionParserV1Test
java -cp "$classes" dev.oreslang.compiler.StrictListBuildEntryTest ci/list-aot
java -cp "$classes" dev.oreslang.parser.ListAotTest ci/list-aot/cases "$dir"
bash ci/list-aot/test-jar.sh "$classes"
# Exercise actual launcher dispatch for implicit JVM and native destinations.
java -cp "$classes" dev.oreslang.launcher.OresMain build ci/list-aot/cases/pairs.atto "$dir/pairs.jar"
status=0
env -i "$(command -v java)" -Xverify:all -jar "$dir/pairs.jar" || status=$?
test "$status" -eq 42
expect_rejection() {
    local source=$1 target=$2 diagnostic=$3
    if java -cp "$classes" dev.oreslang.launcher.ListBuildCommandTest \
        build --list-native "$source" "$target" 2>"$dir/error"; then
        echo "Unexpected build success" >&2
        exit 1
    fi
    grep -F "$diagnostic" "$dir/error"
}
expect_rejection ci/list-aot/cases/LC11.atto "$dir/invalid" E_LIST_GUARD
test ! -e "$dir/invalid"
expect_rejection ci/list-aot/cases/LC15.atto "$dir/invalid" E_LIST_USE_AFTER_MOVE
test ! -e "$dir/invalid"
ln -s "$PWD/ci/list-aot/cases/pairs.atto" "$dir/link.atto"
expect_rejection "$dir/link.atto" "$dir/invalid" non-symlink
printf 'keep' >"$dir/existing"
expect_rejection ci/list-aot/cases/pairs.atto "$dir/existing" "fresh path"
test "$(cat "$dir/existing")" = keep
check_exit() {
    local actual=0
    "$1" || actual=$?
    echo "$case_id $1 returned $actual, expected $expected"
    test "$actual" -eq "$expected"
}
for case_id in LC01 LC02 LC03 LC04 LC05 LC06 LC07 LC30 LC31 flags filter empty_flags pairs shadow nested inferred ownership moved_empty reversed; do
    expected=42
    if [[ $case_id == reversed ]]; then expected=1; fi
    guest="$dir/$case_id"
    clang -O2 -x ir "$guest/guest.ll" -o "$guest/llvm"
    if [[ $case_id == pairs ]]; then
        java -cp "$classes" dev.oreslang.launcher.OresMain build "ci/list-aot/cases/$case_id.atto" "$guest/native"
    else
        java -cp "$classes" dev.oreslang.launcher.ListBuildCommandTest \
            build --list-native "ci/list-aot/cases/$case_id.atto" "$guest/native"
    fi
    mkdir "$guest/run"
    mv "$guest/llvm" "$guest/native" "$guest/run/"
    (cd "$guest/run"; check_exit ./llvm; check_exit ./native)
done
