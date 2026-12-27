#!/usr/bin/env bash
set -euo pipefail
test "$(git hash-object --no-filters tests/fixtures/time-index-fenwick-update-v1/kernels.atto)" = "7e1450c5451f07f3c47e83399afdf77178a89153"
test "$(git hash-object --no-filters tests/fixtures/time-index-fenwick-update-v1/main-suffix.atto)" = "670c811a5e946647308bb81ec4d312e2700c7982"
mvn -B -ntp -Dtest=AttoTimeIndexFenwickUpdateGuestTest,AttoTimeIndexSegmentRangeGuestTest,AttoTimeIndexTreeCoordinatesGuestTest,AttoTimeIndexRank4GuestTest,AttoTimeIndexPartitionGuestTest,AttoTimeIndexPositionsGuestTest,AttoTimeIndexScalarGuestTest -DfailIfNoTests=true test
echo 'ATTO_FENWICK_UPDATE_GUEST_PASS cases=60 backend=java-jvm'
