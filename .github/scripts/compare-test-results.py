#!/usr/bin/env python3
"""Fail only on unit-test failures that are not in .github/known-failing-tests.txt.

Reads the JUnit XML reports Gradle writes for :app:testDebugUnitTest. No reports
means the sources did not compile or the tests never ran, which also fails.
"""
import glob
import sys
import xml.etree.ElementTree as ET

KNOWN_FILE = ".github/known-failing-tests.txt"
REPORTS = "app/build/test-results/testDebugUnitTest/*.xml"


def main() -> int:
    with open(KNOWN_FILE, encoding="utf-8") as handle:
        known = {line.strip() for line in handle if line.strip() and not line.startswith("#")}
    failed = set()
    total = 0
    for path in glob.glob(REPORTS):
        for case in ET.parse(path).getroot().iter("testcase"):
            total += 1
            if case.find("failure") is not None or case.find("error") is not None:
                simple = case.get("classname", "").split(".")[-1]
                failed.add(f"{simple} > {case.get('name', '')}")
    if total == 0:
        print("No unit-test reports: compilation failed or the tests did not run.")
        return 1
    new = sorted(failed - known)
    passing = sorted(known - failed)
    print(f"{total} tests, {len(failed)} failed, {len(new)} not in the known list.")
    for name in new:
        print(f"NEW FAILURE: {name}")
    for name in passing:
        print(f"Now passing, remove from {KNOWN_FILE}: {name}")
    return 1 if new else 0


if __name__ == "__main__":
    sys.exit(main())
