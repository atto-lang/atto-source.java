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
verify_blob src/main/java/dev/oreslang/runtime/SupervisorFailureEscrowV1.java de75c2b5fa589bb44c22bb4078eb45c38f54498f
verify_blob src/main/java/dev/oreslang/runtime/SupervisorFailureEscrowRuntimeBridgeV1.java fb9b2a44a5616e63454dddf860a425ae4c4c2af1
verify_blob src/main/java/dev/oreslang/runtime/SupervisorControlIdentityV1.java 6eefa9324d3fd5ebdc2dd7dc28cb6bab06fdef78
verify_blob src/test/java/dev/oreslang/runtime/SupervisorControlIdentityV1Standalone.java 1e738e6ddc24be21dc45ec6098d31808f7088a4b
verify_blob src/main/java/dev/oreslang/runtime/ActorRuntime.java d3fe76332a478d5ff5b77f6f95f9dfc46e8c5add
verify_blob src/main/java/dev/oreslang/runtime/SupervisorEscrowSubtreeRecoveryV1.java 9c82f57b13c0313ad21048566be1cb158a1f3213
verify_blob src/test/java/dev/oreslang/runtime/SupervisorFailureEscrowRuntimeIntegrationTest.java e4cd763cf96e80470fb4731d04b96797b21f24ca
verify_blob src/test/java/dev/oreslang/runtime/SupervisorEscrowSubtreeRecoveryIntegrationTest.java 99f5f33752cdaca86602d2fef4d3dd4750abdec6
verify_blob src/test/java/dev/oreslang/runtime/SupervisorEscrowDataAdmissionRaceStandalone.java 0d8e5a4eba9eff407b4c610ce09f1e2a1cd827d0
verify_blob src/test/java/dev/oreslang/runtime/SupervisorEscrowAdmissionLinearizationIntegrationTest.java 6a4255c3c21ae5427867273ae754a105a4004cdf

verify_blob src/main/java/dev/oreslang/runtime/SupervisorRecoveryQueueV1.java 600bdd6e7b6fac7a3de29041fcdc210317bc29f3
verify_blob src/test/java/dev/oreslang/runtime/SupervisorRecoveryQueueV1Standalone.java 05d729d8d51c39a61c3fdd576d02ad0267065dd7

verify_blob src/test/java/dev/oreslang/runtime/SupervisorEscrowInheritedChildRaceIntegrationTest.java ad6ae8f6462d18a850db38400424f1de8693886c

verify_blob src/main/java/dev/oreslang/runtime/ActorSupervisorRestartCircuit.java 3f057fab01179f7f733ad403b213f5e77258681b

verify_blob contracts/v1/ACTOR_SUPERVISOR_RESTART_V1.md 9c6497d1c784030ee8bbc3cd941e4eff24021ce1
verify_blob src/main/java/dev/oreslang/runtime/ActorRestartActivation.java 4e3c37890be488a0a03ed29692c377ffe5f901c0
verify_blob src/test/java/dev/oreslang/runtime/ActorRestartActivationSmoke.java f865f56318a5a9389778f0c60021ecd53aa4a8a6
verify_blob src/test/java/dev/oreslang/runtime/ActorSupervisorRestartCircuitTest.java 927ce0b417a9249ac5740dd74c72759d4a4c3d1f
verify_blob src/test/java/dev/oreslang/runtime/ActorSupervisorRestartSignedWrapTest.java f964986439a57bbcf11ebc1ee5d030c452910155

verify_blob src/main/java/dev/oreslang/runtime/ActorUnpublishedCleanupV1.java ce9b2b2db1306a94e7d33e58899e915bd9f39815
verify_blob src/test/java/dev/oreslang/runtime/ActorUnpublishedCleanupV1Standalone.java 746ae3f1cc6e668b6ce16d347f61388f6e3e7702

verify_blob src/test/java/dev/oreslang/runtime/RestartInitializationModelV1Standalone.java e2e4258e8c0c236257c67956f20d009dd7e5027f

verify_blob src/test/java/dev/oreslang/runtime/SingleSlotPublicationSmoke.java ce56d14a31dd96a8bca84b348cb8e2bef28ffdc2

verify_blob src/test/java/dev/oreslang/runtime/RestartBoundMemberSmoke.java f5d45aeb26f9b4836edec2ab9b6a935e5c050e79

verify_blob src/test/java/dev/oreslang/runtime/RestartTerminationFenceSmoke.java d3dce7467223b18ee3518a1aa708099d6430c5bd

verify_blob src/test/java/dev/oreslang/runtime/RestartDeferredCommitSmoke.java 2b69f47eb8f3ee9684afa344c97ae456d4573c70

verify_blob src/test/java/dev/oreslang/runtime/ActorUnpublishedQuarantineSmoke.java 390b4fa729b0aa915f07bacd322786c5a821257b

