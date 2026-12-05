from __future__ import annotations

import contextlib
import copy
import hashlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock

import evaluation_baseline as baseline


class EvaluationBaselineTest(unittest.TestCase):
    def test_repository_baseline_is_frozen_and_covers_all_lanes(self) -> None:
        manifest, artifacts, _ = baseline.validate_manifest(baseline.DEFAULT_MANIFEST)

        self.assertEqual({"coding", "cost", "causal", "chaos"}, set(manifest["lanes"]))
        self.assertEqual(2, len(artifacts))
        reliability = next(item for item in artifacts if item["id"] == "adversarial-reliability-v1")
        self.assertEqual({"AUTOMATED": 17, "OPEN_EXTERNAL": 2}, reliability["scenarioCounts"])
        self.assertCountEqual(
            ["real-large-repository-jvm-repair", "durable-external-write-response-loss"],
            reliability["openExternalScenarios"],
        )
        provider = next(c for c in manifest["checks"] if c["id"] == "provider-occurrence-evidence")
        self.assertEqual("ProductProviderTelemetryModelTest", provider["surefireEvidence"][0]["test"])
        self.assertEqual(14, len(set(provider["surefireEvidence"][0]["methods"])))

    def test_empty_green_subprocess_cannot_certify_declared_java_tests(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            module = root / "sample"
            module.mkdir()
            (module / "pom.xml").write_text("<project/>", encoding="utf-8")
            check = {
                "id": "meter", "argv": ["{python}", "-c", "pass"], "timeoutSeconds": 5, "lanes": ["cost"],
                "surefireEvidence": [{"module": "sample", "test": "ExactTest", "methods": ["measure"]}],
            }
            with mock.patch.object(baseline, "ROOT", root), contextlib.redirect_stderr(io.StringIO()):
                result = baseline.run_check(check, sys.executable)
        self.assertEqual(0, result["exitCode"])
        self.assertFalse(result["passed"])
        self.assertIn("stale test report: sample/ExactTest", result["evidenceError"])

    def test_rerun_only_dispatches_selected_check_and_keeps_full_result_intact(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            default = Path(directory) / "evaluation-baseline-report.json"
            default.write_text("prior full run", encoding="utf-8")
            for passed in (True, False):
                result = {"id": "provider-meter", "lanes": ["cost"], "passed": passed}
                with mock.patch.object(baseline, "DEFAULT_REPORT", default), \
                        mock.patch.object(baseline, "repository_identity", return_value={}), \
                        mock.patch.object(baseline, "run_check", return_value=result) as invoke, \
                        contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                    self.assertEqual(0 if passed else 1, baseline.main(["--check", "provider-meter"]))
                self.assertEqual(1, invoke.call_count)
                self.assertEqual("provider-meter", invoke.call_args.args[0]["id"])
                report = json.loads(default.with_name("evaluation-baseline-check-report.json").read_bytes())
                self.assertEqual("check", report["mode"])
                self.assertEqual([result], report["checks"])
                self.assertEqual([] if passed else ["provider-meter"], report["failedChecks"])
                self.assertIsNone(report["overallPassed"])
                self.assertTrue(all(lane["passed"] is None for lane in report["lanes"].values()))
                self.assertEqual("prior full run", default.read_text(encoding="utf-8"))

    def test_validate_only_leaves_execution_outcomes_unset(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            report_path = Path(directory) / "report.json"
            with mock.patch.object(baseline, "run_check") as run, contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(0, baseline.main(["--validate-only", "--report", str(report_path)]))
            run.assert_not_called()
            report = json.loads(report_path.read_bytes())
        self.assertEqual("validate-only", report["mode"])
        self.assertEqual([], report["checks"])
        self.assertIsNone(report["overallPassed"])
        for lane in report["lanes"].values():
            self.assertEqual({"checks": [], "passed": None}, lane)

    def test_report_binds_the_manifest_validated_before_check_execution(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            artifact = b'{"ready": true}\n'
            (root / "artifact.json").write_bytes(artifact)
            lanes = ["coding", "cost", "causal", "chaos"]
            manifest = {
                "schemaVersion": 1, "suite": "original-reviewed-baseline", "lanes": lanes,
                "artifacts": [{
                    "id": "controlled-artifact", "path": "artifact.json",
                    "sha256": hashlib.sha256(artifact).hexdigest(),
                    "assertions": {"/ready": True},
                }],
                "checks": [{
                    "id": "controlled-check", "lanes": lanes,
                    "argv": ["never-executed", "original"], "timeoutSeconds": 1,
                }],
            }
            original = (json.dumps(manifest, indent=2) + "\n").encode("utf-8")
            manifest_path = root / "manifest.json"
            manifest_path.write_bytes(original)
            report_path = root / "report.json"
            dispatched = []

            def controlled_check(check, _python):
                dispatched.append(copy.deepcopy(check))
                replacement = copy.deepcopy(manifest)
                replacement["suite"] = "changed-after-validation"
                replacement["checks"][0]["argv"] = ["never-executed", "replacement"]
                replacement_path = root / "replacement.json"
                replacement_path.write_text(json.dumps(replacement), encoding="utf-8")
                replacement_path.replace(manifest_path)
                return {
                    "id": check["id"], "lanes": check["lanes"], "argv": list(check["argv"]),
                    "exitCode": 0, "timedOut": False, "passed": True,
                }

            with mock.patch.object(baseline, "ROOT", root), \
                    mock.patch.object(baseline, "repository_identity",
                                      return_value={"revision": "controlled", "dirty": False}), \
                    mock.patch.object(baseline, "run_check", side_effect=controlled_check), \
                    contextlib.redirect_stdout(io.StringIO()):
                code = baseline.main(["--manifest", str(manifest_path), "--report", str(report_path)])

            self.assertEqual(0, code)
            self.assertEqual([manifest["checks"][0]], dispatched)
            report = json.loads(report_path.read_bytes())
            self.assertEqual("execute", report["mode"])
            self.assertEqual(manifest["suite"], report["suite"])
            self.assertEqual(manifest["checks"][0]["argv"], report["checks"][0]["argv"])
            expected = hashlib.sha256(original).hexdigest()
            self.assertNotEqual(expected, hashlib.sha256(manifest_path.read_bytes()).hexdigest())
            self.assertEqual(expected, report["manifest"]["sha256"],
                             "The report must identify the bytes validated and used to dispatch checks")

    def test_digest_drift_fails_closed_before_any_check_runs(self) -> None:
        manifest = json.loads(baseline.DEFAULT_MANIFEST.read_text(encoding="utf-8"))
        changed = copy.deepcopy(manifest)
        changed["artifacts"][0]["sha256"] = "0" * 64
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "baseline.json"
            path.write_text(json.dumps(changed), encoding="utf-8")
            with self.assertRaisesRegex(baseline.BaselineError, "digest drifted"):
                baseline.validate_manifest(path)

    def test_missing_lane_fails_closed(self) -> None:
        manifest = json.loads(baseline.DEFAULT_MANIFEST.read_text(encoding="utf-8"))
        changed = copy.deepcopy(manifest)
        changed["checks"] = [
            check for check in changed["checks"] if "cost" not in check["lanes"]
        ]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "baseline.json"
            path.write_text(json.dumps(changed), encoding="utf-8")
            with self.assertRaisesRegex(baseline.BaselineError, "do not cover every lane"):
                baseline.validate_manifest(path)


if __name__ == "__main__":
    unittest.main()
