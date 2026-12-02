#!/usr/bin/env bash
set -euo pipefail
profile="${1:-immutable}"
case "$profile" in
  canonical) fixture=tests/vrtl-dsp-v2/moving_average_const_set.atto; blob=82383c52ee509a95df805c33d498d3dc2f4b6a7c ;;
  immutable) fixture=tests/vrtl-dsp-v2/moving_average.atto; blob=b1f809623e4528d4ae74c43dcd365b2e8ccac244 ;;
  *) echo "Unknown fixture profile" >&2; exit 1 ;;
esac
test "$(git hash-object "$fixture")" = "$blob"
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
  echo "VRTL_JVM_DSP profile=$profile name=$name exit=42"
}
cat "$fixture" > "$work/fixture.atto"
printf '\npub fnc main(): int { return vrtl_dsp_fixture(); }\n' >> "$work/fixture.atto"
run_guest fixture
cat "$fixture" > "$work/matrix.atto"
printf '\npub fnc main(): int {\n' >> "$work/matrix.atto"
count=0
for c in 1 2 3 7 127 32768 65535 65536; do
 for q in -32768 -1 0 1 32767; do
  for d in -1 0 1; do
   m=$((q*c+d))
   if ((m < -32768*c || m > 32767*c)); then continue; fi
   printf 'if vrtl_dsp_average(%s,%s) neq %s then return 1; fi\n' "$m" "$c" "$((m/c))" >> "$work/matrix.atto"
   count=$((count+1))
  done
 done
done
for c in -1 0 65537 9223372036854775807; do
  printf 'if vrtl_dsp_average(0,%s) neq -9223372036854775807 then return 1; fi\n' "$c" >> "$work/matrix.atto"
  count=$((count+1))
done
printf 'return 42; }\n' >> "$work/matrix.atto"
test "$count" = 108
run_guest matrix
echo "VRTL_JVM_DSP profile=$profile independent_cases=$count"

if [[ "$profile" = canonical ]]; then
  # Complete shared DSP inventory; guest success requires exact loop counts.
  test "$(git hash-object tests/vrtl-dsp-v2/complete_main.atto)" = "112a45fd94235f5bb98481e3259ed1320d777981"
  cat tests/vrtl-dsp-v2/moving_average_const_set.atto > "$work/complete-counts.atto"
  printf '\n' >> "$work/complete-counts.atto"
  cat tests/vrtl-dsp-v2/complete_main.atto >> "$work/complete-counts.atto"
  run_guest complete-counts
  echo 'DSP_COMPLETE_COUNT_BOUNDARIES|classes=32769|counts=65536|cases=524288'
fi
