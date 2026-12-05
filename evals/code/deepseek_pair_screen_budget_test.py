from __future__ import annotations

import argparse
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import deepseek_pair as pair
import polybench_evaluator as evaluator
from provider_meter import MeterError, ProviderMeter


TASK = "example__project-1"
UPSTREAM = "http://127.0.0.1:9"


class ProductScreenBudgetTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        environment = patch.dict(os.environ, {"PATH": os.defpath}, clear=True)
        environment.start()
        self.addCleanup(environment.stop)
        materialized = self.root / "materialized"
        (materialized / "verifier").mkdir(parents=True)
        # Structural contract fixture only: no offline envelope, model execution,
        # credential, OCI image or paid-admission claim is produced by these tests.
        metadata = {
            "schemaVersion": 1, "corpusId": "screen-budget-fixture",
            "purpose": "development", "goldPatchIncluded": False,
            "source": {
                "dataset": evaluator.UPSTREAM_DATASET, "url": evaluator.UPSTREAM_DATASET_URL,
                "sha256": "1" * 64, "bytes": 1, "license": "test-fixture",
            },
            "evaluator": {
                "repository": evaluator.UPSTREAM_EVALUATOR,
                "revision": evaluator.UPSTREAM_EVALUATOR_REVISION,
                "registryPrefix": evaluator.UPSTREAM_REGISTRY_PREFIX,
                "imageTag": "v1.1", "architecture": "linux/amd64",
            },
            "selection": {
                "taskCount": 1, "repositoryCount": 1, "categories": {"fixture": 1},
                "selectedRecordsSha256": "2" * 64,
            },
            "contamination": {
                "origin": "synthetic", "trainingRisk": "test-only",
                "benchmarkEligible": False, "notes": "Pure plan/budget regression fixture",
            },
        }
        verifier = {
            "id": TASK, "repository": "example/project", "baseCommit": "3" * 40,
            "pullNumber": 1, "createdAt": "2026-11-18T00:00:00Z", "category": "fixture",
            "testPatch": "fixture-not-executed", "dockerfile": "FROM scratch",
            "testCommand": "fixture-not-executed", "failToPass": ["fixture.Test"],
            "passToPass": [],
            "image": evaluator.UPSTREAM_REGISTRY_PREFIX + TASK + "@sha256:" + "4" * 64,
        }
        (materialized / "metadata.json").write_text(json.dumps(metadata), encoding="utf-8")
        (materialized / "verifier" / (TASK + ".json")).write_text(
            json.dumps(verifier), encoding="utf-8",
        )

    def plan(self, *, paired=False, limited=True):
        parser = argparse.ArgumentParser()
        pair.add_polybench_arguments(parser, output=True, paired=paired)
        argv = [
            "--materialized", str(self.root / "materialized"), "--task", TASK,
            "--runtime", "/not-executed/docker", "--output", str(self.root / "output"),
            "--offline-evidence", str(self.root / "not-read-offline-envelope.json"),
            "--provider-fingerprint", "local-budget-fixture",
            "--toolchain-fingerprint", "pure-python-fixture",
            "--candidate-revision", "candidate-fixture-v1",
            "--provider-meter", "--provider-upstream-base-url", UPSTREAM,
        ]
        if paired:
            argv.extend(["--baseline-revision", "baseline-fixture-v1"])
        if limited:
            argv.extend(["--provider-max-requests-per-arm", "1",
                         "--provider-max-requests-total", "2"])
        arguments = parser.parse_args(argv)
        producer = pair.polybench_plan if paired else pair.polybench_screen_plan
        return arguments, producer(arguments)

    def test_single_screen_owns_only_its_candidate_budget(self):
        arguments, plan = self.plan()
        self.assertNotIn("armOrderByTask", plan["execution"])
        self.assertEqual({"candidate"}, set(plan["arms"]))
        with pair.provider_budget_run(arguments, plan, self.root) as budget:
            budget.bind(TASK, "candidate", UPSTREAM)
            token = budget.reserve(TASK, "candidate")
            budget.finish(token, True)
            with self.assertRaisesRegex(MeterError, "quota"):
                budget.reserve(TASK, "candidate")
            budget.close_arm(TASK, "candidate")
        retained = pair.load_json(self.root / "provider-budget.json")
        self.assertEqual([(TASK, "candidate")],
                         [(row["taskId"], row["arm"]) for row in retained["arms"]])
        self.assertEqual(1, retained["retainedRequests"])
        self.assertEqual(1, retained["observedFinalUsage"])
        self.assertEqual(0, retained["refunds"])
        self.assertFalse(retained["feeBoundTrusted"])

    def test_failed_screen_retains_original_owner_and_unknown_reservation(self):
        arguments, plan = self.plan()
        owner = None
        with self.assertRaisesRegex(RuntimeError, "diagnostic failure"):
            with pair.provider_budget_run(arguments, plan, self.root) as budget:
                owner = budget.snapshot()["ownerId"]
                # The real meter lifetime closes its local listener and original
                # arm. No request is sent to that listener or to any upstream.
                with ProviderMeter(UPSTREAM, budget=budget, task=TASK, arm="candidate").serving():
                    budget.reserve(TASK, "candidate")
                    raise RuntimeError("diagnostic failure")
        retained = pair.load_json(self.root / "provider-budget.json")
        self.assertEqual(owner, retained["ownerId"])
        self.assertEqual(1, retained["retainedRequests"])
        self.assertEqual(1, retained["unknown"])
        self.assertEqual(0, retained["inFlight"])
        self.assertTrue(retained["arms"][0]["closed"])
        self.assertEqual(0, retained["refunds"])

    def test_paired_plan_keeps_both_original_arm_limits(self):
        arguments, plan = self.plan(paired=True)
        self.assertEqual({"baseline", "candidate"}, set(plan["arms"]))
        with pair.provider_budget_run(arguments, plan, self.root) as budget:
            for arm in plan["execution"]["armOrderByTask"][TASK]:
                budget.bind(TASK, arm, UPSTREAM)
                token = budget.reserve(TASK, arm)
                budget.finish(token, True)
                with self.assertRaisesRegex(MeterError, "quota"):
                    budget.reserve(TASK, arm)
                budget.close_arm(TASK, arm)
        retained = pair.load_json(self.root / "provider-budget.json")
        self.assertEqual({"baseline", "candidate"}, {row["arm"] for row in retained["arms"]})
        self.assertEqual([1, 1], [row["admitted"] for row in retained["arms"]])
        self.assertEqual(2, retained["retainedRequests"])

    def test_screen_without_limits_does_not_create_budget_evidence(self):
        arguments, plan = self.plan(limited=False)
        with pair.provider_budget_run(arguments, plan, self.root) as budget:
            self.assertIsNone(budget)
        self.assertFalse((self.root / "provider-budget.json").exists())


if __name__ == "__main__":
    unittest.main()
