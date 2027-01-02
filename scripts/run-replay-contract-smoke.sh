#!/usr/bin/env bash
# Executes the actual AttoLang .atto guest via the Java/Graal launcher.
# Do NOT replace this with a host-model test or claim success on zero-step CI.
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."
if ! command -v mvn >/dev/null 2>&1; then
  echo "UNCONFIGURED: Maven is required to build and execute the guest" >&2
  exit 2
fi
if ! command -v java >/dev/null 2>&1; then
  echo "UNCONFIGURED: Java/GraalVM is required" >&2
  exit 2
fi

if [[ ! -f examples/native-replay-stream-contract.atto ]]; then
  echo 'UNCONFIGURED: guest source file is missing' >&2
  exit 2
fi

tmpdir=$(mktemp -d)
trap 'rm -rf -- "$tmpdir"' EXIT
cat >"$tmpdir/expected" <<'RECEIPTS'
REPLAY-PASS|capacity
REPLAY-PASS|generation
REPLAY-PASS|initial-produced
REPLAY-PASS|initial-sent
REPLAY-PASS|initial-acked
REPLAY-PASS|initial-floor
REPLAY-PASS|initial-unacked
REPLAY-PASS|checkpoint-generation
REPLAY-PASS|checkpoint-capacity
REPLAY-PASS|checkpoint-initial-floor
REPLAY-PASS|checkpoint-initial-ack
REPLAY-PASS|stale-append
REPLAY-PASS|stale-append-atomic
REPLAY-PASS|empty-append
REPLAY-PASS|first-end
REPLAY-PASS|first-unacked
REPLAY-PASS|ack-before-send
REPLAY-PASS|stale-send
REPLAY-PASS|future-send
REPLAY-PASS|mark-sent
REPLAY-PASS|regressive-send
REPLAY-PASS|duplicate-send
REPLAY-PASS|stale-ack
REPLAY-PASS|future-ack
REPLAY-PASS|backpressure
REPLAY-PASS|backpressure-atomic
REPLAY-PASS|partial-ack
REPLAY-PASS|duplicate-ack
REPLAY-PASS|partial-ack-watermark
REPLAY-PASS|regressive-ack
REPLAY-PASS|read-truncates
REPLAY-PASS|original-0
REPLAY-PASS|original-1
REPLAY-PASS|original-2
REPLAY-PASS|stale-read
REPLAY-PASS|future-read
REPLAY-PASS|negative-read
REPLAY-PASS|oversized-read
REPLAY-PASS|invalid-maximum
REPLAY-PASS|wrap-append
REPLAY-PASS|wrap-floor
REPLAY-PASS|expired-floor
REPLAY-PASS|wrapped-size
REPLAY-PASS|wrapped-0
REPLAY-PASS|wrapped-1
REPLAY-PASS|wrapped-2
REPLAY-PASS|wrapped-3
REPLAY-PASS|empty-tail-not-eof
REPLAY-PASS|mark-sent-after-wrap
REPLAY-PASS|ack-all
REPLAY-PASS|invalid-tail-byte
REPLAY-PASS|invalid-tail-byte-atomic
REPLAY-PASS|fully-acked
REPLAY-PASS|checkpoint-retained
REPLAY-PASS|checkpoint-produced
REPLAY-PASS|checkpoint-sent
REPLAY-PASS|checkpoint-acked
REPLAY-PASS|checkpoint-immutable
REPLAY-PASS|second-wrap
REPLAY-PASS|second-floor
REPLAY-PASS|second-size
REPLAY-PASS|second-0
REPLAY-PASS|second-1
REPLAY-PASS|second-2
REPLAY-PASS|second-3
REPLAY-PASS|invalid-high-byte
REPLAY-PASS|invalid-low-byte
REPLAY-PASS|invalid-byte-atomic
REPLAY-PASS|window-full
REPLAY-PASS|no-implicit-ack
REPLAY-PASS|overcapacity-append
REPLAY-PASS|overcapacity-atomic
REPLAY-PASS|overcapacity-invalid
REPLAY-PASS|single-byte
REPLAY-PASS|single-backpressure
REPLAY-PASS|single-mark
REPLAY-PASS|single-ack
REPLAY-PASS|single-wrap
REPLAY-PASS|single-expired
REPLAY-PASS|single-value
REPLAY-CONTRACT-DONE
RECEIPTS

