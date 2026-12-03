#!/usr/bin/env bash
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
check_smt() {
  local file="$1" unsats="$2" sats="$3"
  { for ((i=0;i<unsats;i++)); do echo unsat; done; for ((i=0;i<sats;i++)); do echo sat; done; } > "$tmp/expected"
  timeout 120 z3 -smt2 "$file" | tee "$tmp/actual"
  diff -u "$tmp/expected" "$tmp/actual"
}
check_smt formal/NestedFrameConservationInduction.smt2 7 4
check_smt formal/ExecutionEpochMintInduction.smt2 5 3
check_smt formal/FrameQuotaMachineArithmetic.smt2 5 4
node formal/NestedFrameConservationReference.mjs | tee "$tmp/actual"
printf '%s\n' 'NESTED_FRAME_REFERENCE_PASS {"localStates":15,"productStates":225,"edges":3150,"accepted":1260,"denied":1890,"mutationWitnessOpportunities":{"releaseOnSuspend":210,"cancelOnlyTop":360,"finishWithChild":180,"foreignRetirement":420}}' > "$tmp/expected"
diff -u "$tmp/expected" "$tmp/actual"
node formal/FrameSettlementLinearizabilityReference.mjs | tee "$tmp/actual"
printf '%s\n' 'FRAME_SETTLEMENT_LINEARIZABILITY_PASS {"schedules":1680,"histories":241920,"overlapping":241056,"nonlinearizable":0,"rejectedMutants":{"staleSettlement":73332,"wrongRejection":180084,"foreignRetirement":100914,"duplicateRelease":156240}}' > "$tmp/expected"
diff -u "$tmp/expected" "$tmp/actual"
echo FRAME_REFERENCE_STACK_PASS
mvn -B -ntp -P!native-thread-unix -Dores.runtime.carriers=native -DfailIfNoTests=true -Dsurefire.failIfNoSpecifiedTests=true -Dtest=SharedChannelMultislotCorpusTest,GenericChannelWidthDifferentialTest,IncrementalCleanBuildHistoryTest,IncrementalGuestDifferentialTest,IncrementalCacheResetTest,IncrementalCacheClearRaceTest,IncrementalPackageLayoutIsolationTest,StrictAttoLinkedGraphTest clean test | tee "$tmp/junit"
for item in SharedChannelMultislotCorpusTest:5 GenericChannelWidthDifferentialTest:2 IncrementalCleanBuildHistoryTest:2 IncrementalGuestDifferentialTest:1 IncrementalCacheResetTest:2 IncrementalCacheClearRaceTest:1 IncrementalPackageLayoutIsolationTest:10 StrictAttoLinkedGraphTest:8; do
  report="target/surefire-reports/TEST-dev.oreslang.${item%:*}.xml"
  test -s "$report"
  root="$(grep -m1 '<testsuite ' "$report")"
  for attr in "tests=\"${item#*:}\"" 'failures="0"' 'errors="0"' 'skipped="0"'; do
    [[ "$root" == *"$attr"* ]]
  done
done
test "$(grep -c '^CHANNEL_CORPUS_PASS ' "$tmp/junit")" = 10
for profile in strict legacy; do
  grep -Fx "INCREMENTAL_CLEAN_HISTORY_PASS profile=$profile accepted=24 rejected=24 resets=8 guestExecutions=48" "$tmp/junit"
done
echo CHANNEL_INCREMENTAL_JUNIT_PASS tests=31
