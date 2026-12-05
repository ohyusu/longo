"""Original-Run call counts remain separate from assistant responses and physical retries."""

import copy
import json
import tempfile
import unittest
from pathlib import Path

import deepseek_pair as pair
import harnessbench
import deepseek_pair_test as pair_test


class ModelCallAccountingTest(unittest.TestCase):
    @staticmethod
    def events(*, reported=True, count=2, response=True, completed=True):
        values = [{"type": "run.started"}, {"type": "model.request"}]
        if response:
            values.append({"type": "model.response", "inputTokens": 5, "outputTokens": 2,
                           "inputTokensReported": True, "outputTokensReported": True})
        values.append({"type": "usage", "inputTokens": 22 if response else 0,
                       "cachedInputTokens": 0, "outputTokens": 5 if response else 0,
                       "reasoningTokens": 0, "cost": "0.05" if response else "0",
                       "inputTokensReported": True, "cachedInputTokensReported": True,
                       "outputTokensReported": True, "reasoningTokensReported": True,
                       "costReported": True})
        terminal = {"type": "run.completed" if completed else "run.failed", "usageComplete": True}
        if reported is not None:
            terminal["logicalModelCallsReported"] = reported
            if reported:
                terminal["logicalModelCalls"] = count
        values.append(terminal)
        return [{"schemaVersion": 1, "sequence": index, "timestamp": "2026-10-30T00:00:00Z",
                 "runId": "test-run", **value} for index, value in enumerate(values, start=1)]

    @staticmethod
    def result(events, succeeded=True):
        return {"verifiedTaskSuccess": succeeded, "productCompleted": succeeded,
                "behaviorResolved": succeeded, "agentDurationMs": 10, "durationMs": 12,
                "metrics": harnessbench.trajectory_metrics(events),
                "change": {"paths": [], "lineChanges": {"added": 0, "deleted": 0}},
                "candidate": {"paths": []}}

    def test_original_count_includes_summary_without_adding_response_usage_twice(self):
        metrics = harnessbench.trajectory_metrics(self.events())
        self.assertEqual(2, metrics["modelCalls"])
        self.assertTrue(metrics.get("modelCallsReported"))
        self.assertEqual(22, metrics["usage"]["inputTokens"])
        self.assertEqual(5, metrics["usage"]["outputTokens"])
        self.assertEqual("0.05", metrics["usage"]["cost"])

    def test_refused_entry_does_not_become_a_started_call_from_turn_preparation(self):
        metrics = harnessbench.trajectory_metrics(self.events(count=0, response=False, completed=False))
        self.assertEqual(0, metrics["modelCalls"])
        self.assertTrue(metrics.get("modelCallsReported"))

    def test_missing_original_count_remains_an_explicitly_unreported_floor(self):
        metrics = harnessbench.trajectory_metrics(self.events(reported=False))
        self.assertEqual(1, metrics["modelCalls"])
        self.assertIs(False, metrics.get("modelCallsReported"))
        self.assertEqual("0.05", metrics["usage"]["cost"])
        self.assertTrue(metrics["usage"]["costReported"])

    def test_other_adapters_retain_their_explicit_request_observations(self):
        metrics = harnessbench.trajectory_metrics(self.events(reported=None))
        self.assertEqual(1, metrics["modelCalls"])
        self.assertTrue(metrics.get("modelCallsReported"))

    def test_malformed_terminal_counts_are_rejected_by_trajectory_validation(self):
        bad = [
            {"logicalModelCalls": 2},
            {"logicalModelCallsReported": True, "logicalModelCalls": True},
            {"logicalModelCallsReported": True, "logicalModelCalls": -1},
            {"logicalModelCallsReported": True, "logicalModelCalls": "2"},
            {"logicalModelCallsReported": True, "logicalModelCalls": 9_007_199_254_740_992},
            {"logicalModelCallsReported": False, "logicalModelCalls": 0},
        ]
        for fields in bad:
            with self.subTest(fields=fields):
                events = self.events(reported=None)
                events[-1].update(fields)
                with tempfile.TemporaryDirectory() as directory:
                    path = Path(directory) / "trajectory.jsonl"
                    path.write_text("".join(json.dumps(value) + "\n" for value in events))
                    summary, _ = harnessbench.validate_trajectory(path, "test-run", 1_000_000)
                self.assertFalse(summary["valid"])
                self.assertIn("logicalModelCalls", summary["reason"])

    def test_generic_and_polybench_aggregation_do_not_promote_an_unreported_floor(self):
        result = self.result(self.events(reported=False))
        for aggregate in (harnessbench.aggregate([result]), pair.aggregate_polybench([result])):
            self.assertEqual(1, aggregate["verifiedSuccesses"])
            self.assertEqual("0.05", aggregate["cost"])
            self.assertIsNone(aggregate["efficiency"]["modelCallsPerSolved"])
            self.assertEqual(0, aggregate["modelCallsReportedRuns"])
            self.assertEqual("0.05", aggregate["efficiency"]["costPerSolved"])

    def test_missing_call_efficiency_cannot_pass_formal_ablation_admission(self):
        evidence = pair_test.DeepSeekPairTest.ablation_result("development", [f"task-{i}" for i in range(5)])
        for arm, label in (("baseline", "capacity-v1"), ("candidate", "budget-aware-v1")):
            experiment = {"id": "context-call-evidence", "variable": "context-projection", "arm": label}
            evidence["plan"]["arms"][arm]["experiment"] = experiment
            for item in evidence["comparison"]["pairs"]:
                item[f"{arm}Harness"]["experiment"] = experiment
        evidence["planSha256"] = pair.sha256_evidence(evidence["plan"])
        evidence["comparisonSha256"] = pair.sha256_evidence(evidence["comparison"])
        qualified = pair.product_ablation_quality(evidence, "development")
        self.assertTrue(qualified["observedQualityPassed"])
        self.assertFalse(qualified["passed"])
        unknown = copy.deepcopy(evidence)
        unknown["comparison"]["candidate"]["efficiency"]["modelCallsPerSolved"] = None
        unknown["comparisonSha256"] = pair.sha256_evidence(unknown["comparison"])
        quality = pair.product_ablation_quality(unknown, "development")
        self.assertFalse(quality["modelCallsPerSolvedNonRegression"])
        self.assertFalse(quality["observedQualityPassed"])

    def test_failed_and_unknown_tasks_keep_their_calls_and_cost_in_the_numerator(self):
        success = self.result(self.events(count=2))
        failed_events = self.events(count=3, completed=False)
        failed_events.insert(-1, {"type": "operation.unknown", "sequence": 5})
        failed = self.result(failed_events, succeeded=False)
        for aggregate in (harnessbench.aggregate([success, failed]), pair.aggregate_polybench([success, failed])):
            self.assertEqual(1, aggregate["verifiedSuccesses"])
            self.assertEqual(5, aggregate["modelCalls"])
            self.assertEqual(2, aggregate["modelCallsReportedRuns"])
            self.assertEqual("5", aggregate["efficiency"]["modelCallsPerSolved"])
            self.assertEqual("0.1", aggregate["efficiency"]["costPerSolved"])
            self.assertEqual(1, aggregate["unknownOperations"])

    def test_zero_solve_baseline_cannot_hide_missing_call_evidence_as_an_undefined_ratio(self):
        evidence = pair_test.DeepSeekPairTest.result("development", ["task-one", "task-two"])
        baseline = evidence["comparison"]["baseline"]
        baseline["verifiedSuccessRate"] = 0
        baseline["modelCallsReportedRuns"] = 2
        for name in ("inputTokensPerSolved", "totalTokensPerSolved", "toolCallsPerSolved",
                     "modelCallsPerSolved", "wallClockMsPerSolved"):
            baseline["efficiency"][name] = None
        for item in evidence["comparison"]["pairs"]:
            item["baselineSuccess"] = False
        evidence["comparisonSha256"] = pair.sha256_evidence(evidence["comparison"])
        self.assertTrue(pair.pair_quality(evidence, "development")["modelCallsPerSolvedNonRegression"])
        baseline["modelCallsReportedRuns"] = 0
        evidence["comparisonSha256"] = pair.sha256_evidence(evidence["comparison"])
        quality = pair.pair_quality(evidence, "development")
        self.assertFalse(quality["modelCallsPerSolvedNonRegression"])
        self.assertFalse(quality["modelCallsReportedForBothArms"])
        self.assertFalse(quality["observedQualityPassed"])


if __name__ == "__main__":
    unittest.main()
