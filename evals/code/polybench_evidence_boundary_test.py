from __future__ import annotations

import json
import os
import shutil
import tempfile
import unittest
from argparse import Namespace
from pathlib import Path
from unittest.mock import patch

from polybench_evaluator import (
    SUREFIRE_REPORT_CLEANUP,
    SUREFIRE_REPORT_DISPLAY,
    UPSTREAM_DATASET,
    UPSTREAM_DATASET_URL,
    UPSTREAM_EVALUATOR,
    UPSTREAM_EVALUATOR_REVISION,
    UPSTREAM_REGISTRY_PREFIX,
    evaluate,
)


class PolyBenchEvidenceBoundaryTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temporary = tempfile.TemporaryDirectory(prefix="polybench-evidence-test-")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.materialized = self.root / "corpus"
        (self.materialized / "verifier").mkdir(parents=True)
        self.task = "example__repository-1"
        metadata = {
            "schemaVersion": 1,
            "corpusId": "synthetic-boundary-test",
            "purpose": "development",
            "source": {
                "dataset": UPSTREAM_DATASET,
                "url": UPSTREAM_DATASET_URL,
                "sha256": "1" * 64,
                "bytes": 1,
                "license": "synthetic test fixture",
            },
            "evaluator": {
                "repository": UPSTREAM_EVALUATOR,
                "revision": UPSTREAM_EVALUATOR_REVISION,
                "registryPrefix": UPSTREAM_REGISTRY_PREFIX,
                "imageTag": "v1.1",
                "architecture": "linux/amd64",
            },
            "selection": {
                "taskCount": 1,
                "repositoryCount": 1,
                "categories": {"bug": 1},
                "selectedRecordsSha256": "2" * 64,
            },
            "contamination": {
                "origin": "synthetic",
                "trainingRisk": "test-only",
                "benchmarkEligible": False,
                "notes": "Synthetic OCI argv fixture; no real container or model.",
            },
            "goldPatchIncluded": False,
        }
        contract = {
            "id": self.task,
            "repository": "example/repository",
            "baseCommit": "1" * 40,
            "pullNumber": 1,
            "createdAt": "2026-10-25T00:00:00Z",
            "category": "bug",
            "testPatch": "synthetic test patch",
            "dockerfile": "FROM synthetic",
            "testCommand": "mvn test",
            "failToPass": ["example.TargetTest.fixesIssue"],
            "passToPass": [
                "example.TargetTest.alreadyWorks",
                "example.TargetTest.keepsBehavior",
            ],
            "image": UPSTREAM_REGISTRY_PREFIX + self.task + "@sha256:" + "3" * 64,
        }
        (self.materialized / "metadata.json").write_text(json.dumps(metadata), encoding="utf-8")
        (self.materialized / "verifier" / (self.task + ".json")).write_text(
            json.dumps(contract), encoding="utf-8",
        )
        self.runtime = self.root / "docker"
        shutil.copyfile(Path(__file__).with_name("polybench_evaluator_fake_runtime.py"), self.runtime)
        self.runtime.chmod(0o700)
        self.candidate = self.root / "candidate.patch"
        self.candidate.write_text("synthetic candidate patch\n", encoding="utf-8")

    def evaluate_mode(self, mode: str) -> dict:
        environment = {
            "LONGO_FAKE_OCI_ROOT": str(self.root / "engine"),
            "LONGO_FAKE_OCI_MODE": mode,
        }
        with patch.dict(os.environ, environment):
            result, settled = evaluate(Namespace(
                materialized=self.materialized, task=self.task, patch=self.candidate,
                runtime=str(self.runtime), output=self.root / "result.json",
                pull=False, timeout=10, engine_timeout=5, cpus="1", memory="256m", pids=32,
            ))
        self.assertTrue(settled, result["infrastructureFailure"])
        self.assertTrue(result["cleanupVerified"])
        return result

    def test_failed_target_tests_are_distinct_from_targets_without_an_outcome(self) -> None:
        path = self.materialized / "verifier" / (self.task + ".json")
        contract = json.loads(path.read_text(encoding="utf-8"))
        contract["failToPass"].append("example.TargetTest.unselected")
        path.write_text(json.dumps(contract), encoding="utf-8")
        result = self.evaluate_mode("unresolved")
        evidence = result["testEvidence"]
        self.assertFalse(result["resolved"])
        self.assertEqual(["example.TargetTest.fixesIssue"], evidence["failedFailToPass"])
        self.assertEqual(["example.TargetTest.unselected"], evidence["unobservedFailToPass"])
        self.assertEqual(sorted(contract["failToPass"]), evidence["missingFailToPass"])

    def test_unobserved_pass_to_pass_tests_cannot_resolve_the_contract(self) -> None:
        result = self.evaluate_mode("missing-pass-to-pass")
        self.assertFalse(result["resolved"])
        self.assertEqual("pass-to-pass-missing", result["unresolvedReason"])
        self.assertEqual(
            ["example.TargetTest.alreadyWorks", "example.TargetTest.keepsBehavior"],
            result["testEvidence"]["missingPassToPass"],
        )

    def test_skipped_pass_to_pass_tests_are_unobserved(self) -> None:
        result = self.evaluate_mode("skipped-pass-to-pass")
        self.assertFalse(result["resolved"])
        self.assertEqual("pass-to-pass-missing", result["unresolvedReason"])

    def test_one_parseable_report_cannot_hide_an_unparseable_report(self) -> None:
        result = self.evaluate_mode("malformed-xml")
        self.assertFalse(result["resolved"])
        self.assertEqual("test-evidence-unparsed", result["unresolvedReason"])
        self.assertEqual(2, result["testEvidence"]["xmlFiles"])
        self.assertEqual(1, result["testEvidence"]["parsedXmlFiles"])

    def test_standard_display_requires_an_observed_build_status_and_successful_display(self) -> None:
        contract_path = self.materialized / "verifier" / f"{self.task}.json"
        contract = json.loads(contract_path.read_text())
        contract["testCommand"] = SUREFIRE_REPORT_CLEANUP + "mvn test; " + SUREFIRE_REPORT_DISPLAY
        contract_path.write_text(json.dumps(contract))
        for mode, build_status, reason in (("pass", None, "test-build-status-unknown"),
                                           ("nonzero-test", 0, "test-report-display-failure"),
                                           ("pass", 7, "")):
            with self.subTest(mode=mode, build_status=build_status), patch(
                    "polybench_evaluator.read_build_exit_code", return_value=build_status):
                result = self.evaluate_mode(mode)
                self.assertEqual(build_status, result["testRun"]["buildExitCode"])
                self.assertEqual(7 if mode == "nonzero-test" else 0, result["testRun"]["exitCode"])
                self.assertEqual(reason, result["unresolvedReason"])
                self.assertEqual(not reason, result["resolved"])

    def test_complete_per_test_evidence_can_resolve_even_when_test_command_is_nonzero(self) -> None:
        result = self.evaluate_mode("nonzero-test")
        self.assertEqual(7, result["testRun"]["exitCode"])
        self.assertTrue(result["resolved"])
        self.assertEqual([], result["testEvidence"]["missingPassToPass"])


if __name__ == "__main__":
    unittest.main()
