from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

import polybench_hydration_artifact as artifact


class HydratedCacheBoundaryTest(unittest.TestCase):
    def make_cache(self, root: Path) -> tuple[dict, dict]:
        root.mkdir(parents=True, exist_ok=True)
        repository = root / "repository"
        repository.mkdir()
        (repository / "fixture.jar").write_bytes(b"frozen-dependency")
        digest, files, total = artifact.snapshot_cache(repository)
        metadata = {
            "corpusId": "local-fixture",
            "source": {"sha256": "1" * 64},
            "selection": {"selectedRecordsSha256": "2" * 64},
            "evaluator": {"architecture": "linux/amd64"},
        }
        verifier = {
            "id": "example__project-1", "repository": "example/project",
            "baseCommit": "a" * 40, "image": "example@sha256:" + "b" * 64,
            "testPatch": "fixture patch", "testCommand": "fixture command",
        }
        evidence = {
            "schemaVersion": 1, "evidence": artifact.HYDRATION_EVIDENCE,
            "hydratorRevision": artifact._sha256_file(
                Path(artifact.__file__).with_name("polybench_maven_hydration.py")
            ),
            "taskId": verifier["id"], "repository": verifier["repository"],
            "baseCommit": verifier["baseCommit"], "image": verifier["image"],
            "platform": "linux/amd64",
            "testPatchSha256": artifact._sha256_bytes(verifier["testPatch"].encode()),
            "testCommandSha256": artifact._sha256_bytes(verifier["testCommand"].encode()),
            "cacheReady": True, "cleanupVerified": True, "settled": True,
            "infrastructureFailure": "", "referencePatchUsed": False,
            "modelWorkspaceUsed": False, "taskSuccessEvaluated": False, "modelResults": 0,
            "corpus": {
                "id": metadata["corpusId"], "metadataSha256": "3" * 64,
                "sourceSha256": "1" * 64, "selectedRecordsSha256": "2" * 64,
                "taskContractSha256": "4" * 64,
            },
            "network": {
                "phase": "dependency-hydration", "containerNetwork": "default",
                "mavenMirror": "https://repo.maven.apache.org/maven2", "hostMounts": [],
                "providerCredentialEnvironmentForwarded": [], "referencePatchForwarded": False,
            },
            "hydrationCommand": {"startError": None, "timedOut": False, "exitCode": 0, "durationMs": 1},
            "cache": {"relativePath": "repository", "treeSha256": digest,
                      "files": files, "bytes": total, "lastUpdatedFiles": 0},
            "hostStorage": {
                "minimumStartFreeBytes": artifact.HOST_STORAGE_START_MINIMUM,
                "evidenceReserveBytes": artifact.EVIDENCE_RESERVE_BYTES,
                "initialFreeBytes": 2 * 1024 ** 3, "preCopyFreeBytes": 2 * 1024 ** 3,
                "cachePreflightBytes": total,
                "requiredPreCopyFreeBytes": total + artifact.HOST_STORAGE_COPY_MARGIN,
            },
        }
        (root / "hydration.json").write_text(json.dumps(evidence), encoding="utf-8")
        return metadata, verifier

    def test_separate_frozen_cache_is_accepted(self) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary).resolve()
            corpus = root / "corpus"
            corpus.mkdir()
            cache = root / "cache"
            metadata, verifier = self.make_cache(cache)
            repository, _ = artifact.load_hydrated_maven_cache(
                cache, corpus, metadata, verifier, "3" * 64, "4" * 64
            )
            self.assertEqual(cache / "repository", repository)

    def test_corpus_cannot_also_be_the_hydrated_cache(self) -> None:
        self.assert_contained_cache_rejected(False)

    def test_nested_cache_cannot_enter_the_frozen_corpus(self) -> None:
        self.assert_contained_cache_rejected(True)

    def assert_contained_cache_rejected(self, nested: bool) -> None:
        with tempfile.TemporaryDirectory() as temporary:
            corpus = Path(temporary).resolve() / "corpus"
            corpus.mkdir()
            cache = corpus / "cache" if nested else corpus
            metadata, verifier = self.make_cache(cache)
            with self.assertRaisesRegex(artifact.HydrationArtifactError, "outside the corpus"):
                artifact.load_hydrated_maven_cache(
                    cache, corpus, metadata, verifier, "3" * 64, "4" * 64
                )


if __name__ == "__main__":
    unittest.main()
