#!/usr/bin/env bash
# Dependency-free effect-closure and route reference gate; JDK 21+, no Maven or GitHub token.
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
  "$root/tools/formal-standalone/VerifyNominalHandlerMatch.java" \
  "$root/src/main/java/dev/oreslang/compiler/ExceptionalPathSidecarV1.java" \
  "$root/src/main/java/dev/oreslang/compiler/ExceptionalObligationSidecarV1.java" \
  "$root/tools/formal-standalone/VerifyObligationIssueWire.java" \
  "$root/tools/formal-standalone/VerifyCyclicObligationIssueWire.java" \
  "$root/tools/formal-standalone/VerifySingleRootWireParity.java" \
  "$root/src/main/java/dev/oreslang/compiler/NominalSnapshotMatchV1.java" \
  "$root/tools/formal-standalone/VerifyNominalSnapshotMatch.java" \
  "$root/src/main/java/dev/oreslang/compiler/NominalClaimLedgerV1.java" \
  "$root/tools/formal-standalone/VerifyNominalClaimLedger.java" \
  "$root/tools/formal-standalone/VerifyTrapClaimLedger.java" \
  "$root/src/main/java/dev/oreslang/compiler/NominalOccurrenceLedgerV1.java" \
  "$root/tools/formal-standalone/VerifyNominalOccurrenceLedger.java" \
  "$root/tools/formal-standalone/VerifyNominalCleanupOccurrence.java" \
  "$root/tools/formal-standalone/VerifyNominalRefusalOrigin.java" \
  "$root/tools/formal-standalone/VerifyNominalEmergencyContainment.java" \
  "$root/tools/formal-standalone/VerifyNominalHeapFailure.java" \
  "$root/tools/formal-standalone/ProbeEmergencyAllocations.java" \
  "$root/tools/formal-standalone/VerifyNominalSupervisorHandoff.java" \
  "$root/tools/formal-standalone/ProbeSupervisorHandoffAllocations.java"
java -Xmx256m -cp "$tmp" VerifyEffectClosure | tee "$tmp/effects.log"
grep -Fx 'PASS 9216 invocation-context checks' "$tmp/effects.log"
grep -Fx 'PASS 40 hostile diagnostic identity checks' "$tmp/effects.log"
grep -Fx 'PASS 8192 bounded effect admission decisions' "$tmp/effects.log"
grep -Fx 'PASS 98304 effect-closure roots + trap/FFI negative control (bounded model only)' "$tmp/effects.log"
java -Xmx256m -cp "$tmp" VerifyExceptionRoutes | tee "$tmp/routes.log"
grep -Fx 'PASS 141750 bounded route selections plus five controls (reference only)' "$tmp/routes.log"
java -Xmx256m -cp "$tmp" VerifyUnwindObligations
java -Xmx256m -cp "$tmp" VerifyRecoveryPostconditions
java -Xmx256m -cp "$tmp" VerifyExceptionalSites
java -Xmx256m -cp "$tmp" VerifyExceptionalSidecar
java -Xmx256m -cp "$tmp" VerifyCallOriginClosure
java -Xmx256m -cp "$tmp" VerifyExceptionalCallSidecar
java -Xmx256m -cp "$tmp" VerifyNominalHandlerMatch

java -Xmx256m -cp "$tmp" dev.oreslang.compiler.VerifyObligationIssueWire | tee "$tmp/obligation-issue.log"
grep -Fx 'PASS 18200 graphs/boundaries, 12876 admitted, 5324 rejected, 2712 transfer rows, 4 controls' "$tmp/obligation-issue.log"

java -Xmx256m -cp "$tmp" dev.oreslang.compiler.VerifyCyclicObligationIssueWire | tee "$tmp/obligation-cyclic.log"
grep -Fx 'PASS 5000 cyclic-capable graphs/boundaries, 3960 admitted, 1040 rejected, 512 transfer rows' "$tmp/obligation-cyclic.log"

