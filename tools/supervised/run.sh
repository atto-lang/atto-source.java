#!/usr/bin/env bash
set -euo pipefail
test "$#" -eq 1
root=$(cd "$(dirname "$0")/../.." && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
python3 -B "$root/tools/supervised_actor_aot.py" "$1" > "$work/AttoGeneratedMain.java"
runtime="$root/src/main/java/dev/oreslang/runtime"
java -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2 -m jdk.compiler/com.sun.tools.javac.Main \
    -proc:none -d "$work" "$runtime/ActorSpawnReservation.java" \
    "$runtime/ActorReceiveAdmission.java" "$root/tools/supervised/StaticWorkers.java" \
    "$work/AttoGeneratedMain.java"
java -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2 -cp "$work" dev.oreslang.runtime.AttoGeneratedMain
