"""CLI regressions: evaluator outputs must not mutate the materialized corpus.

The corpus, output directories and report writers are real temporary filesystem
objects.  Only the first OCI identity call is replaced with an offline failure;
no engine, adapter, model or network operation is executed or qualified here.
"""
from __future__ import annotations

from contextlib import ExitStack, contextmanager, redirect_stderr, redirect_stdout
import hashlib
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import types
import unittest
from unittest.mock import patch

import polybench_evaluator as fixture_constants

ROOT = Path(__file__).resolve().parent
OWNERS = ("polybench_evaluator", "polybench_workspace", "polybench_trial")
SOURCE_OVERRIDES: dict[str, str] = {}
OBSERVATIONS: list[dict] = []
TASK = "example__project-1"


def digest(value: bytes) -> str:
    return hashlib.sha256(value).hexdigest()


def tree_identity(root: Path) -> dict:
    entries = []
    for path in sorted(root.rglob("*")):
        relative = path.relative_to(root).as_posix()
        if path.is_symlink():
            entries.append([relative, "link", os.readlink(path)])
        elif path.is_dir():
            entries.append([relative, "directory"])
        else:
            entries.append([relative, "file", digest(path.read_bytes())])
    return {"sha256": digest(json.dumps(entries, separators=(",", ":")).encode()),
            "entries": entries}


@contextmanager
def owner_modules():
    """Load real entrypoint source; paired evidence may supply an exact inverse."""
    loaded = {}
    with ExitStack() as stack:
        for name in OWNERS:
            path = ROOT / (name + ".py")
            module = types.ModuleType(name)
            module.__file__ = str(path)
            stack.enter_context(patch.dict(sys.modules, {name: module}))
            source = SOURCE_OVERRIDES.get(name, path.read_text(encoding="utf-8"))
            exec(compile(source, str(path), "exec"), module.__dict__)
            loaded[name] = module
        yield loaded


