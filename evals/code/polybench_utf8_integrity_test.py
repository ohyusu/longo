from __future__ import annotations

import hashlib
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import polybench_evaluator as evaluator
import polybench_offline_admission as admission
import polybench_trial as trial


BAD = b"\xf0\x90\x80"  # Three invalid bytes become one three-byte U+FFFD under replacement decoding.
REPLACEMENT = "\ufffd".encode("utf-8")
ENVIRONMENT = {"PATH": "/usr/bin:/bin"}
REPORT_PATH = b"/testbed/target/surefire-reports/TEST-fixture.xml\0"


@unittest.skipUnless(os.name == "posix", "requires the real local process owner")
class Utf8EvidenceIntegrityTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temporary = tempfile.TemporaryDirectory(prefix="longo-eval-utf8-")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)

    def output(self, stdout: bytes, stderr: bytes = b"", limit: int = 8192) -> dict:
        program = (
            "import os;os.write(1,bytes.fromhex(" + repr(stdout.hex()) + "));"
            "os.write(2,bytes.fromhex(" + repr(stderr.hex()) + "))"
        )
        return evaluator.run_process([sys.executable, "-c", program], ENVIRONMENT, 5, limit)

    def runtime(self, version: bytes = b'{"version":"fixed"}', paths: bytes = REPORT_PATH,
                document: bytes = b"<testsuite/>") -> Path:
        executable = self.root / "podman"
        executable.write_text(
            "#!" + sys.executable + "\n"
            "import os,sys\n"
            "args=sys.argv[1:]\n"
            "if args[0]=='version': value=bytes.fromhex(" + repr(version.hex()) + ")\n"
            "elif len(args)>2 and args[2]=='find': value=bytes.fromhex(" + repr(paths.hex()) + ")\n"
            "elif len(args)>2 and args[2]=='cat': value=bytes.fromhex(" + repr(document.hex()) + ")\n"
            "else: raise SystemExit(3)\n"
            "os.write(1,value)\n",
            encoding="utf-8",
        )
        executable.chmod(0o700)
        return executable

    def runtime_carrier(self, result: dict) -> dict:
        # The consumer checks a persisted carrier; its command comes from real captured bytes.
        text = result["stdout"]
        return {
            "path": str(self.root / "podman"), "sha256": "a" * 64, "family": "podman",
            "controlEnvironmentNames": [],
            "engineVersion": {
                "sha256": hashlib.sha256(text.encode("utf-8")).hexdigest(),
                "command": evaluator.command_summary(result),
            },
        }

    def test_engine_identity_rejects_equal_length_replacement_corruption(self) -> None:
        runtime = self.runtime(version=b'{"version":"' + BAD + b'"}')
        with self.assertRaises(evaluator.EvaluationError):
            evaluator.engine_identity(runtime, "podman", ENVIRONMENT, 5)

    def test_xml_path_enumeration_cannot_promote_replaced_bytes(self) -> None:
        runtime = self.runtime(paths=b"/testbed/target/surefire-reports/TEST-" + BAD + b".xml\0")
        reports, evidence = evaluator.discover_xml(runtime, "fixture", ENVIRONMENT)
        self.assertFalse(evidence["complete"])
        self.assertEqual([], reports)

    def test_xml_content_cannot_promote_replaced_bytes(self) -> None:
        runtime = self.runtime(document=b'<testsuite name="' + BAD + b'"/>')
        reports, evidence = evaluator.discover_xml(runtime, "fixture", ENVIRONMENT)
        self.assertFalse(evidence["complete"])
        self.assertEqual([], reports)

    def test_candidate_text_requires_original_utf8_integrity(self) -> None:
        result = self.output(b"candidate-" + BAD)
        self.assertEqual(result["stdoutBytes"], len(result["stdout"].encode("utf-8")))
        with self.assertRaises(evaluator.EvaluationError):
            trial.complete_stdout(result, "candidate fixture")

    def test_untracked_patch_requires_original_utf8_integrity(self) -> None:
        git = self.root / "git"
        patch_bytes = (
            b"diff --git a/new.txt b/new.txt\nnew file mode 100644\n"
            b"--- /dev/null\n+++ b/new.txt\n@@ -0,0 +1 @@\n+" + BAD + b"\n"
        )
        git.write_text(
            "#!" + sys.executable + "\nimport os,sys\nargs=sys.argv[1:]\n"
            "code=0\n"
            "if 'rev-parse' in args: value=b'" + "b" * 40 + "\\n'\n"
            "elif '--no-index' in args:\n"
            " value=bytes.fromhex(" + repr(patch_bytes.hex()) + ")\n code=1\n"
            "elif 'ls-files' in args: value=b'new.txt\\0'\n"
            "else: value=b''\n"
            "os.write(1,value)\nraise SystemExit(code)\n",
            encoding="utf-8",
        )
        git.chmod(0o700)
        workspace, output = self.root / "workspace", self.root / "output"
        workspace.mkdir()
        output.mkdir()
        with patch.object(trial, "exact_git", return_value=(git, ENVIRONMENT)):
            with self.assertRaises(evaluator.EvaluationError):
                trial.extract_candidate(workspace, output, {
                    "baseCommit": "b" * 40,
                    "testPatch": "diff --git a/hidden/Test.java b/hidden/Test.java\n",
                }, 5)
        self.assertFalse((output / "candidate.patch").exists())

    def test_persisted_runtime_identity_keeps_the_capture_integrity_failure(self) -> None:
        result = self.output(b'{"version":"' + BAD + b'"}')
        with self.assertRaises(evaluator.EvaluationError):
            admission._runtime_identity(self.runtime_carrier(result), "fixture runtime")

    def test_persisted_complete_run_rejects_invalid_stdout(self) -> None:
        summary = evaluator.command_summary(self.output(b"test output " + BAD))
        with self.assertRaises(evaluator.EvaluationError):
            admission._verify_complete_run({"testRun": summary}, "fixture verification")

    def test_persisted_complete_run_rejects_invalid_stderr(self) -> None:
        summary = evaluator.command_summary(self.output(b"test output", BAD))
        with self.assertRaises(evaluator.EvaluationError):
            admission._verify_complete_run({"testRun": summary}, "fixture verification")

    def test_missing_integrity_attestation_remains_unproven(self) -> None:
        summary = evaluator.command_summary(self.output(b"known bytes"))
        summary.pop("stdoutUtf8Valid", None)
        summary.pop("stderrUtf8Valid", None)
        with self.assertRaises(evaluator.EvaluationError):
            admission._verify_complete_run({"testRun": summary}, "incomplete fixture")

    def test_literal_replacement_character_is_valid_engine_identity(self) -> None:
        version = b'{"version":"' + REPLACEMENT + b'"}'
        identity = evaluator.engine_identity(self.runtime(version=version), "podman", ENVIRONMENT, 5)
        self.assertEqual(hashlib.sha256(version).hexdigest(), identity["sha256"])

    def test_literal_replacement_character_is_valid_xml(self) -> None:
        document = b'<testsuite name="' + REPLACEMENT + b'"/>'
        reports, evidence = evaluator.discover_xml(self.runtime(document=document), "fixture", ENVIRONMENT)
        self.assertTrue(evidence["complete"])
        self.assertEqual(document, reports[0][1])

    def test_literal_replacement_character_preserves_complete_log_consumers(self) -> None:
        raw = b"known bytes " + REPLACEMENT
        result = self.output(raw, REPLACEMENT)
        self.assertEqual(raw.decode("utf-8"), trial.complete_stdout(result, "valid fixture"))
        admission._verify_complete_run({"testRun": evaluator.command_summary(result)}, "valid fixture")

    def test_utf8_integrity_does_not_replace_existing_truncation_guards(self) -> None:
        result = self.output(b"abcdef", limit=3)
        self.assertEqual("def", result["stdout"])
        self.assertEqual(6, result["stdoutBytes"])
        with self.assertRaises(evaluator.EvaluationError):
            trial.complete_stdout(result, "truncated fixture")


if __name__ == "__main__":
    unittest.main()
