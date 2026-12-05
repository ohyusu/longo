"""Offline CLI report publication contracts; no adapters, Provider calls, or databases."""
import contextlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock

import harnessbench
from harnessbench_result_admission_test import result as retained_result


OWNER = Path(__file__).with_name("harnessbench.py")
SOURCE_OVERRIDE = None


class ReportOutputOwnershipContract:
    command = None

    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="harnessbench-output-ownership-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.output = self.root / "reports" / "report.json"
        self.output.parent.mkdir()
        self.target = self.root / "foreign-target.json"
        self.foreign_bytes = b'{"foreignOwner":true}\n'
        comparison = {
            "schemaVersion": 1, "corpusId": "offline-output-ownership",
            "taskId": "fixture", "taskContractSha256": "a" * 64,
            "fixtureTreeSha256": "b" * 64, "promptSha256": "c" * 64,
            "modelId": "offline-fixture", "providerFingerprint": "offline-fixture",
            "toolchainFingerprint": "python-self-test", "seed": 0,
            "executionProfile": "host-selftest", "networkPolicy": "none",
        }
        for arm in ("baseline", "candidate"):
            value = retained_result(True)
            value["metrics"]["contentFreePhaseAttribution"] = (
                harnessbench.content_free_phase_attribution([])
            )
            value.update({
                "schemaVersion": 1, "comparisonInput": comparison,
                "comparisonFingerprint": harnessbench.sha256_bytes(
                    harnessbench.canonical_json(comparison)),
                "corpus": {"taskId": "fixture"},
                "harness": {"id": arm, "revision": "offline-v1", "variant": "fixture"},
            })
            path = self.root / arm / "result.json"
            path.parent.mkdir()
            path.write_bytes(harnessbench.canonical_json(value) + b"\n")

    def invoke(self, claim_after_mkdir=None):
        if self.command == "compare":
            arguments = [
                "compare", "--baseline", str(self.root / "baseline"),
                "--candidate", str(self.root / "candidate"),
            ]
        else:
            arguments = ["screen-verification-detour", "--results", str(self.root / "baseline")]
        arguments += ["--output", str(self.output)]
        stdout, stderr = io.StringIO(), io.StringIO()
        source = SOURCE_OVERRIDE if SOURCE_OVERRIDE is not None else OWNER.read_text(encoding="utf-8")
        actual_mkdir = Path.mkdir
        claims = []

        def mkdir_then_claim(path, *args, **kwargs):
            value = actual_mkdir(path, *args, **kwargs)
            if path == self.output.parent and not claims and claim_after_mkdir is not None:
                claim_after_mkdir()
                claims.append(self.output.lstat().st_ino)
            return value

        with mock.patch.object(sys, "argv", [str(OWNER), *arguments]), \
                mock.patch.object(Path, "mkdir", mkdir_then_claim), \
                contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            try:
                exec(compile(source, str(OWNER), "exec"), {
                    "__name__": "__main__", "__file__": str(OWNER),
                })
            except SystemExit as error:
                status = error.code
            else:
                self.fail("the real CLI entry point did not return an exit status")
        if claim_after_mkdir is not None:
            self.assertEqual(1, len(claims), "race hook must run after the real parent mkdir")
            self.assertEqual(claims[0], self.output.lstat().st_ino, "foreign inode was replaced")
        return status, stdout.getvalue(), stderr.getvalue()

    def assert_refused(self, result):
        status, stdout, stderr = result
        self.assertEqual(2, status)
        self.assertEqual("", stdout)
        self.assertIn("HarnessBench error:", stderr)
        self.assertNotIn("Traceback", stderr)

    def test_new_report_is_written_by_real_cli(self):
        self.output = self.root / "new" / "nested" / "report.json"
        status, stdout, stderr = self.invoke()
        self.assertEqual(0, status)
        self.assertEqual("", stderr)
        self.assertEqual(json.loads(stdout), json.loads(self.output.read_text()))
        if self.command == "compare":
            self.assertEqual(1, json.loads(stdout)["pairedRuns"])
        else:
            self.assertEqual(1, json.loads(stdout)["distinctTasks"])
            self.assertFalse(json.loads(stdout)["paidHeldOutAllowed"])

    def test_existing_regular_file_is_preserved(self):
        self.output.write_bytes(self.foreign_bytes)
        inode = self.output.stat().st_ino
        self.assert_refused(self.invoke())
        self.assertEqual(inode, self.output.stat().st_ino)
        self.assertEqual(self.foreign_bytes, self.output.read_bytes())

    def test_existing_directory_is_preserved(self):
        self.output.mkdir()
        inode = self.output.stat().st_ino
        self.assert_refused(self.invoke())
        self.assertEqual(inode, self.output.stat().st_ino)
        self.assertEqual([], list(self.output.iterdir()))

    def test_dangling_symlink_is_not_followed(self):
        self.output.symlink_to(self.target)
        inode = self.output.lstat().st_ino
        self.assert_refused(self.invoke())
        self.assertTrue(self.output.is_symlink())
        self.assertEqual(inode, self.output.lstat().st_ino)
        self.assertEqual(str(self.target), str(self.output.readlink()))
        self.assertFalse(self.target.exists())

    def test_concurrent_regular_file_is_not_truncated(self):
        self.assert_refused(self.invoke(lambda: self.output.write_bytes(self.foreign_bytes)))
        self.assertEqual(self.foreign_bytes, self.output.read_bytes())

    def test_concurrent_dangling_symlink_is_not_followed(self):
        self.assert_refused(self.invoke(lambda: self.output.symlink_to(self.target)))
        self.assertTrue(self.output.is_symlink())
        self.assertEqual(str(self.target), str(self.output.readlink()))
        self.assertFalse(self.target.exists())


class CompareReportOutputTest(ReportOutputOwnershipContract, unittest.TestCase):
    command = "compare"


class ScreenReportOutputTest(ReportOutputOwnershipContract, unittest.TestCase):
    command = "screen-verification-detour"


if __name__ == "__main__":
    unittest.main()
