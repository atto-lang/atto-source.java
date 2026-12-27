#!/usr/bin/env bash
# Execute guest source using the GraalVM Native Image host. This is not
# certification of compiled guest machine code.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
if [[ ! -f examples/replay-video-disconnect-smoke.atto ]]; then
  echo 'UNCONFIGURED: .atto replay smoke source missing' >&2
  exit 2
fi
if [[ ! -x target/ores-aot ]]; then
  echo 'UNCONFIGURED: native-image guest launcher missing' >&2
  exit 2
fi

tmpdir=$(mktemp -d)
trap 'rm -rf -- "$tmpdir"' EXIT
cat > "$tmpdir/expected" <<'RECEIPTS'
VIDEO-REPLAY-PASS|capacity
VIDEO-REPLAY-PASS|first-chunk
VIDEO-REPLAY-PASS|second-chunk
VIDEO-REPLAY-PASS|sent
VIDEO-REPLAY-PASS|receiver-committed
VIDEO-REPLAY-PASS|resume-missing
VIDEO-REPLAY-PASS|stale-generation-denied
VIDEO-REPLAY-SMOKE-DONE
RECEIPTS

# Native AOT host deliberately selects the Truffle interpreter-only runtime.
# The warning is admissible only for the exact disclosed build mode and exact
# known diagnostic bytes. Do not filter arbitrary stderr or claim guest AOT.
./target/ores-aot --build-info > "$tmpdir/build.out" 2> "$tmpdir/build.err"
cat > "$tmpdir/expected-build" <<'BUILD_INFO'
{"build_mode":"aot","default_execution_mode":"aot","managed_reference_mode":"compressed32","guest_execution":"interpreter-no-jit","full_guest_aot_proven":false,"zero_guest_tracing_gc_proven":false,"zero_process_gc_proven":false}
BUILD_INFO
if [[ -s "$tmpdir/build.err" ]] || ! cmp -s "$tmpdir/expected-build" "$tmpdir/build.out"; then
  cat "$tmpdir/build.out" "$tmpdir/build.err" >&2
  echo 'AOT_HOST_BUILD_METADATA_MISMATCH' >&2
  exit 1
fi
cat > "$tmpdir/known-warning" <<'WARNING'
[To redirect Truffle log output to a file use one of the following options:
* '--log.file=<path>' if the option is passed using a guest language launcher.
* '-Dpolyglot.log.file=<path>' if the option is passed using the host Java launcher.
* Configure logging using the polyglot embedding API.]
[engine] WARNING: The polyglot engine uses a fallback runtime that does not support runtime compilation to native code.
Execution without runtime compilation will negatively impact the guest application performance.
The following cause was found: The fallback runtime was explicitly selected using the -Dtruffle.UseFallbackRuntime option.
For more information see: https://www.graalvm.org/latest/reference-manual/embed-languages/#runtime-optimization-support.
To disable this warning use the '--engine.WarnInterpreterOnly=false' option or the '-Dpolyglot.engine.WarnInterpreterOnly=false' system property.
WARNING
check_diagnostics() {
  local stream="$1"
  if [[ ! -s "$stream" ]]; then return 0; fi
  if cmp -s "$tmpdir/known-warning" "$stream"; then
    echo 'NATIVE_HOST_EXPECTED_INTERPRETER_WARNING=1' >&2
    cat "$stream" >&2
    return 0
  fi
  cat "$stream" >&2
  echo 'AOT_GUEST_UNEXPECTED_STDERR' >&2
  return 1
}

# Both compiler validation and guest execution must use the actual AOT image.
./target/ores-aot --mode=aot --platform=linux --check \
  examples/replay-video-disconnect-smoke.atto \
  > "$tmpdir/check.out" 2> "$tmpdir/check.err" || {
  cat "$tmpdir/check.out" "$tmpdir/check.err" >&2
  echo 'AOT_GUEST_COMPILATION_CHECK_FAILED' >&2
  exit 1
}
# A compile-only check may not execute main or emit any guest receipt.
if LC_ALL=C grep -Fq 'VIDEO-REPLAY-' "$tmpdir/check.out" ||
   LC_ALL=C grep -Fq 'VIDEO-REPLAY-' "$tmpdir/check.err"; then
  cat "$tmpdir/check.out" "$tmpdir/check.err" >&2
  echo 'AOT_GUEST_CHECK_EXECUTED_MAIN' >&2
  exit 1
fi
# OresMain's successful --check path returns without writing stdout.
# Treat even non-receipt or non-text bytes as a contract violation.
if [[ -s "$tmpdir/check.out" ]]; then
  cat "$tmpdir/check.out" >&2
  echo 'AOT_GUEST_UNEXPECTED_CHECK_STDOUT' >&2
  exit 1
fi
./target/ores-aot --mode=aot --platform=linux \
  examples/replay-video-disconnect-smoke.atto \
  > "$tmpdir/guest.out" 2> "$tmpdir/guest.err" || {
  cat "$tmpdir/guest.out" "$tmpdir/guest.err" >&2
  echo 'AOT_GUEST_EXECUTION_FAILED' >&2
  exit 1
}
# Validate diagnostics from both compiler and runtime independently. Any
# extra bytes, duplicate warning, or unknown warning fail closed.
check_diagnostics "$tmpdir/check.err"
check_diagnostics "$tmpdir/guest.err"
if ! diff -u "$tmpdir/expected" "$tmpdir/guest.out"; then
  echo 'AOT_GUEST_RECEIPT_MISMATCH' >&2
  exit 1
fi
printf '%s\n' 'AOT_GUEST_VIDEO_REPLAY_SMOKE_PASS (7/7 actual guest receipts)'
printf '%s\n' 'NATIVE_HOST_INTERPRETED_GUEST_ONLY; full_guest_aot_proven=false'
