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
verify_blob src/main/java/dev/oreslang/runtime/SupervisorFailureEscrowRuntimeBridgeV1.java 84e538f76c941416c2d136718051af8c82ee730f
verify_blob src/main/java/dev/oreslang/runtime/SupervisorControlIdentityV1.java 6eefa9324d3fd5ebdc2dd7dc28cb6bab06fdef78
verify_blob src/test/java/dev/oreslang/runtime/SupervisorControlIdentityV1Standalone.java 1e738e6ddc24be21dc45ec6098d31808f7088a4b
verify_blob src/main/java/dev/oreslang/runtime/ActorRuntime.java f236c34d1f82df29933f7b6652e1b0c00389a97d
verify_blob src/main/java/dev/oreslang/runtime/SupervisorEscrowSubtreeRecoveryV1.java 9a1935c27c1d7f3726b24cacd9712b6329f76996
verify_blob src/test/java/dev/oreslang/runtime/SupervisorFailureEscrowRuntimeIntegrationTest.java e4cd763cf96e80470fb4731d04b96797b21f24ca
verify_blob src/test/java/dev/oreslang/runtime/SupervisorEscrowSubtreeRecoveryIntegrationTest.java 5ff0c11c0697e74b6f40365f1cb4b9419a95039d
verify_blob src/test/java/dev/oreslang/runtime/SupervisorEscrowDataAdmissionRaceStandalone.java 0d8e5a4eba9eff407b4c610ce09f1e2a1cd827d0
verify_blob src/test/java/dev/oreslang/runtime/SupervisorEscrowAdmissionLinearizationIntegrationTest.java 30eb6fe3bb44a304f1182a4c5759fc76e5ce415f

verify_blob src/main/java/dev/oreslang/runtime/SupervisorRecoveryQueueV1.java 600bdd6e7b6fac7a3de29041fcdc210317bc29f3
verify_blob src/test/java/dev/oreslang/runtime/SupervisorRecoveryQueueV1Standalone.java 05d729d8d51c39a61c3fdd576d02ad0267065dd7

verify_blob src/test/java/dev/oreslang/runtime/SupervisorEscrowInheritedChildRaceIntegrationTest.java 203e2bfeb9ccbe65302bda7da9260d12f94e4710

verify_blob src/main/java/dev/oreslang/runtime/CohortPublicationV1.java 3d7a7c1e68f43a80c87a07ac35885e603befee71
verify_blob src/test/java/dev/oreslang/runtime/CohortPublicationV1Standalone.java 5fc7ef802f3d0ee3b621ac4432d9001c5eb37e7c
verify_blob src/test/java/dev/oreslang/runtime/CohortOwnedPublicationV1Standalone.java cf8dda9d786e03d6c138cb74c346ec0458e77f8f
verify_blob src/main/java/dev/oreslang/runtime/CohortStagingClaimV1.java da8ee01dbaf66c3f8ce2d365a2a7be511adc8a5b
verify_blob src/test/java/dev/oreslang/runtime/CleanupFenceCheck.java ec5e1191538d25c7b7f425d949d3fea19cea724b
verify_blob src/test/java/dev/oreslang/runtime/ReleaseReceiptCheck.java d0682a70b6a2fe2b0bdd78af2d3ed31d27528305
verify_blob src/test/java/dev/oreslang/runtime/BoundRosterCheck.java 5c0867fdb51664ef79c215af63a4f3ede1ca02de
verify_blob src/test/java/dev/oreslang/runtime/PreparedAuthorityCheck.java aaeb810a7d2554507ddc395c81dcd60ee3687b5f
verify_blob src/test/java/dev/oreslang/runtime/UniqueReservationCheck.java 5580bf2e8713a1f1afec5f67a5edb99c24759cc0
verify_blob src/test/java/dev/oreslang/runtime/CohortStagingClaimV1Standalone.java ae385289e3462bc1be9f954018d1f452b80ff28e
verify_blob src/test/java/dev/oreslang/runtime/CohortStagingTraceCheck.java b5da8f2aae71837f50c10a241488b77d6eba3934
verify_blob src/main/java/dev/oreslang/runtime/ActorSupervisorRestartCircuit.java 0b7a5a1f01e6c116a2fcaa0890f431d116762c8b
verify_blob src/test/java/dev/oreslang/runtime/ActorSupervisorRestartCircuitTest.java ad765c38bc63dc5c07edd69a300c0c09f0e9c33f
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

javac -Xlint:all -Werror -d "$work" src/main/java/dev/oreslang/runtime/CohortStagingClaimV1.java src/main/java/dev/oreslang/runtime/CohortPublicationV1.java src/test/java/dev/oreslang/runtime/CohortStagingClaimV1Standalone.java
java -cp "$work" dev.oreslang.runtime.CohortStagingClaimV1Standalone | tee "$work/cohort-staging.txt"
grep -Fxq 'PASS COHORT_STAGING rounds=256 claims=2048 denied=3968' "$work/cohort-staging.txt"
javac -Xlint:all -Werror -cp "$work" -d "$work" src/test/java/dev/oreslang/runtime/CohortStagingTraceCheck.java
java -cp "$work" dev.oreslang.runtime.CohortStagingTraceCheck | tee "$work/cohort-staging-traces.txt"
grep -Fxq 'PASS COHORT_STAGING_TRACES histories=32768 transitions=163840 accepted=23417 denied=140423' "$work/cohort-staging-traces.txt"

