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
cat tests/vrtl-dsp-v2/moving_average.atto > "$work/fixture.atto"
printf '\npub fnc main(): int { return vrtl_dsp_fixture(); }\n' >> "$work/fixture.atto"
run_guest fixture
cat tests/vrtl-dsp-v2/moving_average.atto > "$work/matrix.atto"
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
printf 'return 42; }\n' >> "$work/matrix.atto"
test "$count" = 104
run_guest matrix
echo "VRTL_JVM_DSP_V2 independent_cases=$count"
