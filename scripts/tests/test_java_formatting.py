"""Failure evidence for the executed Java literal-preservation probe."""
import contextlib
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("verify_java_formatting", ROOT / "scripts/verify-java-formatting.py")
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)


class JavaFormattingEvidenceTest(unittest.TestCase):
    def verify_failure(self, formatter_result):
        with tempfile.TemporaryDirectory(prefix="longo-format-evidence-test-") as temporary:
            evidence = Path(temporary)
            args = SimpleNamespace(root=ROOT, offline=False, settings=None, global_settings=None,
                                   local_repository=None, evidence=evidence)
            calls = []

            def run(command, **options):
                calls.append((command, options["timeout"]))
                if command[-1] == "spotless:apply":
                    if isinstance(formatter_result, Exception):
                        raise formatter_result
                    return formatter_result
                return subprocess.CompletedProcess(command, 0, b"1:61\n", b"")

            captured = io.StringIO()
            with patch.object(probe.subprocess, "run", side_effect=run), contextlib.redirect_stdout(captured):
                result = probe.verify(args, "/test/mvnw", Path("/test/jdk"), evidence)
            report = json.loads((evidence / "result.json").read_text())
            summary = json.loads(captured.getvalue())
            self.assertEqual(result, 1)
            self.assertFalse(report["passed"])
            self.assertFalse(summary["passed"])
            self.assertEqual(report["commands"][-1]["label"], "format-apply")
            self.assertEqual(calls[-1][1], 300)
            self.assertTrue(all(timeout == 90 for _, timeout in calls[:-1]))
            self.assertEqual(summary["diagnostics"]["label"], "format-apply")
            return report, summary, (evidence / "format-apply.stdout").read_bytes(), (evidence / "format-apply.stderr").read_bytes()

    def test_timeout_preserves_partial_diagnostics_and_fails_closed(self):
        failure = subprocess.TimeoutExpired(["/test/mvnw", "spotless:apply"], 300,
                                            output=b"Downloading the pinned formatter\n", stderr=b"transfer pending\n")
        report, summary, stdout, stderr = self.verify_failure(failure)
        self.assertTrue(report["commands"][-1]["timedOut"])
        self.assertIsNone(report["commands"][-1]["exitCode"])
        self.assertEqual(stdout, b"Downloading the pinned formatter\n")
        self.assertEqual(stderr, b"transfer pending\n")
        self.assertIn("transfer pending", summary["diagnostics"]["stderrTail"])

    def test_formatter_exit_failure_is_not_reported_as_changed_literals(self):
        failure = subprocess.CompletedProcess(["/test/mvnw", "spotless:apply"], 17, b"", b"formatter failed\n")
        report, summary, _, stderr = self.verify_failure(failure)
        self.assertEqual(report["commands"][-1]["exitCode"], 17)
        self.assertNotIn("literalValuesEqual", report)
        self.assertEqual(stderr, b"formatter failed\n")
        self.assertEqual(summary["failure"], "format-apply failed")


if __name__ == "__main__":
    unittest.main()