verify_blob formal/director/MemoryReleaseModel.java 4926cffcff01390354a3ebccd49b6e5c3b99413a
verify_blob formal/director/memory_release_model.c 649547559eb176c82a94ff9c08f4f9b72cdaa1af

verify_blob src/main/java/dev/oreslang/runtime/ActorReclamationBarrierV1.java fedf3a7f583681b2df1bde349e6d2c461f464ccf
verify_blob src/test/java/dev/oreslang/runtime/ActorReclamationBarrierSmoke.java 56c288bd83ac58bdc5c5839759bf0f48adb1019c
verify_blob formal/director/memory_release_model.mjs f4c6848d86357d008ede3d6f34b7f2dd1336b862

verify_blob src/test/java/dev/oreslang/runtime/ActorTerminalDrainSmoke.java 71fdecf34ec839e5b418ec8d087090bf607b9e13

# The existing dependency-free saturated-allocation host lane remains mandatory.
bash scripts/verify-supervisor-failure-escrow-v1.sh
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
javac -Xlint:all -Werror -d "$work" src/main/java/dev/oreslang/runtime/SupervisorControlIdentityV1.java src/test/java/dev/oreslang/runtime/SupervisorControlIdentityV1Standalone.java
java -cp "$work" dev.oreslang.runtime.SupervisorControlIdentityV1Standalone | tee "$work/control-id.txt"
grep -Fxq "PASS CONTROL_IDENTITY rounds=32 attempts=32768 admitted=4064 rejected=28704 invalid=500 post_exhaustion=32" "$work/control-id.txt"
javac -Xlint:all -Werror -d "$work" src/main/java/dev/oreslang/runtime/SupervisorFailureEscrowV1.java src/main/java/dev/oreslang/runtime/SupervisorRecoveryQueueV1.java src/test/java/dev/oreslang/runtime/SupervisorRecoveryQueueV1Standalone.java
java -cp "$work" dev.oreslang.runtime.SupervisorRecoveryQueueV1Standalone

javac -Xlint:all -Werror -d "$work" src/main/java/dev/oreslang/runtime/ActorRestartActivation.java src/test/java/dev/oreslang/runtime/ActorRestartActivationSmoke.java
java -cp "$work" dev.oreslang.runtime.ActorRestartActivationSmoke | tee "$work/cohort-activation.txt"
grep -Fxq 'PASS COHORT_ACTIVATION cases=1012 checks=181504 quarantines=6132 commit_abort_races=256' "$work/cohort-activation.txt"

javac -Xlint:all -Werror -d "$work" src/main/java/dev/oreslang/runtime/ActorUnpublishedCleanupV1.java src/test/java/dev/oreslang/runtime/ActorUnpublishedCleanupV1Standalone.java
java -cp "$work" dev.oreslang.runtime.ActorUnpublishedCleanupV1Standalone | tee "$work/unpublished-cleanup.txt"
grep -Fxq 'PASS UNPUBLISHED_CLEANUP cases=31 attempts=98 self_suppression=1' "$work/unpublished-cleanup.txt"

javac -Xlint:all -Werror -d "$work" src/test/java/dev/oreslang/runtime/RestartInitializationModelV1Standalone.java
java -cp "$work" dev.oreslang.runtime.RestartInitializationModelV1Standalone | tee "$work/restart-init-model.txt"
grep -Fxq 'PASS RESTART_INIT_MODEL states=10 transitions=31 violations=0 mutants=5' "$work/restart-init-model.txt"

javac -Xlint:all -Werror -d "$work" src/main/java/dev/oreslang/runtime/ActorRestartActivation.java src/test/java/dev/oreslang/runtime/SingleSlotPublicationSmoke.java
java -cp "$work" dev.oreslang.runtime.SingleSlotPublicationSmoke | tee "$work/single-slot.txt"
grep -Fxq 'PASS SINGLE_SLOT_PUBLICATION cases=8192 checks=98304' "$work/single-slot.txt"

javac -Xlint:all -Werror -d "$work" src/main/java/dev/oreslang/runtime/ActorRestartActivation.java src/test/java/dev/oreslang/runtime/RestartBoundMemberSmoke.java
java -cp "$work" dev.oreslang.runtime.RestartBoundMemberSmoke | tee "$work/bound-cohort.txt"
grep -Fxq 'PASS BOUND_COHORT cases=510 checks=71060 commit_abort_races=256' "$work/bound-cohort.txt"

javac -Xlint:all -Werror -d "$work" src/main/java/dev/oreslang/runtime/ActorRestartActivation.java src/test/java/dev/oreslang/runtime/RestartTerminationFenceSmoke.java
java -cp "$work" dev.oreslang.runtime.RestartTerminationFenceSmoke | tee "$work/termination-fence.txt"
grep -Fxq 'PASS TERMINATION_FENCE cases=1020 checks=40432 commit_termination_races=512' "$work/termination-fence.txt"

