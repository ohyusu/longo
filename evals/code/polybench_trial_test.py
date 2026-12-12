from __future__ import annotations

import json
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import polybench_trial as trial
from polybench_workspace import snapshot_workspace


class PolyBenchTrialTest(unittest.TestCase):
    def test_only_production_source_is_admissible(self):
        source = "module/src/main/java/example/Parser.java"
        self.assertTrue(trial.production_only([source]))
        for other in ("src/test/java/Other.java", "pom.xml", "target/src/main/java/Code.java", ".git/config"):
            self.assertFalse(trial.production_only([source, other]))

    def test_mode_changes_affect_workspace_identity(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            script = root / "mvnw"
            script.write_text("echo fixture")
            script.chmod(0o644)
            first = snapshot_workspace(root)
            script.chmod(0o755)
            self.assertNotEqual(first, snapshot_workspace(root))
            script.chmod(0o644)
            self.assertEqual(first, snapshot_workspace(root))

    def test_agent_resources_require_executor_receipt_matching_actual_oci_flags(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            artifacts = Path(directory)
            control = artifacts / "execution-control"
            control.mkdir()
            receipt_path = control / "oci-resource-profile.json"
            with self.assertRaises(trial.EvaluationError):
                trial.agent_resource_receipt(artifacts, "2", "2g", 256)
            receipt = {"schemaVersion": 1, "containerId": "a" * 64,
                       "resources": {"cpus": "2", "memory": "2g", "pids": 256},
                       "ociArguments": ["--pids-limit=256", "--memory=2g", "--cpus=2"]}
            receipt_path.write_text(json.dumps(receipt), encoding="utf-8")
            accepted = trial.agent_resource_receipt(artifacts, "2", "2g", 256)
            self.assertEqual("APPLIED", accepted["status"])
            self.assertEqual(receipt["resources"], accepted["resources"])
            receipt["ociArguments"][-1] = "--cpus=4"
            receipt_path.write_text(json.dumps(receipt), encoding="utf-8")
            with self.assertRaises(trial.EvaluationError):
                trial.agent_resource_receipt(artifacts, "2", "2g", 256)

    def test_untracked_candidate_patch_uses_git_applicable_canonical_paths(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            workspace = root / "workspace"
            output = root / "output"
            workspace.mkdir()
            output.mkdir()
            self._git(workspace, "init", "-q")
            self._git(workspace, "config", "user.name", "Longo Test")
            self._git(workspace, "config", "user.email", "longo@example.invalid")
            (workspace / "tracked.txt").write_text("base\n", encoding="utf-8")
            self._git(workspace, "add", "tracked.txt")
            self._git(workspace, "commit", "-q", "-m", "base")
            base_commit = self._git(workspace, "rev-parse", "HEAD").stdout.strip()
            new_file = workspace / "nested" / "new.txt"
            new_file.parent.mkdir()
            new_file.write_text("candidate\n", encoding="utf-8")

            patch_path, evidence = trial.extract_candidate(
                workspace,
                output,
                {
                    "baseCommit": base_commit,
                    "testPatch": (
                        "diff --git a/hidden/Test.java b/hidden/Test.java\n"
                        "--- a/hidden/Test.java\n"
                        "+++ b/hidden/Test.java\n"
                    ),
                },
                10,
            )

            self.assertIsNotNone(patch_path)
            assert patch_path is not None
            candidate = patch_path.read_text(encoding="utf-8")
            self.assertIn(
                "diff --git a/nested/new.txt b/nested/new.txt",
                candidate,
            )
            self.assertNotIn("a/./", candidate)
            self.assertEqual(["nested/new.txt"], evidence["paths"])
            new_file.unlink()
            checked = self._git(workspace, "apply", "--check", str(patch_path), check=False)
            self.assertEqual("", checked.stderr)
            self.assertEqual(0, checked.returncode)

    def test_git_snapshot_excludes_only_the_volatile_index_bytes(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            git = Path(directory)
            (git / "config").write_text("safe=true\n", encoding="utf-8")
            (git / "index").write_bytes(b"stat-cache-one")
            first = snapshot_workspace(
                git, ignored_relative_paths=frozenset({"index"})
            )
            (git / "index").write_bytes(b"stat-cache-two")
            second = snapshot_workspace(
                git, ignored_relative_paths=frozenset({"index"})
            )
            self.assertEqual(first, second)
            (git / "config").write_text("safe=false\n", encoding="utf-8")
            third = snapshot_workspace(
                git, ignored_relative_paths=frozenset({"index"})
            )
            self.assertNotEqual(first[0], third[0])

    def test_adapter_identity_hashes_absolute_regular_input_artifacts(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            workspace = root / "workspace"
            workspace.mkdir()
            executable = root / "bun"
            executable.write_text("#!/bin/sh\n", encoding="utf-8")
            executable.chmod(0o700)
            bundle = root / "adapter.js"
            bundle.write_text("console.log('bound');\n", encoding="utf-8")

            command, identity = trial.exact_adapter_command(
                [str(executable), str(bundle), "--flag"], workspace
            )

        self.assertEqual(str(executable.resolve()), command[0])
        self.assertEqual(1, len(identity["inputs"]))
        self.assertEqual(str(bundle.resolve()), identity["inputs"][0]["path"])
        self.assertEqual(64, len(identity["inputs"][0]["sha256"]))

    def test_runtime_environment_preserves_explicit_transport_without_home(self) -> None:
        environment = {
            "HOME": "/Users/example",
            "PATH": "/usr/bin:/bin",
            "CONTAINER_HOST": "ssh://core@example.invalid/run/podman.sock",
            "CONTAINER_SSHKEY": "/keys/podman",
            "DEEPSEEK_API_KEY": "must-not-leak",
        }

        with patch.object(trial, "run_control_process") as run:
            result = trial.adapter_runtime_environment(
                Path("/usr/bin/podman"), "podman", environment, 10
            )

        run.assert_not_called()
        self.assertEqual(
            {
                "CONTAINER_HOST": "ssh://core@example.invalid/run/podman.sock",
                "CONTAINER_SSHKEY": "/keys/podman",
            },
            result,
        )

    def test_runtime_environment_resolves_default_podman_connection(self) -> None:
        response = {
            "startError": None,
            "exitCode": 0,
            "timedOut": False,
            "stdout": json.dumps([
                {
                    "Name": "machine",
                    "URI": "ssh://core@127.0.0.1:51255/run/user/501/podman.sock",
                    "Identity": "/keys/machine",
                    "Default": True,
                }
            ]),
        }
        with patch.object(trial, "run_control_process", return_value=response):
            result = trial.adapter_runtime_environment(
                Path("/usr/bin/podman"),
                "podman",
                {"HOME": "/Users/example", "PATH": "/usr/bin:/bin"},
                10,
            )

        self.assertEqual(
            {
                "CONTAINER_HOST": "ssh://core@127.0.0.1:51255/run/user/501/podman.sock",
                "CONTAINER_SSHKEY": "/keys/machine",
            },
            result,
        )

    @staticmethod
    def _git(
        workspace: Path,
        *arguments: str,
        check: bool = True,
    ) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            ["git", "-C", str(workspace), *arguments],
            check=check,
            capture_output=True,
            text=True,
        )


if __name__ == "__main__":
    unittest.main()