# Build compiler/launcher first; Maven returning a zero exit by itself proves nothing.
mvn -B -ntp -DskipTests package >"$tmpdir/build.log" 2>&1 || {
  cat "$tmpdir/build.log" >&2
  echo "COMPILER_BUILD_FAILED" >&2
  exit 1
}
run_replay_guest() {
  local input="$1" receipt="$2"
  # Compile/typecheck the linked AttoLang guest and its imported replay library
  # without running main. A failed check must stop before any guest receipt.
  mvn -B -ntp -q -DskipTests exec:java \
    -Dexec.args="--check $input" \
    >"$tmpdir/check.log" 2>"$tmpdir/check.err" || {
    cat "$tmpdir/check.log" >&2
    cat "$tmpdir/check.err" >&2
    echo "GUEST_COMPILATION_CHECK_FAILED" >&2
    exit 1
  }
  # --check must never run main or emit a replay receipt on either stream.
  if LC_ALL=C grep -Fq 'REPLAY-' "$tmpdir/check.log" ||
     LC_ALL=C grep -Fq 'REPLAY-' "$tmpdir/check.err"; then
    cat "$tmpdir/check.log" "$tmpdir/check.err" >&2
    echo "GUEST_CHECK_EXECUTED_MAIN" >&2
    exit 1
  fi
  mvn -B -ntp -q -DskipTests exec:java \
    -Dexec.args="$input" \
    >"$tmpdir/guest.log" 2>"$tmpdir/guest.err" || {
    cat "$tmpdir/guest.log" >&2
    cat "$tmpdir/guest.err" >&2
    echo "GUEST_EXECUTION_FAILED" >&2
    exit 1
  }
  # The exact eighty receipts must be emitted in order by the real guest.
  # Reject malformed, embedded, extra, duplicated or explicit FAIL markers.
  # Maven's unrelated informational output is allowed, but never a spoofed marker.
  if LC_ALL=C grep -Fq 'REPLAY-' "$tmpdir/guest.err"; then
    cat "$tmpdir/guest.err" >&2
    echo "GUEST_STDERR_RECEIPT_MARKER" >&2
    exit 1
  fi
  if ! LC_ALL=C awk '
    /REPLAY-/ {
      if ($0 ~ /^REPLAY-PASS\|[A-Za-z0-9-]+$/ || $0 == "REPLAY-CONTRACT-DONE") {
        print
      } else {
        invalid = 1
      }
    }
    END { if (invalid) exit 1 }
  ' "$tmpdir/guest.log" >"$tmpdir/observed"; then
    cat "$tmpdir/guest.log" >&2
    echo "MALFORMED_GUEST_RECEIPT" >&2
    exit 1
  fi
  if ! diff -u "$tmpdir/expected" "$tmpdir/observed"; then
    echo "GUEST_RECEIPT_MISMATCH" >&2
    exit 1
  fi
  echo "$receipt (80/80 actual guest receipts)"
}

run_replay_guest examples/native-replay-stream-contract.atto JAVA_GUEST_REPLAY_CONTRACT_PASS

# Reuse all eighty assertions through the canonical alloc registry, exercising
# its new_window export separately from the legacy relative-path window alias.
python3 - examples/native-replay-stream-contract.atto "$tmpdir/canonical.atto" <<'PYTHON'
from pathlib import Path
import sys
source = Path(sys.argv[1]).read_text()
replacements = {
    "import class ReplayWindow from '../stdlib/replay_stream.atto';": 'import class ReplayWindow from "atto.alloc/replay_stream";',
    "import fnc window from '../stdlib/replay_stream.atto';": 'import fnc new_window from "atto.alloc/replay_stream";',
}
for old, new in replacements.items():
    if source.count(old) != 1:
        raise SystemExit("replay fixture import drift")
    source = source.replace(old, new)
if source.count("= window(") != 2:
    raise SystemExit("replay fixture factory drift")
Path(sys.argv[2]).write_text(source.replace("= window(", "= new_window("))
PYTHON
run_replay_guest "$tmpdir/canonical.atto" JAVA_GUEST_REPLAY_CANONICAL_ALLOC_PASS
