#!/usr/bin/env bash
set -euo pipefail
fixture="$1"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
test "$(git hash-object "$fixture")" = "b2e900250142f1d2b0a05d503427c1da5e1d5aec"
cpfile=target/conformance-classpath.txt
test -s "$cpfile"
cp="target/classes:$(cat "$cpfile")"
run_guest() {
  local name="$1" status=0
  timeout 80s java -XX:+UnlockExperimentalVMOptions -XX:+EnableJVMCI \
    --sun-misc-unsafe-memory-access=allow --enable-native-access=ALL-UNNAMED \
    "-Dpolyglot.log.file=$work/$name-engine.log" -cp "$cp" \
    dev.oreslang.launcher.OresMain "$work/$name.atto" >"$work/$name.stdout" 2>"$work/$name.stderr" || status=$?
  if [[ "$status" != 42 ]]; then
    cat "$work/$name.stdout" "$work/$name.stderr" >&2
    echo "VRTL_JVM_FAILURE name=$name exit=$status" >&2
    return 1
  fi
  test ! -s "$work/$name.stdout"
  test ! -s "$work/$name.stderr"
  echo "VRTL_JVM_GUEST name=$name exit=42"
}
cat "$fixture" > "$work/fixture.atto"
printf '\npub fnc main(): int { return lifecycle_fixture(); }\n' >> "$work/fixture.atto"
run_guest fixture
cat "$fixture" > "$work/matrix.atto"
printf '\npub fnc main(): int {\n' >> "$work/matrix.atto"
count=0
for state in -1 0 1 2 3 4; do
  for event in -1 0 1 2 3 4; do
    expected=0
    case "$state:$event" in
      1:1) expected=2;;
      1:3|2:2|2:3) expected=3;;
    esac
    count=$((count+1))
    printf '  if lifecycle_transition(%s, %s) neq %s then return %s; fi\n' "$state" "$event" "$expected" "$count" >> "$work/matrix.atto"
  done
done
printf 'return 42; }\n' >> "$work/matrix.atto"
test "$count" = 36
run_guest matrix
echo "VRTL_JVM_LIFECYCLE fixture_checks=13 matrix_cases=$count failures=0"

# Execute the exact same scalar fixture used by Rust, LLVM and JS.
admission="$2"
test "$(git hash-object "$admission")" = "87cbbdcabc55fb25ffda29c54519769fd7f0a339"
cat "$admission" > "$work/admission.atto"
printf '\n%s\n' 'pub fnc main(): int { return vrtl_fixture(); }' >> "$work/admission.atto"
run_guest admission
echo "VRTL_SHARED_ADMISSION fixture_checks=8 failures=0"