def fixture(root: Path, endpoint: str, location: str) -> tuple[Path, Path, list[str], dict]:
    corpus = root / "materialized"
    verifier = corpus / "verifier"
    prompts = corpus / "prompts"
    verifier.mkdir(parents=True)
    prompts.mkdir()
    metadata = {
        "schemaVersion": 1, "corpusId": "synthetic-output-corpus-boundary",
        "purpose": "development",
        "source": {
            "dataset": fixture_constants.UPSTREAM_DATASET,
            "url": fixture_constants.UPSTREAM_DATASET_URL,
            "sha256": "0" * 64, "bytes": 1, "license": "synthetic fixture",
        },
        "evaluator": {
            "repository": fixture_constants.UPSTREAM_EVALUATOR,
            "revision": fixture_constants.UPSTREAM_EVALUATOR_REVISION,
            "registryPrefix": fixture_constants.UPSTREAM_REGISTRY_PREFIX,
            "imageTag": "v1.1", "architecture": "linux/amd64",
        },
        "selection": {
            "taskCount": 1, "repositoryCount": 1, "categories": {"Bug Fix": 1},
            "selectedRecordsSha256": "3" * 64,
        },
        "contamination": {
            "origin": "synthetic", "trainingRisk": "none", "benchmarkEligible": False,
            "notes": "Output admission fixture; no real task or execution evidence.",
        },
        "goldPatchIncluded": False,
    }
    contract = {
        "id": TASK, "repository": "example/project", "baseCommit": "1" * 40,
        "pullNumber": 1, "createdAt": "2026-11-19T00:00:00Z", "category": "Bug Fix",
        "testPatch": "diff --git a/Test.java b/Test.java\n--- a/Test.java\n+++ b/Test.java\n",
        "dockerfile": "FROM scratch", "testCommand": "mvn test",
        "failToPass": ["fixture.Case.changed"], "passToPass": ["fixture.Case.stable"],
        "image": fixture_constants.UPSTREAM_REGISTRY_PREFIX + TASK + "@sha256:" + "2" * 64,
    }
    for path, value in ((corpus / "metadata.json", metadata),
                        (verifier / (TASK + ".json"), contract)):
        path.write_text(json.dumps(value, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    (prompts / (TASK + ".md")).write_text("Synthetic output boundary.\n", encoding="utf-8")
    runtime = root / "podman"
    runtime.write_bytes(b"offline runtime identity; must never execute\n")
    runtime.chmod(0o700)
    candidate = root / "candidate.patch"
    candidate.write_bytes(b"diff --git a/a b/a\n--- a/a\n+++ b/a\n")
    outside = root / "runs"
    outside.mkdir()
    if location == "inside":
        parent = verifier
    elif location == "inside-alias":
        parent = root / "alias"
        parent.symlink_to("materialized/verifier", target_is_directory=True)
    elif location == "outside-alias":
        parent = root / "alias"
        parent.symlink_to("runs", target_is_directory=True)
    else:
        parent = outside
    output = parent / "result"
    if location == "existing":
        output.write_bytes(b"preexisting-output-must-remain\n")
    argv = [str(ROOT / ("polybench_" + endpoint + ".py")),
            "--materialized", str(corpus), "--task", TASK,
            "--runtime", str(runtime), "--output", str(output)]
    if endpoint == "evaluator":
        argv += ["--patch", str(candidate)]
    elif endpoint == "trial":
        argv += ["--adapter-argv", '["/synthetic/never-executed-adapter"]',
                 "--harness", "offline", "--harness-revision", "synthetic-v1",
                 "--variant", "boundary", "--model", "no-model", "--provider-fingerprint", "none"]
    return corpus, output, argv, tree_identity(root)


class CorpusOutputBoundaryTest(unittest.TestCase):
    def check_location(self, endpoint: str, location: str) -> None:
        with tempfile.TemporaryDirectory(prefix="polybench-corpus-output-") as directory:
            root = Path(directory)
            corpus, output, argv, input_identity = fixture(root, endpoint, location)
            corpus_before = tree_identity(corpus)
            calls = []
            stderr, stdout = io.StringIO(), io.StringIO()
            with owner_modules() as modules:
                def offline_identity(*_args, **_kwargs):
                    calls.append("engine_identity")
                    raise modules["polybench_evaluator"].EvaluationError(
                        "offline boundary observation: no OCI dispatched")
                with patch.object(modules["polybench_evaluator"], "engine_identity", offline_identity), \
                        patch.object(modules["polybench_workspace"], "engine_identity", offline_identity), \
                        patch("subprocess.Popen", side_effect=AssertionError("external process prohibited")), \
                        patch.object(sys, "argv", argv), redirect_stderr(stderr), redirect_stdout(stdout):
                    code = modules["polybench_" + endpoint].main()
            corpus_after = tree_identity(corpus)
            observation = {
                "case": endpoint + ":" + location, "fixtureSha256": input_identity["sha256"],
                "exitCode": code, "boundaryCalls": calls, "externalProcessesExecuted": 0,
                "corpusBefore": corpus_before, "corpusAfter": corpus_after,
                "outputExists": output.exists(), "stderr": stderr.getvalue(),
            }
            OBSERVATIONS.append(observation)
            self.assertEqual(2, code)
            if location in {"inside", "inside-alias"}:
                self.assertEqual([], calls, observation)
                self.assertEqual(corpus_before, corpus_after, observation)
                self.assertFalse(output.exists(), observation)
                self.assertIn("--output must remain outside the materialized corpus", stderr.getvalue())
            elif location == "existing":
                self.assertEqual([], calls, observation)
                self.assertEqual(corpus_before, corpus_after, observation)
                self.assertEqual(b"preexisting-output-must-remain\n", output.read_bytes())
                self.assertIn("already exists", stderr.getvalue())
            else:
                self.assertEqual(["engine_identity"], calls, observation)
                self.assertEqual(corpus_before, corpus_after, observation)
                self.assertTrue(output.exists(), observation)
                report = output if endpoint == "evaluator" else output / (
                    "trial.json" if endpoint == "trial" else "preparation.json")
                self.assertFalse(json.loads(report.read_text())["settled"])
                self.assertEqual("", stderr.getvalue())


def case(endpoint: str, location: str):
    def run(self):
        self.check_location(endpoint, location)
    return run


for _endpoint in ("evaluator", "workspace", "trial"):
    for _location in ("inside", "inside-alias", "outside", "outside-alias", "existing"):
        setattr(CorpusOutputBoundaryTest, "test_" + _endpoint + "_" + _location.replace("-", "_"),
                case(_endpoint, _location))


if __name__ == "__main__":
    unittest.main()
