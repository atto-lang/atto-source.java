#!/usr/bin/env bash
# Dependency-free effect-closure model gate; JDK 21+, no Maven or GitHub token.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
javac -Xlint:all -Werror -d "$tmp" \
  "$root/src/main/java/dev/oreslang/types/EffectContracts.java" \
  "$root/tools/formal-standalone/VerifyEffectClosure.java" \
  "$root/tools/formal-standalone/VerifyExceptionRoutes.java" \
  "$root/tools/formal-standalone/VerifyUnwindObligations.java" \
  "$root/tools/formal-standalone/VerifyRecoveryPostconditions.java" \
  "$root/src/main/java/dev/oreslang/compiler/ExceptionalSiteSkeletonV1.java" \
  "$root/tools/formal-standalone/VerifyExceptionalSites.java" \
  "$root/src/main/java/dev/oreslang/compiler/ExceptionalSiteSidecarV1.java" \
  "$root/tools/formal-standalone/VerifyExceptionalSidecar.java" \
  "$root/tools/formal-standalone/VerifyCallOriginClosure.java" \
  "$root/src/main/java/dev/oreslang/compiler/ExceptionalCallSidecarV1.java" \
  "$root/tools/formal-standalone/VerifyExceptionalCallSidecar.java" \
  "$root/src/main/java/dev/oreslang/compiler/NominalHandlerMatchV1.java" \
  "$root/tools/formal-standalone/VerifyNominalHandlerMatch.java"
java -cp "$tmp" VerifyEffectClosure
java -Xmx256m -cp "$tmp" VerifyExceptionRoutes
java -Xmx256m -cp "$tmp" VerifyUnwindObligations
java -Xmx256m -cp "$tmp" VerifyRecoveryPostconditions
java -Xmx256m -cp "$tmp" VerifyExceptionalSites
java -Xmx256m -cp "$tmp" VerifyExceptionalSidecar
java -Xmx256m -cp "$tmp" VerifyCallOriginClosure
java -Xmx256m -cp "$tmp" VerifyExceptionalCallSidecar
java -Xmx256m -cp "$tmp" VerifyNominalHandlerMatch
