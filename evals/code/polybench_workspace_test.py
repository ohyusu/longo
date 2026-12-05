from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from polybench_evaluator import EvaluationError, sha256_bytes, sha256_file
from polybench_hydration_artifact import (
    HYDRATION_EVIDENCE,
    HydrationArtifactError,
    load_hydrated_maven_cache,
    snapshot_cache,
)
from polybench_workspace import _local_image_id, snapshot_workspace


class PolyBenchWorkspaceTest(unittest.TestCase):
    def hydration_fixture(self, root: Path) -> tuple[Path, Path, dict, dict, str, str]:
        materialized = root / "materialized"
        materialized.mkdir()
        hydration = root / "hydration"
        repository = hydration / "repository"
        repository.mkdir(parents=True)
        (repository / "artifact.pom").write_text("frozen", encoding="utf-8")
        digest, files, total = snapshot_cache(repository)
        cache_preflight_bytes = total + 1024
        metadata = {
            "corpusId": "corpus-v1",
            "source": {"sha256": "1" * 64},
            "selection": {"selectedRecordsSha256": "2" * 64},
            "evaluator": {"architecture": "linux/amd64"},
        }
        verifier = {
            "id": "example__project-1",
            "repository": "example/project",
            "baseCommit": "3" * 40,
            "image": "example.invalid/image@sha256:" + "4" * 64,
            "testPatch": "diff --git a/a b/a\n",
            "testCommand": "mvn test",
        }
        metadata_digest = "5" * 64
        task_digest = "6" * 64
        evidence = {
            "schemaVersion": 1,
            "evidence": HYDRATION_EVIDENCE,
            "hydratorRevision": sha256_file(
                Path(__file__).with_name("polybench_maven_hydration.py")
            ),
            "taskId": verifier["id"],
            "repository": verifier["repository"],
            "baseCommit": verifier["baseCommit"],
            "image": verifier["image"],
            "platform": "linux/amd64",
            "corpus": {
                "id": "corpus-v1",
                "metadataSha256": metadata_digest,
                "sourceSha256": "1" * 64,
                "selectedRecordsSha256": "2" * 64,
                "taskContractSha256": task_digest,
            },
            "network": {
                "phase": "dependency-hydration",
                "containerNetwork": "default",
                "mavenMirror": "https://repo.maven.apache.org/maven2",
                "hostMounts": [],
                "providerCredentialEnvironmentForwarded": [],
                "referencePatchForwarded": False,
            },
            "testPatchSha256": sha256_bytes(verifier["testPatch"].encode()),
            "testCommandSha256": sha256_bytes(verifier["testCommand"].encode()),
            "hydrationCommand": {
                "startError": None,
                "timedOut": False,
                "exitCode": 1,
                "durationMs": 10,
            },
            "hostStorage": {
                "initialFreeBytes": 2 * 1024 * 1024 * 1024,
                "minimumStartFreeBytes": 1024 * 1024 * 1024,
                "evidenceReserveBytes": 8 * 1024 * 1024,
                "cachePreflightBytes": cache_preflight_bytes,
                "preCopyFreeBytes": 1024 * 1024 * 1024,
                "requiredPreCopyFreeBytes": (
                    cache_preflight_bytes + 512 * 1024 * 1024
                ),
            },
            "cache": {
                "relativePath": "repository",
                "treeSha256": digest,
                "files": files,
                "bytes": total,
                "lastUpdatedFiles": 0,
            },
            "cacheReady": True,
            "cleanupVerified": True,
            "settled": True,
            "infrastructureFailure": "",
            "referencePatchUsed": False,
            "modelWorkspaceUsed": False,
            "taskSuccessEvaluated": False,
            "modelResults": 0,
        }
        (hydration / "hydration.json").write_text(
            json.dumps(evidence), encoding="utf-8"
        )
        return hydration, materialized, metadata, verifier, metadata_digest, task_digest

    def test_accepts_podman_and_docker_image_id_shapes(self) -> None:
        digest = "a" * 64

        self.assertEqual(digest, _local_image_id(digest + "\n"))
        self.assertEqual(digest, _local_image_id("sha256:" + digest + "\n"))

    def test_rejects_empty_or_unbounded_image_inspect_output(self) -> None:
        for value in ("", "not-an-id", "a" * 65):
            with self.subTest(value=value):
                with self.assertRaisesRegex(EvaluationError, "invalid image id"):
                    _local_image_id(value)

    def test_accepts_hash_locked_hydrated_cache(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            fixture = self.hydration_fixture(Path(directory))
            repository, facts = load_hydrated_maven_cache(*fixture)

        self.assertIsNotNone(repository)
        self.assertEqual(1, facts["cacheFiles"])
        self.assertEqual(1, facts["hydrationCommandExitCode"])

    def test_rejects_hydrated_cache_byte_drift(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            fixture = self.hydration_fixture(Path(directory))
            (fixture[0] / "repository" / "artifact.pom").write_text(
                "drifted", encoding="utf-8"
            )

            with self.assertRaisesRegex(HydrationArtifactError, "bytes drifted"):
                load_hydrated_maven_cache(*fixture)

    def test_snapshot_cache_hashes_large_files_without_reading_them_at_once(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            repository = Path(directory) / "repository"
            repository.mkdir()
            (repository / "large.artifact").write_bytes(b"x" * (2 * 1024 * 1024))

            with patch.object(
                Path,
                "read_bytes",
                side_effect=AssertionError("snapshot must stream file content"),
            ):
                digest, files, total = snapshot_cache(repository)

        self.assertEqual(1, files)
        self.assertEqual(2 * 1024 * 1024, total)
        self.assertEqual(64, len(digest))

    def test_snapshot_workspace_hashes_large_files_without_reading_them_at_once(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            workspace = Path(directory) / "workspace"
            workspace.mkdir()
            (workspace / "large.bin").write_bytes(b"y" * (2 * 1024 * 1024))

            with patch.object(
                Path,
                "read_bytes",
                side_effect=AssertionError("workspace snapshot must stream file content"),
            ):
                digest, files, total = snapshot_workspace(workspace)

        self.assertEqual(1, files)
        self.assertEqual(2 * 1024 * 1024, total)
        self.assertEqual(64, len(digest))


if __name__ == "__main__":
    unittest.main()
