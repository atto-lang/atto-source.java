#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
tmp=$(mktemp)
trap 'rm -f "$tmp"' EXIT
z3 -smt2 formal/AggregateCfgLifetimeV2Invariants.smt2 | tee "$tmp"
# Validate exact ordered answer labels as well as answer values.
awk '/^[OC][0-9]+ / { if (pending) exit 1; label=$1; pending=1; next }
     /^(sat|unsat)$/ { if (!pending) exit 1; print label, $0; pending=0; next }
     { exit 1 }
     END { if (pending) exit 1 }' "$tmp" > "$tmp.answers"
trap 'rm -f "$tmp" "$tmp.answers"' EXIT
{
  for i in $(seq 1 14); do printf 'O%s unsat\n' "$i"; done
  for i in $(seq 1 8); do printf 'C%s sat\n' "$i"; done
} | diff -u - "$tmp.answers"
echo 'AGGREGATE_CFG_V2_SMT_PASS obligations=14 controls=8'
