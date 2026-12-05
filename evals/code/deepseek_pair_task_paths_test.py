"""Path ownership through the public paired-run entry; all subprocesses are forbidden."""

from __future__ import annotations

import argparse
import hashlib
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import deepseek_pair as pair


class DeepSeekPairTaskPathsTest(unittest.TestCase):
    def test_traversal_task_cannot_create_directories_outside_the_selected_output(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            arguments = self.arguments(root, "a/../../../outside/deep/task")
            failure = None
            with (
                patch.object(pair.shutil, "which", return_value=str(root / "fake-bun")),
                patch.object(pair, "bundle_first_party_adapters") as bundle,
                patch.object(pair, "verify_product_protocol_before_credential") as protocol,
                patch.object(pair, "require_model_environment") as credential,
                patch.object(pair.subprocess, "run", side_effect=AssertionError("No subprocess is allowed")) as child,
            ):
                try:
                    pair.run_pair(arguments)
                except Exception as error:
                    failure = error

            self.assertFalse((root / "outside").exists(),
                             "The task ID escaped output before a subprocess or verifier ran")
            self.assertFalse((root / "output").exists(), "Reject the plan before creating output")
            self.assertIsInstance(failure, pair.PairError)
            self.assertIn("task", str(failure))
            bundle.assert_not_called()
            protocol.assert_not_called()
            credential.assert_not_called()
            child.assert_not_called()

    def test_nested_task_name_is_rejected_during_secret_free_planning(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            arguments = self.arguments(root, "group/task")
            with patch.object(pair.shutil, "which", return_value=str(root / "fake-bun")):
                with self.assertRaisesRegex(pair.PairError, "task"):
                    pair.pair_plan(arguments)
            self.assertFalse((root / "output").exists())

    def test_regular_leaf_identity_is_preserved_in_plan_and_command(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            task = "example..task-1"
            arguments = self.arguments(root, task)
            with patch.object(pair.shutil, "which", return_value=str(root / "fake-bun")):
                plan = pair.pair_plan(arguments)
            self.assertEqual([task], plan["manifest"]["tasks"])
            command = pair.bench_run_command(arguments, plan, task, "candidate", root / "output")
            self.assertEqual(task, command[command.index("--task") + 1])
            self.assertEqual(hashlib.sha256(Path(arguments.manifest).read_bytes()).hexdigest(),
                             plan["manifest"]["manifestSha256"])

    @staticmethod
    def arguments(root: Path, task: str) -> argparse.Namespace:
        suite = root / "suite"
        suite.mkdir()
        (suite / "fixture").mkdir()
        (suite / "prompt.md").write_text("Synthetic plan only; do not execute.\n", encoding="utf-8")
        manifest = {
            "schemaVersion": 1, "corpusId": "synthetic-path-review", "purpose": "development",
            "tasks": [{
                "id": task, "taskType": "bug-fix", "language": "python", "buildSystem": "synthetic",
                "repository": {"fixture": "fixture", "revision": "synthetic-v1",
                               "treeSha256": hashlib.sha256(b"").hexdigest()},
                "promptFile": "prompt.md",
                "budgets": {"wallClockSeconds": 1, "maxCapturedOutputBytes": 1024, "maxTrajectoryBytes": 1024},
                "verification": {
                    "commands": [{"argv": ["must-never-run"], "timeoutSeconds": 1}],
                    "requiredChangedPaths": [], "allowedChangedGlobs": [], "forbiddenChangedGlobs": [],
                },
                "contamination": {"origin": "synthetic", "trainingRisk": "self-test-only",
                                  "benchmarkEligible": False},
            }],
        }
        manifest_path = suite / "manifest.json"
        manifest_path.write_bytes(pair.canonical(manifest) + b"\n")
        executable = root / "fake-bun"
        executable.write_text("#!/bin/sh\nexit 91\n", encoding="utf-8")
        executable.chmod(0o700)
        minimal = root / "minimal.js"
        product = root / "product.js"
        minimal.write_text("// synthetic inert adapter\n", encoding="utf-8")
        product.write_text("// synthetic inert adapter\n", encoding="utf-8")
        return argparse.Namespace(
            manifest=str(manifest_path), purpose="development", task=[], output=str(root / "output"),
            model="deepseek-v4-flash", reasoning_effort="high", max_output_tokens=8192,
            provider_fingerprint="synthetic-provider", seed=0, execution_profile="synthetic-profile",
            network_policy="none", toolchain_fingerprint="synthetic-toolchain",
            baseline_revision="synthetic-v1", candidate_revision="synthetic-v1",
            baseline_adapter_argv=None, candidate_adapter_argv=None, skip_product_build=True,
            _minimal_adapter=minimal, _product_adapter=product,
        )


if __name__ == "__main__":
    unittest.main()
