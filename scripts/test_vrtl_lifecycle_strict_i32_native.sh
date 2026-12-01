#!/usr/bin/env bash
# Derived strict i32 witness, NOT the canonical i64/int guest.
set -euo pipefail
fixture=tests/vrtl-lifecycle/lifecycle.atto
test "$(git hash-object "$fixture")" = b2e900250142f1d2b0a05d503427c1da5e1d5aec
test "$(grep -ow int "$fixture" | wc -l)" -eq 4
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
# Strict frontend distinguishes imperative returns from value-if arms.
# Rewrite exactly the fixture's nineteen statement introducers, not its
# predicates, transition table, assertion order or return values.
test "$(grep -Ec '^[[:space:]]*if ' "$fixture")" -eq 19
# Strict equality requires identical declared widths; unsuffixed numeric
# literals are int. Introduce typed local constants for equality operands.
# Explicitly type call operands too, including the signed negative case.
# The negative constant is derived from an already typed positive value.
sed -E 's/\<int\>/i32/g; s/^([[:space:]]*)if /\1do if /; s/ eq ([0-3])\>/ eq k\1/g; s/lifecycle_transition\((-?[0-9]+), (-?[0-9]+)\)/lifecycle_transition(k\1, k\2)/g; s/k-1/km1/g; /pub fnc lifecycle_.*\{$/a\  const i32 k0 = 0; const i32 k1 = 1; const i32 k2 = 2; const i32 k3 = 3; const i32 km1 = -k1;' "$fixture" > "$work/guest.atto"
test "$(grep -Ec '^[[:space:]]*do if ' "$work/guest.atto")" -eq 19
test "$(grep -Ec '^[[:space:]]*if ' "$work/guest.atto" || true)" -eq 0
printf '\npub fnc main(): i32 {\n  const i32 k0 = 0; const i32 k1 = 1; const i32 k2 = 2; const i32 k3 = 3; const i32 k4 = 4; const i32 km1 = -k1; const i32 k42 = 42;\n  do if lifecycle_fixture() neq k42 then return 100; fi\n' >> "$work/guest.atto"
count=0
for state in -1 0 1 2 3 4; do
  for event in -1 0 1 2 3 4; do
    expected=0
    case "$state:$event" in
      1:1) expected=2;;
      1:3|2:2|2:3) expected=3;;
    esac
    count=$((count+1))
    state_operand="k$state"; event_operand="k$event"
    if [ "$state" -eq -1 ]; then state_operand=km1; fi
    if [ "$event" -eq -1 ]; then event_operand=km1; fi
    printf '  do if lifecycle_transition(%s, %s) neq k%s then return %s; fi\n' "$state_operand" "$event_operand" "$expected" "$count" >> "$work/guest.atto"
  done
done
printf '  return 42;\n}\n' >> "$work/guest.atto"
test "$count" -eq 36
echo 'CANONICAL_INT_FIXTURE_NOT_EXECUTED_AS_STATIC_I32'
sha256sum "$work/guest.atto"
mvn -B -ntp -Dmaven.test.skip=true package
mvn -B -ntp -q dependency:build-classpath -Dmdep.outputFile=target/vrtl-i32-classpath.txt
test -s target/vrtl-i32-classpath.txt
cp="target/classes:$(cat target/vrtl-i32-classpath.txt)"
mkdir "$work/driver"
javac --release 21 -cp "$cp" -d "$work/driver" tools/ci/AttoLifecycleStrictI32Build.java
java -cp "$work/driver:$cp" AttoLifecycleStrictI32Build "$work/guest.atto" "$work/build"
runtime="$work/build/runtime"
javac --release 21 -cp "$runtime" -d "$runtime" tools/ci/AttoStrictI32NativeGuestEntry.java
test "$(find "$runtime" -maxdepth 1 -type f | wc -l)" -eq 2
native-image --no-fallback --initialize-at-build-time=RtPrimitiveModule,AttoStrictI32NativeGuestEntry \
  -cp "$runtime" AttoStrictI32NativeGuestEntry -o "$work/guest-native"
test -f "$work/guest-native" && test -x "$work/guest-native" && test ! -L "$work/guest-native"
file "$work/guest-native" | grep -F 'ELF 64-bit'
sha256sum "$work/guest-native"
status=0
timeout 30s "$work/guest-native" > "$work/stdout" 2> "$work/stderr" || status=$?
test "$status" -eq 42
test ! -s "$work/stdout"
test ! -s "$work/stderr"
echo 'VRTL_JAVA_STATIC_I32 fixture_checks=13 matrix_cases=36 negative=2 exit=42 failures=0'
echo 'DERIVED_I32_ONLY; CANONICAL_INT_STATIC_AOT_NOT_CERTIFIED; WHOLE_RUNTIME_ZERO_GC_NOT_CERTIFIED'
