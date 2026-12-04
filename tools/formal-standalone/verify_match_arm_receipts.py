"""Fail closed on missing, duplicate, skipped, failed or stale match-arm JUnit receipts."""
import pathlib
import sys
import xml.etree.ElementTree as ET

EXPECTED = frozenset(["nestedArmReturnJoinsInnermostScopeAndRunsCleanup","missingArmOrIncompatibleNestedWidthRejects","nestedCooperationPreservesArmPayloadAndCleanupOrder","exactLocalIntResultCanJoinButCannotWidenNarrowResult","exactArmLocalArithmeticJoinsWithoutErasingWidth","checkedNestedArmArithmeticRetainsExactIntWidth","arithmeticWidthWitnessCannotLaunderNarrowArmLocals"])

def verify(path, expected=None):
    root = ET.parse(path).getroot()
    if root.tag != "testsuite":
        raise ValueError("expected a testsuite root")
    cases = root.findall("testcase")
    names = [case.attrib["name"] for case in cases]
    if not names or len(names) != len(set(names)):
        raise ValueError("empty or duplicate testcase names")
    if int(root.attrib["tests"]) != len(cases):
        raise ValueError("test count does not match testcase elements")
    if any(int(root.attrib[key]) != 0 for key in ("errors", "failures", "skipped")):
        raise ValueError("nonzero suite errors, failures or skips")
    if any(case.find(tag) is not None for case in cases for tag in ("error", "failure", "skipped")):
        raise ValueError("nonpassing testcase")
    if expected is not None and set(names) != expected:
        raise ValueError("missing or unexpected match-arm testcase: " + repr(set(names) ^ expected))
    return len(cases)

def main():
    reports = pathlib.Path(sys.argv[1])
    a = verify(reports / "TEST-dev.oreslang.MatchArmCompletion534GuestTest.xml", EXPECTED)
    b = verify(reports / "TEST-dev.oreslang.CanonicalMatchJoinCurrentMainTest.xml")
    print(f"MATCH_ARM_RECEIPTS_PASS exact={a} canonical={b}")

if __name__ == "__main__":
    main()
