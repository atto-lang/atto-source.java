#!/usr/bin/env bash
set -euo pipefail
test "$(git hash-object --no-filters tests/fixtures/time-index-rank4-v1/kernels.atto)" = "7768d5abc080dbe0ba563c7ef5deac3e249b8113"
test "$(git hash-object --no-filters tests/fixtures/time-index-rank4-v1/main-suffix.atto)" = "771d38c64ac3d959065bcb5b353d516371c51940"
mvn -B -ntp -Dtest=OwnershipBangGuestTest,AttoTimeIndexRank4GuestTest,AttoTimeIndexPartitionGuestTest,AttoTimeIndexPositionsGuestTest,AttoTimeIndexScalarGuestTest -DfailIfNoTests=true test
echo 'ATTO_TIME_INDEX_RANK4_PASS cases=66 backend=java-jvm'
