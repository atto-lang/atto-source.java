#!/usr/bin/env bash
# Dependency-free effect-closure and route reference gate; JDK 21+, no Maven or GitHub token.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
javac -Xlint:all -Werror -d "$tmp" \
  "$root/src/main/java/dev/oreslang/types/EffectContracts.java" \
  "$root/tools/formal-standalone/VerifyEffectClosure.java" \
  "$root/tools/formal-standalone/VerifyExceptionRoutes.java"
java -Xmx256m -cp "$tmp" VerifyEffectClosure | tee "$tmp/effects.log"
grep -Fx 'PASS 9216 invocation-context checks' "$tmp/effects.log"
grep -Fx 'PASS 40 hostile diagnostic identity checks' "$tmp/effects.log"
grep -Fx 'PASS 8192 bounded effect admission decisions' "$tmp/effects.log"
grep -Fx 'PASS 98304 effect-closure roots + trap/FFI negative control (bounded model only)' "$tmp/effects.log"
java -Xmx256m -cp "$tmp" VerifyExceptionRoutes | tee "$tmp/routes.log"
grep -Fx 'PASS 141750 bounded route selections plus five controls (reference only)' "$tmp/routes.log"
