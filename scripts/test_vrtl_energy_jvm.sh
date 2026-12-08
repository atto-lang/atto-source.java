#!/usr/bin/env bash
set -euo pipefail
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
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
  echo "VRTL_JVM_POLICY name=$name exit=42"
}
cat tests/vrtl-energy/energy.atto > "$work/fixture.atto"
printf '\npub fnc main(): int { return vrtl_energy_fixture(); }\n' >> "$work/fixture.atto"
run_guest fixture
cat tests/vrtl-energy/energy.atto > "$work/matrix.atto"
printf '\npub fnc main(): int {\n' >> "$work/matrix.atto"
count=0
for a in -32768 -1 0 1 32767; do
  for b in -32768 -1 0 1 32767; do
    want=$((a-b))
    if ((want < -32768)); then want=-32768; elif ((want > 32767)); then want=32767; fi
    printf 'if vrtl_sat_sub(%s,%s) neq %s then return 1; fi\n' "$a" "$b" "$want" >> "$work/matrix.atto"
    printf 'if vrtl_energy_merge(%s,1,%s,1) neq %s then return 2; fi\n' "$((a*a))" "$((b*b))" "$((a*a+b*b))" >> "$work/matrix.atto"
    count=$((count+2))
  done
done
printf 'return 42; }\n' >> "$work/matrix.atto"
test "$count" = 50
run_guest matrix
echo "VRTL_JVM_ENERGY independent_cases=$count"