javac -Xlint:all -Werror -d "$work" src/main/java/dev/oreslang/runtime/ActorRestartActivation.java src/test/java/dev/oreslang/runtime/RestartDeferredCommitSmoke.java
java -cp "$work" dev.oreslang.runtime.RestartDeferredCommitSmoke | tee "$work/deferred-commit.txt"
grep -Fxq 'PASS DEFERRED_COMMIT cases=1020 checks=39425 release_abort_races=512' "$work/deferred-commit.txt"

javac -Xlint:all -Werror -d "$work" src/main/java/dev/oreslang/runtime/ActorUnpublishedCleanupV1.java src/test/java/dev/oreslang/runtime/ActorUnpublishedQuarantineSmoke.java
java -cp "$work" dev.oreslang.runtime.ActorUnpublishedQuarantineSmoke | tee "$work/unpublished-quarantine.txt"
grep -Fxq 'PASS UNPUBLISHED_QUARANTINE cases=62 checks=641 attempts=196 quarantined=57 refunded=5' "$work/unpublished-quarantine.txt"

javac -Xlint:all -Werror -d "$work" formal/director/MemoryReleaseModel.java
java -cp "$work" MemoryReleaseModel > "$work/memory-java.txt"
cc -std=c17 -Wall -Wextra -Werror -O2 formal/director/memory_release_model.c -o "$work/memory-native"
"$work/memory-native" > "$work/memory-native.txt"
cmp "$work/memory-java.txt" "$work/memory-native.txt"
test "$(wc -l < "$work/memory-java.txt")" -eq 8450
printf '%s  %s\n' 5cc51f9f3f62eb64bd8f13120f2f8cfca5bae76a3ab542ec98ea84cdc6280c1f "$work/memory-java.txt" | sha256sum -c -

javac -Xlint:all -Werror -d "$work" src/main/java/dev/oreslang/runtime/ActorReclamationBarrierV1.java src/test/java/dev/oreslang/runtime/ActorReclamationBarrierSmoke.java
java -cp "$work" dev.oreslang.runtime.ActorReclamationBarrierSmoke | tee "$work/active-reclamation.txt"
grep -Fxq 'PASS ACTIVE_RECLAMATION histories=65536 transitions=524288 checks=2097152' "$work/active-reclamation.txt"
node formal/director/memory_release_model.mjs > "$work/memory-js.txt"
cmp "$work/memory-java.txt" "$work/memory-js.txt"

javac -Xlint:all -Werror -d "$work" src/main/java/dev/oreslang/runtime/ActorReclamationBarrierV1.java src/test/java/dev/oreslang/runtime/ActorTerminalDrainSmoke.java
java -cp "$work" dev.oreslang.runtime.ActorTerminalDrainSmoke | tee "$work/terminal-drain.txt"
grep -Fxq 'PASS TERMINAL_DRAIN histories=279936 transitions=1959552 checks=7838208' "$work/terminal-drain.txt"

# Compile the actual full ActorRuntime source tree and run real JUnit tests.
mvn -B -q -Dtest=SupervisorFailureEscrowRuntimeIntegrationTest,SupervisorEscrowSubtreeRecoveryIntegrationTest,SupervisorEscrowAdmissionLinearizationIntegrationTest,SupervisorEscrowInheritedChildRaceIntegrationTest,ActorSupervisorRestartCircuitTest,ActorSupervisorRestartSignedWrapTest -DfailIfNoTests=true test

for spec in 'SupervisorFailureEscrowRuntimeIntegrationTest:5' 'SupervisorEscrowSubtreeRecoveryIntegrationTest:20' 'SupervisorEscrowAdmissionLinearizationIntegrationTest:7' 'SupervisorEscrowInheritedChildRaceIntegrationTest:11' 'ActorSupervisorRestartCircuitTest:21' 'ActorSupervisorRestartSignedWrapTest:6'; do
  suite="${spec%%:*}"
  count="${spec##*:}"
  report="target/surefire-reports/TEST-dev.oreslang.runtime.${suite}.xml"
  [[ -s "$report" ]] || { echo "MISSING_SUREFIRE_REPORT: $suite" >&2; exit 3; }
  for metric in "tests=\"$count\"" 'errors="0"' 'failures="0"' 'skipped="0"'; do
    grep -Fq "$metric" "$report" || { echo "BAD_SUREFIRE_METRIC: $suite $metric" >&2; exit 4; }
  done
done
echo 'PASS exact-source supervisor runtime bridge: 43 real ActorRuntime plus 27 restart-circuit JUnit tests, 0 failed/errored/skipped'
test "$(git rev-parse HEAD)" = "$actual_head" || {
  echo 'GIT_HEAD_CHANGED_DURING_TEST' >&2; exit 6;
}
printf 'SUPERVISOR_VERIFIED_EXACT_HEAD=%s\n' "$actual_head"
