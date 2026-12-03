#!/usr/bin/env bash
# Test receipt harness only, with a deliberately fake launcher. Never guest evidence.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT
mkdir -p "$tmp/scripts" "$tmp/examples" "$tmp/target"
cp "$root/scripts/run-replay-video-aot-smoke.sh" "$tmp/scripts/"
touch "$tmp/examples/replay-video-disconnect-smoke.atto"
# Independent exact transcript from native carrier run 46972653144.
cat > "$tmp/target/warning" <<'WARNING'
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
cat > "$tmp/target/ores-aot" <<'STUB'
#!/usr/bin/env bash
set -eu
case "${1:-}" in
  --build-info)
    if [[ "$CONTROL" == false-metadata ]]; then echo '{}'; else
      echo '{"build_mode":"aot","default_execution_mode":"aot","managed_reference_mode":"compressed32","guest_execution":"interpreter-no-jit","full_guest_aot_proven":false,"zero_guest_tracing_gc_proven":false,"zero_process_gc_proven":false}'
    fi
    if [[ "$CONTROL" == metadata-trailing ]]; then printf %s bogus; fi
    exit 0;;
esac
if [[ "$CONTROL" != silent ]]; then cat "$(dirname "$0")/warning" >&2; fi
if [[ " $* " == *" --check "* ]]; then
  if [[ "$CONTROL" == check-receipt ]]; then echo VIDEO-REPLAY-PASS; fi
  if [[ "$CONTROL" == check-extra ]]; then echo 'unrelated compile diagnostic' >&2; fi
  if [[ "$CONTROL" == check-stdout-extra ]]; then printf %s bogus; fi
  if [[ "$CONTROL" == check-stdout-blank ]]; then printf '\n'; fi
  if [[ "$CONTROL" == check-stdout-nul ]]; then printf '\0'; fi
  exit 0
fi
case "$CONTROL" in
  runtime-extra) echo 'unexpected runtime diagnostic' >&2;;
  duplicate-warning) cat "$(dirname "$0")/warning" >&2;;
  runtime-exit) exit 23;;
esac
cat <<'RECEIPTS'
VIDEO-REPLAY-PASS|capacity
VIDEO-REPLAY-PASS|first-chunk
VIDEO-REPLAY-PASS|second-chunk
VIDEO-REPLAY-PASS|sent
VIDEO-REPLAY-PASS|receiver-committed
VIDEO-REPLAY-PASS|resume-missing
VIDEO-REPLAY-PASS|stale-generation-denied
VIDEO-REPLAY-SMOKE-DONE
RECEIPTS
if [[ "$CONTROL" == stdout-extra ]]; then echo bogus; fi
STUB
chmod +x "$tmp/target/ores-aot"
for control in silent warning; do
  CONTROL="$control" bash "$tmp/scripts/run-replay-video-aot-smoke.sh" > "$tmp/out" 2> "$tmp/err"
  grep -Fxq 'NATIVE_HOST_INTERPRETED_GUEST_ONLY; full_guest_aot_proven=false' "$tmp/out"
done
for control in false-metadata metadata-trailing check-receipt check-extra check-stdout-extra check-stdout-blank check-stdout-nul runtime-extra duplicate-warning runtime-exit stdout-extra; do
  if CONTROL="$control" bash "$tmp/scripts/run-replay-video-aot-smoke.sh" > "$tmp/out" 2> "$tmp/err"; then
    echo "UNDETECTED_HARNESS_MUTATION=$control" >&2; exit 1
  fi
  if grep -Fq 'AOT_GUEST_VIDEO_REPLAY_SMOKE_PASS' "$tmp/out"; then exit 1; fi
done
echo 'NATIVE_REPLAY_HARNESS_ONLY_PASS positive=2 negative=11 guest_executed=0'
