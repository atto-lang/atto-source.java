"""Deterministic positive permutations and negative receipt controls."""
import copy
import itertools
import pathlib
import tempfile
import xml.etree.ElementTree as ET
from verify_match_arm_receipts import EXPECTED, verify


def report(suite, names):
    root = ET.Element("testsuite", name=suite, tests=str(len(names)),
                      errors="0", failures="0", skipped="0")
    for name in names:
        ET.SubElement(root, "testcase", name=name, classname=suite)
    return root


def main():
    positives = negatives = 0
    with tempfile.TemporaryDirectory() as tmp:
        path = pathlib.Path(tmp) / "report.xml"
        for suite, expected in EXPECTED.items():
            names = sorted(expected)
            for order in itertools.permutations(names):
                ET.ElementTree(report(suite, order)).write(path)
                assert verify(path, suite, expected) == len(names)
                positives += 1
            root = report(suite, names)

            def reject(mutate):
                nonlocal negatives
                bad = copy.deepcopy(root)
                mutate(bad)
                ET.ElementTree(bad).write(path)
                try:
                    verify(path, suite, expected)
                except (ValueError, KeyError, ET.ParseError):
                    negatives += 1
                else:
                    raise AssertionError("invalid receipt accepted")

            for i in range(len(names)):
                reject(lambda r: r.remove(r[i]))
                reject(lambda r: r[i].set("name", "unexpected"))
                reject(lambda r: r[i].set("classname", "other.Class"))
                reject(lambda r: r.append(copy.deepcopy(r[i])))
                for tag in ("error", "failure", "skipped", "flakyFailure",
                            "flakyError", "rerunFailure", "rerunError"):
                    reject(lambda r: ET.SubElement(r[i], tag))
            for key in ("errors", "failures", "skipped", "tests"):
                reject(lambda r: r.set(key, "-1"))
                reject(lambda r: r.attrib.pop(key))
            reject(lambda r: r.set("name", "other.Suite"))
            reject(lambda r: setattr(r, "tag", "other"))
            path.write_text("<testsuite>")
            try:
                verify(path, suite, expected)
            except ET.ParseError:
                negatives += 1
            else:
                raise AssertionError("malformed receipt accepted")
    print(f"RECEIPT_CONTROLS_PASS positive={positives} negative={negatives}")


if __name__ == "__main__":
    main()
