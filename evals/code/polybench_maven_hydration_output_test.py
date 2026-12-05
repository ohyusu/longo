"""Synthetic hydrate-entry path checks; no engine, Maven or network executes."""

from __future__ import annotations

import argparse
import hashlib
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import polybench_evaluator as evaluator
import polybench_maven_hydration as hydration


class HydrationOutputBoundaryTest(unittest.TestCase):
    def setUp(self) -> None:
        temporary = tempfile.TemporaryDirectory(prefix="hydration-output-boundary-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.materialized = self.root / "corpus"
        (self.materialized / "verifier").mkdir(parents=True)
        self.outside = self.root / "outside"
        self.outside.mkdir()
        self.task = "example__repository-1"
        metadata = {
            "schemaVersion": 1, "corpusId": "synthetic-output-boundary", "purpose": "development",
            "source": {"dataset": evaluator.UPSTREAM_DATASET, "url": evaluator.UPSTREAM_DATASET_URL,
                       "sha256": "1" * 64, "bytes": 1, "license": "synthetic fixture"},
            "evaluator": {"repository": evaluator.UPSTREAM_EVALUATOR,
                          "revision": evaluator.UPSTREAM_EVALUATOR_REVISION,
                          "registryPrefix": evaluator.UPSTREAM_REGISTRY_PREFIX,
                          "imageTag": "v1.1", "architecture": "linux/amd64"},
            "selection": {"taskCount": 1, "repositoryCount": 1, "categories": {"bug": 1},
                          "selectedRecordsSha256": "2" * 64},
            "contamination": {"origin": "synthetic", "trainingRisk": "test-only",
                              "benchmarkEligible": False, "notes": "No engine or model executes."},
            "goldPatchIncluded": False,
        }
        contract = {
            "id": self.task, "repository": "example/repository", "baseCommit": "3" * 40,
            "pullNumber": 1, "createdAt": "2026-10-28T00:00:00Z", "category": "bug",
            "testPatch": "synthetic test patch", "dockerfile": "FROM synthetic",
            "testCommand": "must-never-run", "failToPass": ["example.TargetTest.fixesIssue"],
            "passToPass": ["example.TargetTest.keepsBehavior"],
            "image": evaluator.UPSTREAM_REGISTRY_PREFIX + self.task + "@sha256:" + "4" * 64,
        }
        (self.materialized / "metadata.json").write_text(json.dumps(metadata), encoding="utf-8")
        (self.materialized / "verifier" / (self.task + ".json")).write_text(
            json.dumps(contract), encoding="utf-8")
        self.runtime = self.root / "docker"
        self.runtime.write_text("#!/bin/sh\nexit 91\n", encoding="utf-8")
        self.runtime.chmod(0o700)

    def test_dotdot_output_into_corpus_is_rejected_before_creation_or_engine(self) -> None:
        self.assert_rejected(self.outside / ".." / "corpus" / "hydrated")

    def test_symlink_parent_into_corpus_is_rejected_before_creation_or_engine(self) -> None:
        parent = self.root / "corpus-alias"
        parent.symlink_to(self.materialized, target_is_directory=True)
        self.assert_rejected(parent / "hydrated")

    def test_direct_output_inside_corpus_remains_rejected(self) -> None:
        self.assert_rejected(self.materialized / "hydrated")

    def test_ordinary_external_output_reaches_only_the_stopped_engine_boundary(self) -> None:
        self.assert_external(self.outside / "hydrated")

    def test_external_symlink_parent_remains_accepted(self) -> None:
        parent = self.root / "outside-alias"
        parent.symlink_to(self.outside, target_is_directory=True)
        self.assert_external(parent / "hydrated")

    def test_dangling_leaf_is_not_followed_into_a_new_output(self) -> None:
        target = self.outside / "must-not-be-created"
        output = self.root / "retained-link"
        output.symlink_to(target, target_is_directory=True)
        before = self.corpus_snapshot()

        value, failure, engine_calls = self.invoke(output)

        self.assertIsNone(value)
        self.assertIsInstance(failure, FileExistsError)
        self.assertEqual(0, engine_calls)
        self.assertTrue(output.is_symlink())
        self.assertFalse(target.exists())
        self.assertEqual(before, self.corpus_snapshot())

    def assert_rejected(self, output: Path) -> None:
        before = self.corpus_snapshot()

        value, failure, engine_calls = self.invoke(output)

        self.assertEqual(before, self.corpus_snapshot(),
                         "Rejected output must not create a repository or evidence reserve inside corpus")
        self.assertIsNone(value)
        self.assertIsInstance(failure, evaluator.EvaluationError)
        self.assertIn("outside the materialized corpus", str(failure))
        self.assertFalse(output.exists())
        self.assertEqual(0, engine_calls, "No engine identity or runtime operation is allowed")

    def assert_external(self, output: Path) -> None:
        before = self.corpus_snapshot()

        value, failure, engine_calls = self.invoke(output)

        self.assertIsNone(failure)
        evidence, settled = value
        self.assertFalse(settled)
        self.assertEqual("synthetic stop before any engine invocation", evidence["infrastructureFailure"])
        self.assertEqual(1, engine_calls)
        self.assertFalse(evidence["containerCreated"])
        self.assertEqual(0, evidence["modelResults"])
        self.assertTrue((output / "repository").is_dir())
        self.assertEqual(hydration.EVIDENCE_RESERVE_BYTES,
                         (output / ".hydration-evidence-reserve").stat().st_size)
        self.assertEqual(before, self.corpus_snapshot())

    def invoke(self, output: Path):
        arguments = argparse.Namespace(
            materialized=self.materialized, task=self.task, runtime=str(self.runtime),
            output=output, pull=False, timeout=1, engine_timeout=1, cpus="1", memory="256m", pids=32)
        value = None
        failure = None
        with (
            patch.object(hydration, "engine_identity",
                         side_effect=evaluator.EvaluationError("synthetic stop before any engine invocation")) as engine,
            patch.object(hydration, "require_host_storage", return_value=2 * 1024 * 1024 * 1024),
            patch.object(hydration, "run_process", side_effect=AssertionError("No OCI process allowed")) as runtime,
            patch.object(evaluator, "run_process", side_effect=AssertionError("No cleanup process allowed")) as cleanup,
        ):
            try:
                value = hydration.hydrate(arguments)
            except Exception as error:
                failure = error
        runtime.assert_not_called()
        cleanup.assert_not_called()
        return value, failure, engine.call_count

    def corpus_snapshot(self):
        return {str(path.relative_to(self.materialized)):
                ("directory" if path.is_dir() else hashlib.sha256(path.read_bytes()).hexdigest())
                for path in self.materialized.rglob("*")}


if __name__ == "__main__":
    unittest.main()
