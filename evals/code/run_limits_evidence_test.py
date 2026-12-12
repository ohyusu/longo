"""Zero-provider tests for retained invocation facts and qualification boundaries."""
import copy
import json
import tempfile
import unittest
from pathlib import Path

import deepseek_pair as pair
from evaluation_fixtures import write_temporal_evidence
from harnessbench import BenchError, run_limits_evidence, trajectory_metrics, validate_trajectory, validate_run_limits

LIMITS = {
    "maxProviderTurns": "3", "maxToolCalls": "7", "maxInputTokens": "9223372036854775807",
    "maxOutputTokens": "12345", "maxOutputCharacters": "999999", "maxDuration": "PT1M31S",
    "maxCost": "1.2300", "maxInputMessages": "333", "maxInputCharacters": "8765432",
    "usageEvidencePolicy": "BEST_EFFORT",
}
ARM = {"adapterExecutableSha256": "a" * 64, "adapterInputsSha256": "b" * 64}


def events():
    values = [
        {"type": "run.started"},
        {"type": "run.limits", "runtimeSequence": 1, "runtimeRunId": "run_original", "runLimits": LIMITS},
        {"type": "model.request"},
        {"type": "model.response", "inputTokens": 10, "outputTokens": 2,
         "inputTokensReported": True, "outputTokensReported": True},
        {"type": "usage", "inputTokens": 10, "outputTokens": 2, "cachedInputTokens": 0,
         "reasoningTokens": 0, "cost": "0", "inputTokensReported": True,
         "outputTokensReported": True, "cachedInputTokensReported": False,
         "reasoningTokensReported": False, "costReported": False},
        {"type": "run.completed", "runtimeRunId": "run_original", "runLimits": LIMITS,
         "usageComplete": False},
    ]
    return [dict(schemaVersion=1, sequence=i, runId="bench_original", timestamp="2026-11-17T00:00:00Z",
                 elapsedMs=i, **copy.deepcopy(value)) for i, value in enumerate(values, 1)]


def write_fixture(path, values):
    path.write_text("".join(json.dumps(value) + "\n" for value in values))
    validation, parsed = validate_trajectory(path, "bench_original", 4 * 1024 * 1024)
    return validation, parsed


