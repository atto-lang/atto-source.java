#!/usr/bin/env bash
set -euo pipefail
test "$(git hash-object --no-filters tests/fixtures/time-index-aligned-layout-v1/kernels.atto)" = "7fbb2f1728102ffacfdd5c3dcfd354bf4f1e0226"
test "$(git hash-object --no-filters tests/fixtures/time-index-aligned-layout-v1/main-suffix.atto)" = "6bc33d5985b3438ec23cb2df837ea53c75d8f1bc"
mvn -B -ntp -Dtest=AttoTimeIndexAlignedLayoutGuestTest,AttoTimeIndexStridedStorageGuestTest,AttoTimeIndexStorageSizingGuestTest,AttoTimeIndexFenwickUpdateGuestTest,AttoTimeIndexSegmentEndpointsGuestTest,AttoTimeIndexSegmentRangeGuestTest,AttoTimeIndexTreeCoordinatesGuestTest,AttoTimeIndexRank4GuestTest,AttoTimeIndexPartitionGuestTest,AttoTimeIndexPositionsGuestTest,AttoTimeIndexScalarGuestTest -DfailIfNoTests=true test
echo 'ATTO_ALIGNED_LAYOUT_GUEST_PASS cases=46 backend=java-jvm'
