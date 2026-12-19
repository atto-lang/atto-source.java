"""Execute four isolated semantic mutants against the real ledger refinement oracle.
No production files are modified; compile every mutant and require the intended assertion.
"""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT / "src/main/java/dev/oreslang/runtime/ActorContinuationLedger.java"
ORACLE = ROOT / "verification/ActorContinuationLedgerRefinement.java"
MAIN = "dev.oreslang.runtime.ActorContinuationLedgerRefinement"
EXPECTED = ("JAVA_LEDGER_REFINEMENT_PASS histories=31104 operations=155520 admission_probes=62208 "
            "accepted=4696 denied=57512 failures=27008 replays=24832 release_races=2")
MUTANTS = [
    ("erase_failed_debt", "state = State.RELEASE_FAILED;", "state = State.RELEASE_FAILED;\n                    running--;", "quarantine debt"),
    ("ordinary_after_stop", "releaseFailed || ordinarySealed || admittedGeneration != generation",
     "releaseFailed", "callback: expected"),
    ("admit_after_failure", "if (releaseFailed || allSealed || (lane == Lane.ORDINARY && ordinarySealed))",
     "if (allSealed || (lane == Lane.ORDINARY && ordinarySealed))", "admission after trace"),
    ("foreign_close_releases", "// RUNNING/RELEASING/RELEASE_FAILED retain physical credit.\n                    return;",
     "// Mutant: falsely return physical credit.\n                    if (state == State.RELEASING) running--;\n                    return;",
     "foreign close cannot release"),
]

def require(condition, message):
    if not condition:
        raise RuntimeError(message)

def execute(source):
    with tempfile.TemporaryDirectory(prefix="atto-ledger-mutation-") as directory:
        tmp = Path(directory)
        java = tmp / SOURCE.name
        java.write_text(source, encoding="utf-8")
        subprocess.run(["javac", "-Xlint:all", "-Werror", "-d", str(tmp), str(java), str(ORACLE)],
                       check=True, timeout=30, capture_output=True, text=True)
        return subprocess.run(["java", "-cp", str(tmp), MAIN], timeout=30, capture_output=True, text=True)

def main():
    source = SOURCE.read_text(encoding="utf-8")
    baseline = execute(source)
    require(baseline.returncode == 0 and baseline.stdout.strip() == EXPECTED,
            f"baseline failed: {baseline.stdout}\n{baseline.stderr}")
    print(EXPECTED)
    for name, old, replacement, diagnostic in MUTANTS:
        require(source.count(old) == 1, f"ambiguous mutation anchor: {name}")
        result = execute(source.replace(old, replacement, 1))
        require(result.returncode != 0 and "java.lang.AssertionError:" in result.stderr and diagnostic in result.stderr,
                f"mutant did not fail intended assertion: {name}\n{result.stdout}\n{result.stderr}")
        require("JAVA_LEDGER_REFINEMENT_PASS" not in result.stdout, f"mutant printed success: {name}")
        print(f"JAVA_LEDGER_MUTANT_REJECTED {name}")
    print("JAVA_LEDGER_MUTATION_PASS mutants=4")

if __name__ == "__main__":
    main()