class RunLimitsEvidenceTest(unittest.TestCase):
    def fixture(self, path):
        validation, parsed = write_fixture(path, events())
        self.assertTrue(validation["valid"], validation)
        observed = run_limits_evidence(parsed)
        result = {"runId": "bench_original", "trajectory": validation,
                  "metrics": trajectory_metrics(parsed), "runLimitsReceipt": {
                      "scheme": "retained-run-limits-executor-binding-v1",
                      "trajectorySha256": validation["sha256"], **ARM, "observation": observed}}
        return result

    def test_original_long_and_decimal_facts_bind_retained_trajectory_and_executor(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "trajectory.jsonl"
            result = self.fixture(path)
            receipt = pair.retained_run_limits_receipt(path, result, ARM)
            self.assertEqual(LIMITS["maxInputTokens"], receipt["observation"]["limits"]["maxInputTokens"])
            self.assertFalse(result["metrics"]["usage"]["costReported"])
            comparison = pair.compare_run_limits(result, copy.deepcopy(result))
            self.assertTrue(comparison["limitsMatch"])
            self.assertFalse(comparison["budgetQualificationAllowed"])
            self.assertEqual("UNVERIFIED", pair.with_run_budget_admission({"passed": True})["budgetComparability"]["status"])

    def test_receipt_tamper_or_changed_executor_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "trajectory.jsonl"
            original = self.fixture(path)
            for mutation in ("limits", "digest", "executor", "missing"):
                with self.subTest(mutation=mutation):
                    result = copy.deepcopy(original)
                    arm = copy.deepcopy(ARM)
                    if mutation == "limits":
                        result["runLimitsReceipt"]["observation"]["limits"]["maxProviderTurns"] = "4"
                    elif mutation == "digest":
                        result["runLimitsReceipt"]["trajectorySha256"] = "c" * 64
                    elif mutation == "executor":
                        arm["adapterInputsSha256"] = "d" * 64
                    else:
                        del result["runLimitsReceipt"]
                    with self.assertRaisesRegex(pair.PairError, "receipt differs"):
                        pair.retained_run_limits_receipt(path, result, arm)

    def test_original_and_terminal_identity_and_closed_shape_are_checked(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "trajectory.jsonl"
            for mutation in ("identity", "limits", "unknown", "number", "policy", "duplicate", "late", "unbound"):
                with self.subTest(mutation=mutation):
                    values = events()
                    if mutation == "identity":
                        values[-1]["runtimeRunId"] = "run_other"
                    elif mutation == "limits":
                        values[-1]["runLimits"]["maxProviderTurns"] = "4"
                    elif mutation == "unknown":
                        values[1]["runLimits"]["defaulted"] = "true"
                    elif mutation == "number":
                        values[1]["runLimits"]["maxInputTokens"] = 9223372036854775807
                    elif mutation == "policy":
                        values[1]["runLimits"]["usageEvidencePolicy"] = []
                    elif mutation == "duplicate":
                        values.insert(2, copy.deepcopy(values[1]))
                    elif mutation == "late":
                        values[1], values[2] = values[2], values[1]
                    else:
                        values.pop(1)
                    for i, value in enumerate(values, 1):
                        value["sequence"] = i
                        value["elapsedMs"] = i
                    validation, _ = write_fixture(path, values)
                    self.assertFalse(validation["valid"], mutation)

    def test_missing_historical_facts_and_incomplete_adapter_failure_never_qualify(self):
        values = events()
        values.pop(1)
        values[-1].pop("runLimits")
        self.assertEqual("MISSING", run_limits_evidence(values)["status"])
        values = events()
        values[-1].pop("runLimits")
        values[-1]["type"] = "run.failed"
        values[-1]["reasonCode"] = "adapter.failed"
        self.assertEqual("INCOMPLETE", run_limits_evidence(values)["status"])
        self.assertIsNone(pair.compare_run_limits({}, {})["limitsMatch"])

    def test_different_applied_limits_are_rejected_without_relabeling_the_pair(self):
        with tempfile.TemporaryDirectory() as directory:
            baseline = self.fixture(Path(directory) / "trajectory.jsonl")
            candidate = copy.deepcopy(baseline)
            candidate["runLimitsReceipt"]["observation"]["limits"]["maxProviderTurns"] = "32"
            with self.assertRaisesRegex(pair.PairError, "applied Run limits differ"):
                pair.compare_run_limits(baseline, candidate)

    def test_only_canonical_legal_java_cost_and_duration_are_accepted(self):
        invalid = [
            ("maxCost", "9" * 56), ("maxCost", "1" + "0" * 55 + ".0"),
            ("maxCost", "9" * 38 + ".1"), ("maxDuration", "PT01H"),
            ("maxDuration", "PT1H60M"), ("maxDuration", "PT01S"),
            ("maxDuration", "PT0H1M"), ("maxDuration", "PT0.100S"),
            ("maxDuration", "PT167H59M60S"), ("maxDuration", "PT168H0.000000001S"),
        ]
        for key, value in invalid:
            with self.subTest(key=key, value=value), self.assertRaises(BenchError):
                validate_run_limits({**LIMITS, key: value})
        valid = [
            ("maxCost", "9" * 38 + "0" * 18), ("maxCost", "0.000000000000000001"),
            ("maxCost", "0.000000000000000000"), ("maxCost", "9" * 20 + "." + "9" * 18),
            ("maxDuration", "PT0.000000001S"), ("maxDuration", "PT168H"),
            ("maxDuration", "PT167H59M59.999999999S"), ("maxDuration", "PT1H1M0.1S"),
        ]
        for key, value in valid:
            with self.subTest(key=key, value=value):
                self.assertEqual(value, validate_run_limits({**LIMITS, key: value})[key])

    def test_exploration_cannot_repeat_a_declared_cohort_or_another_exploration(self):
        digest = "c" * 64
        evidence = {"cohort": {"trajectorySha256": digest},
                    "deliveryBudgetAblation": {"baseline": {"trajectorySha256": digest}}}
        with self.assertRaisesRegex(pair.PairError, "declared-cohort"):
            pair.temporal_exploration_records(evidence, "task")
        evidence.pop("cohort")
        evidence["deliveryBudgetAblation"]["candidate"] = {"trajectorySha256": digest}
        with self.assertRaisesRegex(pair.PairError, "unique trajectory"):
            pair.temporal_exploration_records(evidence, "task")

    def test_synthetic_cohort_does_not_hide_rejected_or_stopped_explorations(self):
        with tempfile.TemporaryDirectory() as directory:
            ledger = pair.temporal_held_out_ledger(write_temporal_evidence(Path(directory)))
        self.assertEqual(9, ledger["summary"]["declaredModelRuns"])
        self.assertEqual(9, ledger["summary"]["identifiedAttempts"])
        self.assertEqual(0, ledger["summary"]["realModelRuns"])
        self.assertEqual("UNVERIFIED", ledger["summary"]["executionProvenance"])
        self.assertFalse(ledger["admission"]["realDogfoodObserved"])
        self.assertEqual(2, ledger["summary"]["distinctPublicTemporalTasks"])
        self.assertEqual(3, ledger["summary"]["additionalExplorationRecords"])
        self.assertEqual(3, len({value["trajectorySha256"] for value in ledger["additionalExplorations"]}))
        self.assertIsNone(ledger["overallSuccessRate"])
        self.assertIsNone(ledger["summary"]["totalCost"])
        self.assertFalse(ledger["laterTaskEvidenceIncluded"])
        self.assertFalse(ledger["admission"]["defaultHarnessPromotionAllowed"])
        self.assertTrue(all(not value["eligibleForComparableSuccessRate"] and value["cost"] is None
                            for value in ledger["additionalExplorations"]))


if __name__ == "__main__":
    unittest.main()
