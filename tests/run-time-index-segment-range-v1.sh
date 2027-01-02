#!/usr/bin/env bash
set -euo pipefail
test "$(git hash-object --no-filters tests/fixtures/time-index-segment-range-v1/kernels.atto)" = "2cf9bd77751bd902a2b4fdc4f6358780e78d452b"
test "$(git hash-object --no-filters tests/fixtures/time-index-segment-range-v1/main-suffix.atto)" = "935dda4ea7ecc601a834d95d1e1ba45222416a28"
mvn -B -ntp -Dtest=AttoTimeIndexSegmentRangeGuestTest,AttoTimeIndexTreeCoordinatesGuestTest,AttoTimeIndexRank4GuestTest,AttoTimeIndexPartitionGuestTest,AttoTimeIndexPositionsGuestTest,AttoTimeIndexScalarGuestTest -DfailIfNoTests=true test
echo 'ATTO_SEGMENT_RANGE_GUEST_PASS cases=60 backend=java-jvm'
