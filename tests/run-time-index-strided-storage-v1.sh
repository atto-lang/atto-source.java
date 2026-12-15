#!/usr/bin/env bash
set -euo pipefail
test "$(git hash-object --no-filters tests/fixtures/time-index-strided-storage-v1/kernels.atto)" = "897392d6e2d98c78edea6d42a770c8436478c5da"
test "$(git hash-object --no-filters tests/fixtures/time-index-strided-storage-v1/main-suffix.atto)" = "08a5dc18387cd5a19ad8df1add6842c02c832846"
mvn -B -ntp -Dtest=AttoTimeIndexStridedStorageGuestTest,AttoTimeIndexStorageSizingGuestTest,AttoTimeIndexFenwickUpdateGuestTest,AttoTimeIndexSegmentEndpointsGuestTest,AttoTimeIndexSegmentRangeGuestTest,AttoTimeIndexTreeCoordinatesGuestTest,AttoTimeIndexRank4GuestTest,AttoTimeIndexPartitionGuestTest,AttoTimeIndexPositionsGuestTest,AttoTimeIndexScalarGuestTest -DfailIfNoTests=true test
echo 'ATTO_STRIDED_STORAGE_GUEST_PASS cases=44 backend=java-jvm'
