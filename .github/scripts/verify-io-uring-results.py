#!/usr/bin/env python3
"""Asserts that the required io_uring listener test ran instead of skipping.

The native-io-uring CI job runs with -Daxiom.requireNativeTransport=true, so an unusable
io_uring fails a test rather than aborting it with an assumption. This script adds the
evidence check on the JUnit XML: the TransportSelectionTest suite must contain test cases,
have no failures or errors, and its AUTO-selection case must not be skipped.

Usage:
  verify-io-uring-results.py [XML_FILE]

The default file is the TransportSelectionTest report of integrationTestIoUring.
"""
import sys
import xml.etree.ElementTree as ET

DEFAULT_RESULT = (
    "axiom-http/build/test-results/integrationTestIoUring/"
    "TEST-com.jsgalactic.axiom.http.internal.TransportSelectionTest.xml"
)
TARGET_TEST = "autoPicksTheNativeTransportExactlyWhenTheBuildProvidesIt"


def fail(message):
    """Prints a GitHub Actions error annotation and returns a failing exit status."""
    print(f"::error::{message}")
    return 1


def verify(path):
    """Checks the report at path and returns 0 only when the io_uring case really ran."""
    try:
        root = ET.parse(path).getroot()
    except (OSError, ET.ParseError) as error:
        return fail(f"Cannot read {path}: {error}")

    cases = root.findall("testcase")
    if not cases:
        return fail(f"No testcase elements in {path}; io_uring tests did not run.")

    failures = root.get("failures")
    errors = root.get("errors")
    if failures != "0" or errors != "0":
        return fail(f"Suite has failures={failures} and errors={errors}; both must be 0.")

    target = next(
        (case for case in cases if case.get("name", "").split("(")[0] == TARGET_TEST), None
    )
    if target is None:
        return fail(f"Missing {TARGET_TEST} in {path}; io_uring selection was not exercised.")

    if target.find("skipped") is not None or target.get("skipped") not in (None, "0"):
        return fail(f"{TARGET_TEST} was skipped; a real io_uring listener was not proven.")
    if target.find("failure") is not None or target.find("error") is not None:
        return fail(f"{TARGET_TEST} failed; a real io_uring listener was not proven.")

    print(f"Verified a real io_uring listener: {len(cases)} test cases, no failures or errors.")
    return 0


if __name__ == "__main__":
    report = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_RESULT
    sys.exit(verify(report))
