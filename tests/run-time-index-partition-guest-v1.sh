#!/usr/bin/env bash
set -euo pipefail
test "$(git hash-object --no-filters tests/fixtures/time-index-partition-guest-v1/kernels.atto)" = "415451eaf15409a43d06e7150385ae6737ce6477"
test "$(git hash-object --no-filters tests/fixtures/time-index-partition-guest-v1/main-suffix.atto)" = "f773220ffc17dadf50eaffee23b32efb51a82471"
mvn -B -ntp -Dtest=AttoTimeIndexPartitionGuestTest,AttoTimeIndexPositionsGuestTest,AttoTimeIndexScalarGuestTest -DfailIfNoTests=true test
echo 'ATTO_TIME_INDEX_PARTITION_PASS cases=45 backend=java-jvm'
