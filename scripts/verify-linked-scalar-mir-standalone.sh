#!/bin/sh
# Exact production MIR to native C, without Maven or the Atto frontend.
set -eu
root=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
mir="$root/src/main/java/dev/oreslang/compiler/LinkedScalarMir.java"
harness="$root/tools/formal-standalone/MirHarness.java"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT HUP INT TERM
printf 'MIR_BLOB %s\n' "$(git hash-object "$mir")"
printf 'HARNESS_BLOB %s\n' "$(git hash-object "$harness")"
java -version
javac --release 21 -Xlint:all -Werror -d "$work/classes" "$mir" "$harness"
cd "$work"
java -cp classes dev.oreslang.compiler.MirHarness > receipt.log
cat receipt.log
grep -Fx 'MIR_NEGATIVE_CONTROLS_PASS 11/11' receipt.log
grep -Fx 'MIR_NATIVE_PASS gcc accepted=4910 rejected=914 total=5824' receipt.log
grep -Fx 'MIR_NATIVE_PASS clang accepted=4910 rejected=914 total=5824' receipt.log
