#!/usr/bin/env bash
set -euo pipefail
test "$(git hash-object --no-filters tests/fixtures/time-index-segment-ranges-v1/kernels.atto)" = "ac42f42d1634beb4285401be496049d517d64285"
test "$(git hash-object --no-filters tests/fixtures/time-index-segment-ranges-v1/main-suffix.atto)" = "dcd0675dff714755c487e1c3ef970014c69c8a92"
mvn -B -ntp -Dtest=AttoTimeIndexSegmentEndpointsGuestTest,AttoTimeIndexSegmentRangeGuestTest,AttoTimeIndexTreeCoordinatesGuestTest,AttoTimeIndexRank4GuestTest,AttoTimeIndexPartitionGuestTest,AttoTimeIndexPositionsGuestTest,AttoTimeIndexScalarGuestTest -DfailIfNoTests=true test
echo 'ATTO_SEGMENT_ENDPOINT_GUEST_PASS cases=63 backend=java-jvm'
