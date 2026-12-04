"""Validate exact, passing JUnit receipts for both match-arm guest suites."""
import pathlib
import sys
import xml.etree.ElementTree as ET

EXPECTED = {
    "dev.oreslang.MatchArmCompletion534GuestTest": frozenset({
        "nestedArmReturnJoinsInnermostScopeAndRunsCleanup",
        "missingArmOrIncompatibleNestedWidthRejects",
        "nestedCooperationPreservesArmPayloadAndCleanupOrder",
        "exactLocalIntResultCanJoinButCannotWidenNarrowResult",
        "exactArmLocalArithmeticJoinsWithoutErasingWidth",
        "checkedNestedArmArithmeticRetainsExactIntWidth",
        "arithmeticWidthWitnessCannotLaunderNarrowArmLocals",
    }),
    "dev.oreslang.CanonicalMatchJoinCurrentMainTest": frozenset({
        "bracedValueArmRunsCleanupBeforeJoining",
        "terminalVoidDoMatchExitsReturnFromVoidCallable",
        "invalidCallableReturnsAreRejectedByChecker",
        "literalJoinDoesNotEraseNumericWidthOrTrustUnprovenArmLocals",
        "discardedValueMatchCannotSatisfyNamedCallableReturn",
        "discardedMatchContinuesAndBareExpressionSuppliesArmValue",
    }),
}


def verify(path, suite, expected):
    root = ET.parse(path).getroot()
    if root.tag != "testsuite" or root.attrib.get("name") != suite:
        raise ValueError("unexpected suite identity")
    cases = root.findall("testcase")
    names = [case.attrib["name"] for case in cases]
    if len(names) != len(expected) or set(names) != expected:
        raise ValueError("missing, duplicate or unexpected testcase identity")
    if int(root.attrib["tests"]) != len(cases):
        raise ValueError("test count does not match testcase elements")
    if any(int(root.attrib[key]) != 0 for key in ("errors", "failures", "skipped")):
        raise ValueError("nonzero suite errors, failures or skips")
    for case in cases:
        if case.attrib.get("classname") != suite:
            raise ValueError("unexpected testcase class")
        if any(case.find(tag) is not None for tag in (
            "error", "failure", "skipped", "flakyFailure", "flakyError",
            "rerunFailure", "rerunError",
        )):
            raise ValueError("nonpassing or retried testcase")
    return len(cases)


def main():
    reports = pathlib.Path(sys.argv[1])
    counts = [verify(reports / f"TEST-{suite}.xml", suite, expected)
              for suite, expected in EXPECTED.items()]
    print(f"MATCH_ARM_RECEIPTS_PASS exact={counts[0]} canonical={counts[1]}")


if __name__ == "__main__":
    main()
