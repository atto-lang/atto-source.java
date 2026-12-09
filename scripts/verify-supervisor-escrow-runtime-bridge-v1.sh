#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

actual_head="$(git rev-parse HEAD)"
if [[ -n "${EXPECTED_HEAD:-}" && "$actual_head" != "$EXPECTED_HEAD" ]]; then
  printf 'WRONG_TESTED_HEAD expected=%s actual=%s\n' "$EXPECTED_HEAD" "$actual_head" >&2
  exit 5
fi
printf 'SUPERVISOR_TESTED_COMMIT=%s\n' "$actual_head"
java -version 2>&1 | head -n 3
javac -version 2>&1
mvn -version

verify_blob() {
  local path="$1" expected="$2" actual
  actual="$(git hash-object "$path")"
  if [[ "$actual" != "$expected" ]]; then
    printf 'BLOB_MISMATCH %s expected=%s got=%s\n' "$path" "$expected" "$actual" >&2
    exit 2
  fi
}
verify_blob src/main/java/dev/oreslang/runtime/SupervisorFailureEscrowV1.java 8e4506d620b4098150815e665b80a39232774d9e
verify_blob src/test/java/dev/oreslang/runtime/SupervisorRestartCohortFenceStandalone.java d5332565e557ab1388c1950e2d3b171cda051a35
verify_blob src/main/java/dev/oreslang/runtime/SupervisorFailureEscrowRuntimeBridgeV1.java 60bf5607d8d17f472fe257a0e2a3bd2836d954b4
verify_blob src/main/java/dev/oreslang/runtime/SupervisorControlIdentityV1.java 6eefa9324d3fd5ebdc2dd7dc28cb6bab06fdef78
verify_blob src/test/java/dev/oreslang/runtime/SupervisorControlIdentityV1Standalone.java 1e738e6ddc24be21dc45ec6098d31808f7088a4b
verify_blob src/main/java/dev/oreslang/runtime/ActorRuntime.java b8ae572328743ecedc1be7206f0a5b5608782e19
verify_blob src/main/java/dev/oreslang/runtime/SupervisorEscrowSubtreeRecoveryV1.java 31c0357647893d7a8f89d35d4308db7a1dfa89db
verify_blob src/test/java/dev/oreslang/runtime/SupervisorFailureEscrowRuntimeIntegrationTest.java e4cd763cf96e80470fb4731d04b96797b21f24ca
verify_blob src/test/java/dev/oreslang/runtime/SupervisorEscrowSubtreeRecoveryIntegrationTest.java ffa39475d96d55a284be3772168d896261cc64e3
verify_blob src/test/java/dev/oreslang/runtime/SupervisorEscrowDataAdmissionRaceStandalone.java 0d8e5a4eba9eff407b4c610ce09f1e2a1cd827d0
verify_blob src/test/java/dev/oreslang/runtime/SupervisorEscrowAdmissionLinearizationIntegrationTest.java 6a4255c3c21ae5427867273ae754a105a4004cdf

verify_blob src/main/java/dev/oreslang/runtime/SupervisorRecoveryQueueV1.java 600bdd6e7b6fac7a3de29041fcdc210317bc29f3
verify_blob src/test/java/dev/oreslang/runtime/SupervisorRecoveryQueueV1Standalone.java 05d729d8d51c39a61c3fdd576d02ad0267065dd7

verify_blob src/test/java/dev/oreslang/runtime/SupervisorEscrowInheritedChildRaceIntegrationTest.java 203e2bfeb9ccbe65302bda7da9260d12f94e4710

verify_blob src/main/java/dev/oreslang/runtime/ActorSupervisorRestartCircuit.java 18bf050ed991f68d0db0aa301016ccafba737a13
verify_blob src/test/java/dev/oreslang/runtime/ActorSupervisorRestartCircuitTest.java 61f0133fe34aaf063ae64740e1b7437eb6376edc
verify_blob src/test/java/dev/oreslang/runtime/ActorSupervisorRestartSignedWrapTest.java f964986439a57bbcf11ebc1ee5d030c452910155

# The existing dependency-free saturated-allocation host lane remains mandatory.
bash scripts/verify-supervisor-failure-escrow-v1.sh
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
javac -Xlint:all -Werror -d "$work" src/main/java/dev/oreslang/runtime/SupervisorControlIdentityV1.java src/test/java/dev/oreslang/runtime/SupervisorControlIdentityV1Standalone.java
java -cp "$work" dev.oreslang.runtime.SupervisorControlIdentityV1Standalone | tee "$work/control-id.txt"
grep -Fxq "PASS CONTROL_IDENTITY rounds=32 attempts=32768 admitted=4064 rejected=28704 invalid=500 post_exhaustion=32" "$work/control-id.txt"
javac -Xlint:all -Werror -d "$work" src/main/java/dev/oreslang/runtime/SupervisorFailureEscrowV1.java src/main/java/dev/oreslang/runtime/SupervisorRecoveryQueueV1.java src/test/java/dev/oreslang/runtime/SupervisorRecoveryQueueV1Standalone.java
java -cp "$work" dev.oreslang.runtime.SupervisorRecoveryQueueV1Standalone

# Compile the actual full ActorRuntime source tree and run all six real JUnit suites.
# Remove only the required report files so stale results cannot satisfy this run.
suites=(
  'SupervisorFailureEscrowRuntimeIntegrationTest:5'
  'SupervisorEscrowSubtreeRecoveryIntegrationTest:18'
  'SupervisorEscrowAdmissionLinearizationIntegrationTest:7'
  'SupervisorEscrowInheritedChildRaceIntegrationTest:7'
  'ActorSupervisorRestartCircuitTest:23'
  'ActorSupervisorRestartSignedWrapTest:6'
)
test_names=()
for spec in "${suites[@]}"; do
  suite="${spec%%:*}"
  test_names+=("$suite")
  rm -f -- "target/surefire-reports/TEST-dev.oreslang.runtime.${suite}.xml"
done
test_csv="$(IFS=,; echo "${test_names[*]}")"
mvn -B -q -Dtest="$test_csv" -DfailIfNoTests=true -Dsurefire.failIfNoSpecifiedTests=true test

for spec in "${suites[@]}"; do
  suite="${spec%%:*}"
  count="${spec##*:}"
  report="target/surefire-reports/TEST-dev.oreslang.runtime.${suite}.xml"
  [[ -s "$report" ]] || { echo "MISSING_SUREFIRE_REPORT: $suite" >&2; exit 3; }
  # Check attributes on the root suite header, not arbitrary output/testcase lines.
  header="$(grep -m1 '^<testsuite ' "$report")"
  for metric in "name=\"dev.oreslang.runtime.$suite\"" "tests=\"$count\"" 'errors="0"' 'failures="0"' 'skipped="0"'; do
    [[ " $header " == *" $metric "* || " $header " == *" $metric>"* ]] || {
      echo "BAD_SUREFIRE_METRIC: $suite $metric" >&2; exit 4;
    }
  done
done
echo 'PASS exact-source supervisor gate: 37 real ActorRuntime + 29 restart-circuit JUnit tests (66 total), 0 failed/errored/skipped'
test "$(git rev-parse HEAD)" = "$actual_head" || {
  echo 'GIT_HEAD_CHANGED_DURING_TEST' >&2; exit 6;
}
printf 'SUPERVISOR_VERIFIED_EXACT_HEAD=%s\n' "$actual_head"
