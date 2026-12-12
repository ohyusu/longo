#!/usr/bin/env python3
"""Require fresh, complete Surefire evidence for every declared reliability method."""

import argparse
import hashlib
import json
import math
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

MODULE_ROOTS = (".", "models", "product", "testing", "integrations/compileflow", "services", "sessions")


def verify_reports(project_root, manifest, not_before):
    entries = [entry for scenario in manifest["scenarios"] if scenario["status"] == "AUTOMATED"
               for entry in scenario["evidence"]]
    reports = verify_evidence(project_root, entries, not_before)
    return sum(len(report["methods"]) for report in reports), len(reports)


def verify_evidence(project_root, entries, not_before, *, execution_id=None):
    if not math.isfinite(not_before) or not_before < 0:
        raise ValueError("Report freshness boundary must be a finite non-negative timestamp")
    project_root = Path(project_root)
    required = {
        (entry["module"], entry["test"], method)
        for entry in entries for method in entry["methods"]
    }
    if not required:
        raise ValueError("Reliability manifest contains no required test methods")
    observed = {}
    report_digests = {}
    for module, test, _ in sorted(required):
        key = (module, test)
        if key in observed:
            continue
        directories = [
            project_root / root / module for root in MODULE_ROOTS
            if (project_root / root / module / "pom.xml").is_file()
        ]
        if len(directories) != 1:
            raise ValueError(f"Expected exactly one module directory: {module}")
        reports = sorted((directories[0] / "target" / "surefire-reports").glob(f"TEST-*.{test}.xml"))
        if len(reports) != 1 or reports[0].stat().st_mtime < not_before:
            raise ValueError(f"Missing, ambiguous or stale test report: {module}/{test}")
        xml = reports[0].read_bytes()
        suite = ET.fromstring(xml)
        if execution_id is not None:
            ids = [item.get("value") for item in suite.findall("properties/property")
                   if item.get("name") == "longo.reliability.execution"]
            if ids != [execution_id]:
                raise ValueError(f"Report belongs to a different execution: {module}/{test}")
        suite_name = suite.get("name", "")
        if (suite.tag != "testsuite" or suite_name.rsplit(".", 1)[-1] != test
                or reports[0].name != f"TEST-{suite_name}.xml"):
            raise ValueError(f"Report identity does not match requested test: {module}/{test}")
        if any(int(suite.get(name, "-1")) != 0 for name in ("failures", "errors", "skipped")):
            raise ValueError(f"Failed or skipped tests: {module}/{test}")
        cases = suite.findall("testcase")
        if int(suite.get("tests", "-1")) != len(cases) or not cases:
            raise ValueError(f"Invalid test count: {module}/{test}")
        if any(any(case.find(tag) is not None for tag in ("failure", "error", "skipped")) for case in cases):
            raise ValueError(f"Unsuccessful testcase: {module}/{test}")
        if any(case.get("classname", "") != suite_name for case in cases):
            raise ValueError(f"Testcase identity does not match report: {module}/{test}")
        observed[key] = {
            case.get("name", "").split("(", 1)[0].split("[", 1)[0] for case in cases
        }
        report_digests[key] = hashlib.sha256(xml).hexdigest()
    missing = [
        (module, test, method) for module, test, method in sorted(required)
        if method not in observed[(module, test)]
    ]
    if missing:
        raise ValueError(f"Required test methods did not execute: {missing}")
    return [{"module": module, "test": test, "xmlSha256": digest,
             "methods": sorted(m for mod, cls, m in required if (mod, cls) == (module, test))}
            for (module, test), digest in report_digests.items()]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("not_before", type=float)
    parser.add_argument("--project-root", type=Path, default=Path("."))
    args = parser.parse_args()
    try:
        manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
        methods, reports = verify_reports(args.project_root, manifest, args.not_before)
    except (OSError, ValueError, KeyError, TypeError, ET.ParseError) as error:
        print(f"Reliability evidence rejected: {error}", file=sys.stderr)
        return 1
    print(f"Verified {methods} exact test method contracts in {reports} fresh reports")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
