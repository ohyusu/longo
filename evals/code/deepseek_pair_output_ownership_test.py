"""Real offline DeepSeek CLI output ownership; synthetic files, no paid execution."""
import argparse
import contextlib
import hashlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock

import deepseek_pair as pair
import deepseek_pair_test as pair_fixtures
import deepseek_pair_recovery_test as recovery_fixtures


OWNER = Path(__file__).with_name("deepseek_pair.py")
SOURCE_OVERRIDE = None
OBSERVATIONS = []


class OutputOwnershipContract:
    command = None

    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="deepseek-output-ownership-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.output = self.root / "reports" / "report.json"
        self.output.parent.mkdir()
        self.foreign_bytes = b'{"foreignOwner":true}\n'
        if self.command in ("adjudicate", "adjudicate-ablation"):
            builder = (pair_fixtures.DeepSeekPairTest.result if self.command == "adjudicate"
                       else pair_fixtures.DeepSeekPairTest.ablation_result)
            for purpose in ("development", "held-out"):
                value = builder(purpose, [purpose + "-a", purpose + "-b"])
                (self.root / (purpose + ".json")).write_bytes(pair.canonical(value) + b"\n")
            self.arguments = [
                self.command, "--development", str(self.root / "development.json"),
                "--held-out", str(self.root / "held-out.json"),
                "--minimum-development-tasks", "1", "--minimum-held-out-tasks", "1",
            ]
        elif self.command == "recover-reasoning-polybench":
            self.run_root = self.root / "run"
            self.run_root.mkdir()
            tasks = ["fixture-a", "fixture-b"]
            recovery_fixtures.DeepSeekPairRecoveryTest.write_run(
                self.run_root, recovery_fixtures.DeepSeekPairRecoveryTest.plan(tasks), tasks)
            self.output = self.run_root / "report.json"
            self.arguments = [
                self.command, "--run-directory", str(self.run_root),
                "--task", tasks[0], "--task", tasks[1], "--purpose", "development",
            ]
        else:
            self.arguments = [self.command, "--purpose", "development"]
            for index, task in enumerate(("fixture-a", "fixture-b")):
                shard = self.root / ("shard-" + str(index))
                shard.mkdir()
                recovery_fixtures.DeepSeekPairRecoveryTest.write_run(
                    shard, recovery_fixtures.DeepSeekPairRecoveryTest.plan([task]), [task])
                retained = shard / "pair-result.json"
                # Only fixture timestamps are fixed; the CLI under test remains unpatched.
                with mock.patch.object(pair, "utc_now", return_value="2026-11-18T00:00:00Z"), \
                        contextlib.redirect_stdout(io.StringIO()):
                    self.assertEqual(0, pair.recover_reasoning_polybench(argparse.Namespace(
                        run_directory=str(shard), task=[task], purpose="development",
                        output=str(retained))))
                # Ordinary complete shards retain the original frozen plan, unlike recovery observations.
                value = pair.load_json(retained)
                value["plan"] = recovery_fixtures.DeepSeekPairRecoveryTest.plan([task])
                value["comparison"].pop("recovery")
                value["planSha256"] = pair.sha256_evidence(value["plan"])
                value["comparisonSha256"] = pair.sha256_evidence(value["comparison"])
                retained.write_bytes(pair.canonical(value) + b"\n")
                self.arguments.extend(["--pair-result", str(retained)])
        self.target = self.output.parent / "foreign-target.json"
        self.fixture_paths = sorted(path for path in self.root.rglob("*") if path.is_file())

    def fixture_digest(self):
        entries = {
            str(path.relative_to(self.root)): hashlib.sha256(path.read_bytes()).hexdigest()
            for path in self.fixture_paths
        }
        return hashlib.sha256(json.dumps(entries, sort_keys=True).encode()).hexdigest()

    def invoke(self, claim_after_mkdir=None):
        arguments = [*self.arguments, "--output", str(self.output)]
        stdout, stderr = io.StringIO(), io.StringIO()
        source = SOURCE_OVERRIDE if SOURCE_OVERRIDE is not None else OWNER.read_text(encoding="utf-8")
        before = self.fixture_digest()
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
        after = self.fixture_digest()
        OBSERVATIONS.append({
            "case": self.id(), "command": self.command, "status": status,
            "fixture_sha256_before": before, "fixture_sha256_after": after,
            "effective_owner_sha256": hashlib.sha256(source.encode()).hexdigest(),
        })
        self.assertEqual(before, after, "retained input fixtures changed")
        if claim_after_mkdir is not None:
            self.assertEqual(1, len(claims), "race hook must follow the real parent mkdir")
            self.assertEqual(claims[0], self.output.lstat().st_ino, "foreign inode was replaced")
        return status, stdout.getvalue(), stderr.getvalue()

    def assert_refused(self, result):
        status, stdout, stderr = result
        self.assertEqual(2, status)
        self.assertEqual("", stdout)
        self.assertIn("DeepSeek pair error:", stderr)
        self.assertNotIn("Traceback", stderr)

    def test_new_report_is_written_by_real_cli(self):
        if self.command != "recover-reasoning-polybench":
            self.output = self.root / "new" / "nested" / "report.json"
        status, stdout, stderr = self.invoke()
        self.assertEqual("", stderr)
        result = json.loads(stdout)
        self.assertEqual(result, json.loads(self.output.read_text()))
        if self.command in ("adjudicate", "adjudicate-ablation"):
            self.assertEqual(0 if result["admitted"] else 1, status)
        else:
            self.assertEqual(0, status)
            self.assertEqual("compileflow.deepseek-pair-result", result["kind"])
            self.assertEqual(2, result["comparison"]["pairedRuns"])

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


class AdjudicateOutputTest(OutputOwnershipContract, unittest.TestCase):
    command = "adjudicate"


class AblationOutputTest(OutputOwnershipContract, unittest.TestCase):
    command = "adjudicate-ablation"


class AggregateOutputTest(OutputOwnershipContract, unittest.TestCase):
    command = "aggregate-reasoning-polybench"


class RecoverOutputTest(OutputOwnershipContract, unittest.TestCase):
    command = "recover-reasoning-polybench"

    def test_output_outside_run_root_is_rejected(self):
        self.output = self.root / "outside-run.json"
        self.assert_refused(self.invoke())
        self.assertFalse(self.output.exists())


if __name__ == "__main__":
    unittest.main()
