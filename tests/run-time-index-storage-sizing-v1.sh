#!/usr/bin/env bash
set -euo pipefail
test "$(git hash-object --no-filters tests/fixtures/time-index-storage-sizing-v1/kernels.atto)" = "b7199b4b467ec79c6eb74a25d7b4f79a948a2da1"
test "$(git hash-object --no-filters tests/fixtures/time-index-storage-sizing-v1/main-suffix.atto)" = "d23353076a103c231a81f83e7ade4c266b5c2ba5"
mvn -B -ntp -Dtest=AttoTimeIndexStorageSizingGuestTest,AttoTimeIndexFenwickUpdateGuestTest,AttoTimeIndexSegmentEndpointsGuestTest,AttoTimeIndexSegmentRangeGuestTest,AttoTimeIndexTreeCoordinatesGuestTest,AttoTimeIndexRank4GuestTest,AttoTimeIndexPartitionGuestTest,AttoTimeIndexPositionsGuestTest,AttoTimeIndexScalarGuestTest -DfailIfNoTests=true test
echo 'ATTO_STORAGE_SIZING_GUEST_PASS cases=34 backend=java-jvm'
