#!/bin/sh
# Native host smoke only: not guest machine-code or zero-GC certification.
set -eu
bin="$(realpath "$1")"
test -x "$bin"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT HUP INT TERM
mkdir -p "$work/positive" "$work/mixed" "$work/overflow"
cat >"$work/positive/leaf.atto" <<'ATTO'
pub fnc value(): int { return 42; }
ATTO
cat >"$work/positive/middle.atto" <<'ATTO'
import fnc value from "./leaf";
pub fnc answer(): int { return value(); }
ATTO
cat >"$work/positive/main.atto" <<'ATTO'
import fnc answer from "./middle";
pub routine main(): int { return answer(); }
ATTO
cat >"$work/mixed/leaf.ores" <<'ATTO'
pub fnc value(): int { return 42; }
ATTO
cat >"$work/mixed/middle.atto" <<'ATTO'
import fnc value from "./leaf.ores";
pub fnc answer(): int { return value(); }
ATTO
cp "$work/positive/main.atto" "$work/mixed/main.atto"
cat >"$work/overflow/helper.atto" <<'ATTO'
pub fnc add(int a, int b): int { return a + b; }
ATTO
cat >"$work/overflow/main.atto" <<'ATTO'
import fnc add from "./helper";
pub routine main(): int { return add(9223372036854775807, 1); }
ATTO
run_status() {
    expected="$1"; shift
    status=0
    timeout 60s "$bin" "$@" >"$work/stdout" 2>"$work/stderr" || status="$?"
    if [ "$status" -ne "$expected" ]; then
        cat "$work/stdout" "$work/stderr" >&2
        printf 'expected exit %s, got %s\n' "$expected" "$status" >&2
        exit 1
    fi
}
reject() {
    diagnostic="$1"; shift
    status=0
    timeout 60s "$bin" "$@" >"$work/stdout" 2>"$work/stderr" || status="$?"
    if [ "$status" -eq 0 ] || [ "$status" -eq 124 ] || [ "$status" -ge 128 ]; then
        cat "$work/stdout" "$work/stderr" >&2
        printf 'unexpected rejection status %s\n' "$status" >&2
        exit 1
    fi
    grep -F -- "$diagnostic" "$work/stderr"
}
run_status 42 "$work/positive/main.atto"
test ! -s "$work/stdout"
printf 'PASS linked transitive checked guest exit 42\n'
reject 'ATTO_CHECKED_I64_IMPORT_GRAPH_UNSUPPORTED' "$work/mixed/main.atto"
reject 'ORES_I64_OVERFLOW' "$work/overflow/main.atto"
reject '--require-full-guest-aot denied' --require-full-guest-aot "$work/positive/main.atto"
reject '--require-zero-guest-tracing-gc denied' --require-zero-guest-tracing-gc "$work/positive/main.atto"
printf 'LINKED_NATIVE_HOST_ADMISSION_PASS 5/5 (not guest AOT or zero-GC certification)\n'