javac -Xlint:all -Werror -d "$work" src/main/java/dev/oreslang/runtime/CohortStagingClaimV1.java src/main/java/dev/oreslang/runtime/CohortPublicationV1.java src/test/java/dev/oreslang/runtime/CohortPublicationV1Standalone.java src/test/java/dev/oreslang/runtime/CohortOwnedPublicationV1Standalone.java
java -cp "$work" dev.oreslang.runtime.CohortPublicationV1Standalone | tee "$work/cohort-publication.txt"
grep -Fxq 'PASS COHORT_PUBLICATION rounds=256 competing_commits=512 reader_snapshots=262144 denied_preparations=1792' "$work/cohort-publication.txt"

java -cp "$work" dev.oreslang.runtime.CohortOwnedPublicationV1Standalone | tee "$work/owned-publication.txt"
grep -Fxq 'PASS OWNED_COHORT_PUBLICATION rounds=256 ownership_races=85 stale_cleanup=256' "$work/owned-publication.txt"
grep -Fxq 'PASS OWNED_PUBLICATION_TRACES histories=32768 transitions=163840 accepted=53208 denied=110632' "$work/owned-publication.txt"
grep -Fxq 'PASS SHARED_CLAIM_PUBLICATION races=128 denied_transitions=5' "$work/owned-publication.txt"
javac -Xlint:all -Werror -cp "$work" -d "$work" src/test/java/dev/oreslang/runtime/UniqueReservationCheck.java
java -cp "$work" dev.oreslang.runtime.UniqueReservationCheck | tee "$work/unique-reservation.txt"
grep -Fxq 'PASS UNIQUE_RESERVATION rounds=256 competitors=2048 winners=256 losers=1792 wrong_episode=256 replay_denials=640' "$work/unique-reservation.txt"
javac -Xlint:all -Werror -cp "$work" -d "$work" src/test/java/dev/oreslang/runtime/CleanupFenceCheck.java
java -cp "$work" dev.oreslang.runtime.CleanupFenceCheck | tee "$work/cleanup-fence.txt"
grep -Fxq 'PASS CLEANUP_FENCE publish_cleanup_races=256 issue_cleanup_races=256 forced_orderings=256' "$work/cleanup-fence.txt"
javac -Xlint:all -Werror -cp "$work" -d "$work" src/test/java/dev/oreslang/runtime/ReleaseReceiptCheck.java
java -cp "$work" dev.oreslang.runtime.ReleaseReceiptCheck | tee "$work/release-receipt.txt"
grep -Fxq 'PASS RELEASE_RECEIPT reconciliation_races=256 foreign_receipts=256 unconfirmed_rejections=256 published_rejections=256' "$work/release-receipt.txt"
javac -Xlint:all -Werror -cp "$work" -d "$work" src/test/java/dev/oreslang/runtime/BoundRosterCheck.java
java -cp "$work" dev.oreslang.runtime.BoundRosterCheck | tee "$work/bound-roster.txt"
grep -Fxq 'PASS BOUND_ROSTER rounds=256 unbound_denials=256 foreign_token_denials=256 wrong_episode_denials=256 foreign_claim_denials=256' "$work/bound-roster.txt"
javac -Xlint:all -Werror -cp "$work" -d "$work" src/test/java/dev/oreslang/runtime/PreparedAuthorityCheck.java
java -cp "$work" dev.oreslang.runtime.PreparedAuthorityCheck | tee "$work/prepared-authority.txt"
grep -Fxq 'PASS PREPARED_AUTHORITY races=256 null_permit=256 null_ticket=256 wrong_episode=256 foreign_claim=256 foreign_registry=256 stale_cleanup=256' "$work/prepared-authority.txt"

# Compile the actual full ActorRuntime source tree and run all six real JUnit suites.
# Remove only the required report files so stale results cannot satisfy this run.
suites=(
  'SupervisorFailureEscrowRuntimeIntegrationTest:5'
  'SupervisorEscrowSubtreeRecoveryIntegrationTest:21'
  'SupervisorEscrowAdmissionLinearizationIntegrationTest:7'
  'SupervisorEscrowInheritedChildRaceIntegrationTest:7'
  'ActorSupervisorRestartCircuitTest:26'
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
echo 'PASS exact-source supervisor gate: 40 real ActorRuntime + 32 restart-circuit JUnit tests (72 total), 0 failed/errored/skipped'
test "$(git rev-parse HEAD)" = "$actual_head" || {
  echo 'GIT_HEAD_CHANGED_DURING_TEST' >&2; exit 6;
}
printf 'SUPERVISOR_VERIFIED_EXACT_HEAD=%s\n' "$actual_head"
