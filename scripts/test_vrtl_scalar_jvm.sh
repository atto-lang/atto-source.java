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
cat tests/vrtl-scalar/restart.atto > "$work/restart.atto"
printf '\npub fnc main(): int { return restart_budget_fixture(); }\n' >> "$work/restart.atto"
run_guest restart
cat tests/vrtl-scalar/clock.atto > "$work/clock.atto"
printf '\npub fnc main(): int { return virtual_clock_fixture(); }\n' >> "$work/clock.atto"
run_guest clock
cat tests/vrtl-scalar/dsp.atto > "$work/dsp.atto"
printf '\npub fnc main(): int { return vrtl_dsp_fixture(); }\n' >> "$work/dsp.atto"
run_guest dsp
cat tests/vrtl-scalar/compute.atto > "$work/compute.atto"
printf '\npub fnc main(): int { return vrtl_compute_fixture(); }\n' >> "$work/compute.atto"
run_guest compute
cat tests/vrtl-scalar/clock.atto > "$work/matrix.atto"
printf '\npub fnc main(): int {\n' >> "$work/matrix.atto"
count=0
for a in 0 1 2; do
 for b in 0 1 2; do
  for sa in 1 2 3; do
   for sb in 1 2 3; do
    x=$((a*4+sa)); y=$((b*4+sb)); want=0
    if ((x<y)); then want=1; elif ((x>y)); then want=2; fi
    count=$((count+1))
    printf 'if virtual_clock_order(%s,%s,%s,%s) neq %s then return 1; fi\n' "$a" "$sa" "$b" "$sb" "$want" >> "$work/matrix.atto"
   done
  done
 done
done
printf 'return 42; }\n' >> "$work/matrix.atto"
test "$count" = 81
run_guest matrix
echo "VRTL_JVM_POLICY independent_clock_cases=$count"
