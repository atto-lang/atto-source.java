#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
javac -Xlint:all -Werror -d "$work" src/main/java/dev/atto/compiler/lifetime/LifetimeRegionsV1.java src/main/java/dev/atto/compiler/lifetime/SharedReturnLifetimeV1.java verification/SharedReturnLifetimeV1Proof.java
java -cp "$work" SharedReturnLifetimeV1Proof | tee "$work/log"
grep -Fx 'shared-return cases=497664 accepted=139320 infeasible=215496 unproven=142848 coincident-mask-denials=35712' "$work/log"
grep -Fx 'SHARED_RETURN_FULL_WIDTH_PASS cases=259 accepted=129 unproven=64 infeasible=64 malformed=2' "$work/log"
