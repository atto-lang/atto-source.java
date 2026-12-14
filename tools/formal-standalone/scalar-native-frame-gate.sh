#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$root"
test "$(uname -m)" = x86_64
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir "$work/classes" "$work/src"
javac --release 21 -Xlint:all -Werror -d "$work/classes" src/main/java/dev/oreslang/compiler/ScalarBlock{Mir,StackPlan,StackC}.java tools/formal-standalone/Scalar{StackUsageProbe,NativeFramePressureProbe,BlockStackCHarness}.java
java -cp "$work/classes" dev.oreslang.compiler.ScalarStackUsageProbe "$work/src"
java -cp "$work/classes" dev.oreslang.compiler.ScalarNativeFramePressureProbe "$work/src"
java -cp "$work/classes" dev.oreslang.compiler.ScalarBlockStackCHarness
cat >"$work/src/driver.c" <<'C'
#include <stdint.h>
#include <assert.h>
extern int atto_block_guest(int64_t *out, int64_t x);
int main(void) {
    int64_t out=99;
    assert(atto_block_guest(&out,0)==0 && out==8256);
    assert(atto_block_guest(&out,-64)==0 && out==64);
    out=99;
    assert(atto_block_guest(&out,INT64_MAX)==70 && out==99);
    assert(atto_block_guest(&out,INT64_MIN)==70 && out==99);
    return 0;
}
C
count=0
for cc in gcc clang; do
  "$cc" --version | sed -n '1p'
  for opt in 0 2; do
    for sample in chain branch pressure; do
      dir="$work/$cc-O$opt-$sample"
      mkdir "$dir"
      cp "$work/src/$sample.c" "$dir/guest.c"
      (
        cd "$dir"
        "$cc" -std=c11 "-O$opt" -Wall -Wextra -Werror -pedantic -mno-red-zone -fno-stack-protector -fstack-usage -c guest.c -o guest.o
        test -f guest.su
        # Require exactly one static report for the expected leaf symbol.
        bytes="$(awk -F '\t' '$1 ~ /:atto_block_guest$/ && $2 ~ /^[0-9]+$/ && $3=="static" {n++; b=$2} END {if(n!=1 || NR!=1)exit 1;print b}' guest.su)"
        test "$bytes" -le 4096
        test -z "$(nm -u guest.o)"
        objdump -d guest.o > disassembly.txt
        grep -F '<atto_block_guest>:' disassembly.txt >/dev/null
        if grep -E '[[:space:]]call(q|l)?[[:space:]]' disassembly.txt; then exit 1; fi
        if [ "$sample" = pressure ]; then
          "$cc" -std=c11 "-O$opt" -Wall -Wextra -Werror "$work/src/driver.c" guest.o -o driver
          ./driver
        fi
        echo "SCALAR_FRAME_REPORT compiler=$cc opt=$opt sample=$sample static_bytes=$bytes leaf=yes red_zone=disabled"
      )
      count=$((count+1))
    done
  done
done
test "$count" -eq 12
echo "SCALAR_NATIVE_FRAME_GATE_PASS reports=12 pressure_runs=4 bound_bytes=4096"
