#!/usr/bin/env bash
set -euo pipefail
test "$(git hash-object --no-filters tests/fixtures/time-index-tree-coordinates-v1/kernels.atto)" = "f48da3b9a16c1bfbc413a2281ca4d95c14c569df"
test "$(git hash-object --no-filters tests/fixtures/time-index-tree-coordinates-v1/main-suffix.atto)" = "eef7a99e12880b5b882ec51e1fbdbd41928cf859"
mvn -B -ntp -Dtest=AttoTimeIndexTreeCoordinatesGuestTest,AttoTimeIndexRank4GuestTest,AttoTimeIndexPartitionGuestTest,AttoTimeIndexPositionsGuestTest,AttoTimeIndexScalarGuestTest -DfailIfNoTests=true test
echo 'ATTO_TIME_INDEX_TREE_COORDINATES_PASS cases=50 backend=java-jvm'
