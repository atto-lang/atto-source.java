#!/usr/bin/env bash
set -euo pipefail
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
run_smt() {
  local path="$1" hash="$2" unsat_count="$3" sat_count="$4"
  test "$(git hash-object "$path")" = "$hash"
  { for ((i=0;i<unsat_count;i++)); do echo unsat; done
    for ((i=0;i<sat_count;i++)); do echo sat; done; } >"$tmp/expected"
  timeout 60s z3 -smt2 "$path" | tee "$tmp/actual"
  diff -u "$tmp/expected" "$tmp/actual"
}
run_smt formal/ExecutionEpochMintInduction.smt2 29e2f3f39485d70fea724b6fa8cb1cb42c0578f1 5 3
run_smt formal/FrameQuotaMachineArithmetic.smt2 e520feaedf64913694d7e3c2679dc6461b643daa 5 4
run_smt formal/NestedFrameConservationInduction.smt2 132a4c35fafba137fb622b42e3a871c3ebb17cc0 7 4
test "$(git hash-object formal/FrameSettlementLinearizabilityReference.mjs)" = be606796c595eb5cdae04a9b2c303737e1749238
actual="$(timeout 60s node formal/FrameSettlementLinearizabilityReference.mjs)"
test "$actual" = 'FRAME_SETTLEMENT_LINEARIZABILITY_PASS {"schedules":1680,"histories":241920,"overlapping":241056,"nonlinearizable":0,"rejectedMutants":{"staleSettlement":73332,"wrongRejection":180084,"foreignRetirement":100914,"duplicateRelease":156240}}'
printf '%s\n' "$actual"
test "$(git hash-object formal/NestedFrameConservationReference.mjs)" = 1b7f202c67cea5ece9e67fd338ca8648bcb23c97
actual="$(timeout 60s node formal/NestedFrameConservationReference.mjs)"
test "$actual" = 'NESTED_FRAME_REFERENCE_PASS {"localStates":15,"productStates":225,"edges":3150,"accepted":1260,"denied":1890,"mutationWitnessOpportunities":{"releaseOnSuspend":210,"cancelOnlyTop":360,"finishWithChild":180,"foreignRetirement":420}}'
printf '%s\n' "$actual"
echo 'FRAME_REFERENCE_SUITE_PASS abstract_only=true smt=28'
