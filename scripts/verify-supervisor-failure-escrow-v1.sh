#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
source_path='src/main/java/dev/oreslang/runtime/SupervisorFailureEscrowV1.java'
test_path='src/test/java/dev/oreslang/runtime/SupervisorFailureEscrowV1Standalone.java'
source_blob='de75c2b5fa589bb44c22bb4078eb45c38f54498f'
test_blob='b0b752af617fb29663977221e61a6a8c6f3e13c9'
race_path='src/test/java/dev/oreslang/runtime/SupervisorEscrowDataAdmissionRaceStandalone.java'
race_blob='0d8e5a4eba9eff407b4c610ce09f1e2a1cd827d0'
atomic_path='src/test/java/dev/oreslang/runtime/SupervisorAtomicChildAdmissionStandalone.java'
atomic_blob='284532af34835a01fca70cf682c0206c39b5af69'
[[ "$(git hash-object "$source_path")" == "$source_blob" ]] || { echo 'SOURCE_BLOB_MISMATCH' >&2; exit 2; }
[[ "$(git hash-object "$test_path")" == "$test_blob" ]] || { echo 'TEST_BLOB_MISMATCH' >&2; exit 2; }
[[ "$(git hash-object "$race_path")" == "$race_blob" ]] || { echo 'RACE_BLOB_MISMATCH' >&2; exit 2; }
[[ "$(git hash-object "$atomic_path")" == "$atomic_blob" ]] || { echo 'ATOMIC_BLOB_MISMATCH' >&2; exit 2; }
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
javac -Xlint:all -Werror -d "$work" "$source_path" "$test_path" "$race_path" "$atomic_path"
java -cp "$work" dev.oreslang.runtime.SupervisorFailureEscrowV1Standalone | tee "$work/result.txt"
grep -Fxq 'PASS SupervisorFailureEscrowV1Standalone assertions=74304' "$work/result.txt"
grep -Fxq 'SATURATED_CONTROL_NODES=4096 DATA_PERMITS=65536 FAILURE_PUBLICATION_ALLOCATED_BYTES=0' "$work/result.txt"
grep -Fxq 'CONTROL_TAKEOVERS=62 DELIVERY_ACK_ALLOCATED_BYTES=0' "$work/result.txt"
java -cp "$work" dev.oreslang.runtime.SupervisorEscrowDataAdmissionRaceStandalone | tee "$work/race.txt"
grep -Fxq 'PASS SupervisorEscrowDataAdmissionRaceStandalone attempts=65536 checks=90' "$work/race.txt"
java -cp "$work" dev.oreslang.runtime.SupervisorAtomicChildAdmissionStandalone | tee "$work/atomic.txt"
grep -Eq "PASS SupervisorAtomicChildAdmissionStandalone attempts=16384 checks=[1-9][0-9]*" "$work/atomic.txt"
echo "VERIFIED exact-blob JDK host-only: $source_blob $test_blob $race_blob $atomic_blob"
