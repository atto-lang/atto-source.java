#!/usr/bin/env bash
set -euo pipefail
test "$(git hash-object --no-filters tests/fixtures/time-index-storage-sizing-v1/kernels.atto)" = "50359437d0298906e72c54694eeef22478f67c83"
test "$(git hash-object --no-filters tests/fixtures/time-index-storage-sizing-v1/main-suffix.atto)" = "d23353076a103c231a81f83e7ade4c266b5c2ba5"
mvn -B -ntp -Dtest=AttoTimeIndexStorageSizingGuestTest,AttoTimeIndexFenwickUpdateGuestTest,AttoTimeIndexSegmentEndpointsGuestTest,AttoTimeIndexSegmentRangeGuestTest,AttoTimeIndexTreeCoordinatesGuestTest,AttoTimeIndexRank4GuestTest,AttoTimeIndexPartitionGuestTest,AttoTimeIndexPositionsGuestTest,AttoTimeIndexScalarGuestTest -DfailIfNoTests=true test
echo 'ATTO_STORAGE_SIZING_GUEST_PASS cases=34 backend=java-jvm'