java -Xmx256m -cp "$tmp" dev.oreslang.compiler.VerifySingleRootWireParity | tee "$tmp/single-root-wire.log"
grep -Fx 'PASS 48 single-root wire contracts, 32 distinct backend hints, 7 invalid units; SYNTHETIC_GRAPHS_ONLY' "$tmp/single-root-wire.log"

java -Xmx256m -cp "$tmp" dev.oreslang.compiler.VerifyNominalSnapshotMatch | tee "$tmp/nominal-snapshot.log"
grep -Fx 'PASS 315 rooted hierarchies, 23625 nominal decisions, 141750 unknown pin/partial checks, 7 controls; STRUCTURAL_ONLY' "$tmp/nominal-snapshot.log"

java -Xmx256m -cp "$tmp" dev.oreslang.compiler.VerifyNominalClaimLedger | tee "$tmp/nominal-claim.log"
grep -Fx 'PASS 70875 claim cases, 37017 admitted, 33858 denied; sibling, stale, partial and explicit discharge checks; STRUCTURAL_ONLY' "$tmp/nominal-claim.log"

java -Xmx256m -cp "$tmp" dev.oreslang.compiler.VerifyTrapClaimLedger | tee "$tmp/trap-claim-ledger.log"
grep -Fx 'PASS 5400 transition cases, 360 admitted, 30 trap conversions; STRUCTURAL_ONLY' "$tmp/trap-claim-ledger.log"

java -Xmx256m -cp "$tmp" dev.oreslang.compiler.VerifyNominalOccurrenceLedger | tee "$tmp/nominal-occurrence.log"
grep -Fx 'PASS 10000 repeated occurrence cycles; stale, foreign, exhaustion and sibling controls; STRUCTURAL_ONLY' "$tmp/nominal-occurrence.log"

java -Xmx256m -cp "$tmp" dev.oreslang.compiler.VerifyNominalCleanupOccurrence | tee "$tmp/nominal-cleanup.log"
grep -Fx 'PASS 2400 primary/cleanup/nested occurrence cases; STRUCTURAL_ONLY' "$tmp/nominal-cleanup.log"

java -Xmx256m -cp "$tmp" dev.oreslang.compiler.VerifyNominalRefusalOrigin | tee "$tmp/nominal-refusal.log"
grep -Fx 'PASS 3600 refusal origin and retry cases; STRUCTURAL_ONLY' "$tmp/nominal-refusal.log"

java -Xmx256m -cp "$tmp" dev.oreslang.compiler.VerifyNominalEmergencyContainment | tee "$tmp/nominal-emergency.log"
grep -Fx 'PASS 1200 injected OOM cases; capacity, sequence, reentry and success controls; STRUCTURAL_ONLY' "$tmp/nominal-emergency.log"

java -Xmx16m -cp "$tmp" dev.oreslang.compiler.VerifyNominalHeapFailure | tee "$tmp/nominal-heap-failure.log"
grep -Fx 'PASS JVM heap allocation failure at prepublication seam; STRUCTURAL_ONLY' "$tmp/nominal-heap-failure.log"

java -Xint -Xmx128m -cp "$tmp" dev.oreslang.compiler.ProbeEmergencyAllocations | tee "$tmp/nominal-emergency-allocations.log"
grep -Fx 'PASS 40000 measured emergency invocations; zero allocated bytes' "$tmp/nominal-emergency-allocations.log"

java -Xmx256m -cp "$tmp" dev.oreslang.compiler.VerifyNominalSupervisorHandoff | tee "$tmp/nominal-supervisor-handoff.log"
grep -Fx 'PASS 2000 four-contender supervisor handoffs; STRUCTURAL_ONLY' "$tmp/nominal-supervisor-handoff.log"

java -Xint -Xmx128m -cp "$tmp" dev.oreslang.compiler.ProbeSupervisorHandoffAllocations | tee "$tmp/nominal-supervisor-allocations.log"
grep -Fx 'PASS 30000 measured handoff operations; offer=0 claim=0 duplicate=0 bytes' "$tmp/nominal-supervisor-allocations.log"
