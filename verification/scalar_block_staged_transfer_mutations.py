#!/usr/bin/env python3
"""Check actual staged transfer formulas; do not mutate proof assertions."""
from pathlib import Path
import subprocess

MODEL = Path("formal/ScalarBlockStagedTransfer.smt2")
EXPECTED = ["unsat"] * 10 + ["sat"] * 5
MUTANTS = [
  [
    "missing_scratch_bound",
    "(<= n payload) (<= n scratch)",
    "(<= n payload) true",
    1
  ],
  [
    "missing_payload_bound",
    "(<= n payload) (<= n scratch)",
    "true (<= n scratch)",
    1
  ],
  [
    "capture_live_payload",
    "(store staged k (value initial k))",
    "(store staged k (value cells k))",
    4
  ],
  [
    "stage_wrong_index",
    "(store staged k (value initial k))",
    "(store staged (+ k 1) (value initial k))",
    5
  ],
  [
    "commit_reads_live_payload",
    "(store cells k (select staged k))",
    "(store cells k (value cells k))",
    7
  ],
  [
    "commit_overwrites_prefix",
    "(store cells k (select staged k))",
    "(store cells (- k 1) (select staged k))",
    6
  ],
  [
    "swap_reads_overwritten_source",
    "(store (store initial 0 (select swap-stage 0)) 1 (select swap-stage 1))",
    "(store (store initial 0 (select swap-stage 0)) 1 (select swap-stage 0))",
    10
  ]
]

def solve(data):
    p = subprocess.run(["z3", "-in", "-smt2"], input=data, text=True,
                       capture_output=True, timeout=60, check=True)
    result = p.stdout.splitlines()
    if p.stderr or len(result) != len(EXPECTED) or any(x not in ("sat", "unsat") for x in result):
        raise RuntimeError(f"invalid solver transcript {p.stderr!r} {result!r}")
    return result

def main():
    source = MODEL.read_text()
    if solve(source) != EXPECTED:
        raise RuntimeError("baseline mismatch")
    for name, old, new, q in MUTANTS:
        if source.count(old) != 1 or old == new or EXPECTED[q-1] != "unsat":
            raise RuntimeError(f"invalid mutation {name}")
        result = solve(source.replace(old, new, 1))
        if result[q-1] != "sat":
            raise RuntimeError(f"undetected mutation {name}: {result!r}")
        print(f"STAGED_TRANSFER_MUTANT_DETECTED {name} query={q}")
    print("STAGED_TRANSFER_MUTATION_PASS 10 UNSAT 5 SAT 7 MUTANTS ABSTRACT_ONLY")

if __name__ == "__main__":
    main()
