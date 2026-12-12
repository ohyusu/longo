import argparse
import contextlib
import copy
import io
import json
from pathlib import Path
import tempfile
import unittest

import harnessbench


class ResultAdmissionTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)

    def write_result(self, value, arm="candidate", task="fixture"):
        value = copy.deepcopy(value)
        comparison = {
            "schemaVersion": 1,
            "corpusId": "offline-result-contract",
            "taskId": task,
            "taskContractSha256": contract_digest(),
            "fixtureTreeSha256": "b" * 64,
            "promptSha256": "c" * 64,
            "modelId": "no-model-self-test",
            "providerFingerprint": "offline-self-test",
            "toolchainFingerprint": "python-self-test",
            "seed": 0,
            "executionProfile": "host-selftest",
            "networkPolicy": "none",
        }
        value.update({
            "schemaVersion": 1,
            "comparisonInput": comparison,
            "comparisonFingerprint": harnessbench.sha256_bytes(
                harnessbench.canonical_json(comparison)),
            "corpus": {"taskId": task},
            "harness": {"id": "offline-fixture", "revision": "v1", "variant": arm},
        })
        path = self.root / arm / task / "result.json"
        path.parent.mkdir(parents=True, exist_ok=True)
        retain_evidence(path, value)
        path.write_bytes(harnessbench.canonical_json(value) + b"\n")
        return path

    def test_retained_success_is_reconstructed_with_trajectory_and_plan(self):
        for field in ("adapter", "commands", "argv", "cwd", "guard", "checkpoint", "policy", "unknown", "manual", "legacy"):
            with self.subTest(field=field):
                value = result(True)
                if field == "adapter":
                    value["adapter"]["timedOut"] = True
                elif field == "commands":
                    value["verification"]["commands"].clear()
                elif field in ("argv", "cwd"):
                    value["verification"]["commands"][0][field] = ["other"] if field == "argv" else "other"
                elif field == "guard":
                    value["inputGuard"] = {"passed": False}
                elif field == "checkpoint":
                    value["inputGuard"] = {"passed": True, "checkpoints": [{"status": "FAIL"}]}
                elif field == "policy":
                    value["change"]["paths"] = ["unexpected.txt"]
                elif field == "unknown":
                    value["metrics"]["unknownOperations"] = 1
                elif field == "manual":
                    value["metrics"]["manualInterventions"] = 1
                elif field == "legacy":
                    del value["verification"]
                path = self.write_result(value)
                aggregate = harnessbench.aggregate(list(harnessbench.collect_results(path.parent).values()))
                self.assertEqual(0, aggregate["verifiedSuccesses"])
                self.assertEqual(1, aggregate["successEvidenceUnverified"])

    def test_tool_unknown_is_counted_once_only_when_linked(self):
        events = [{"type": "tool.finished", "outcome": "UNKNOWN", "toolCallId": "call"}]
        self.assertEqual(1, harnessbench.unknown_operations(events))
        events.append({"type": "operation.unknown", "toolCallId": "call"})
        self.assertEqual(1, harnessbench.unknown_operations(events))
        events.append({"type": "operation.unknown"})
        self.assertEqual(2, harnessbench.unknown_operations(events))

    def test_collection_rejects_string_false_with_source_and_field(self):
        value = result(False)
        value["verifiedTaskSuccess"] = "false"
        path = self.write_result(value)
        with self.assertRaises(harnessbench.BenchError) as raised:
            harnessbench.collect_results(path.parent)
        self.assertIn(str(path), str(raised.exception))
        self.assertIn("verifiedTaskSuccess", str(raised.exception))

    def test_direct_aggregation_cannot_promote_truthy_nonboolean_success(self):
        value = result(False)
        value["verifiedTaskSuccess"] = "false"
        with self.assertRaisesRegex(harnessbench.BenchError, "verifiedTaskSuccess"):
            harnessbench.aggregate([value])

    def test_completed_status_must_be_boolean_and_consistent(self):
        for completed in ("false", 0, False):
            with self.subTest(productCompleted=completed):
                value = result(True)
                value["productCompleted"] = completed
                path = self.write_result(value)
                with self.assertRaisesRegex(harnessbench.BenchError, "productCompleted"):
                    harnessbench.collect_results(path.parent)

    def test_negative_unknown_count_cannot_cancel_another_runs_unknown(self):
        unresolved = result(False)
        unresolved["metrics"]["unknownOperations"] = 1
        invalid = result(False)
        invalid["metrics"]["unknownOperations"] = -1
        self.write_result(unresolved, task="unresolved")
        self.write_result(invalid, task="negative")
        with self.assertRaisesRegex(harnessbench.BenchError, "unknownOperations"):
            harnessbench.collect_results(self.root)

    def test_usage_booleans_are_not_token_counts_or_reported_flags(self):
        for field, invalid in (("inputTokens", True), ("costReported", "false")):
            with self.subTest(field=field):
                value = result(False)
                value["metrics"]["usage"][field] = invalid
                path = self.write_result(value)
                with self.assertRaisesRegex(harnessbench.BenchError, field):
                    harnessbench.collect_results(path.parent)

    def test_nonfinite_or_negative_trial_time_is_not_aggregate_evidence(self):
        for invalid in (-1, float("nan"), float("inf"), True):
            with self.subTest(duration=invalid):
                value = result(False)
                value["agentDurationMs"] = invalid
                path = self.write_result(value)
                with self.assertRaisesRegex(harnessbench.BenchError, "agentDurationMs"):
                    harnessbench.collect_results(path.parent)

    def test_result_cost_rejects_values_beyond_the_aggregate_decimal_bound(self):
        value = result(False, cost="1" + "0" * 2049)
        path = self.write_result(value)
        with self.assertRaisesRegex(harnessbench.BenchError, "cost"):
            harnessbench.collect_results(path.parent)

    def test_result_admits_costs_aggregated_from_legal_trajectory_events(self):
        for costs, expected in (
            (("9" * 1024, "1"), "1" + "0" * 1024),
            (("9" * 1024, "0." + "0" * 1021 + "1"),
             "9" * 1024 + "." + "0" * 1021 + "1"),
        ):
            with self.subTest(cost_lengths=tuple(map(len, costs))):
                events = [{"type": "run.started"}]
                for cost in costs:
                    events.append({"type": "usage", **result(True, cost=cost)["metrics"]["usage"]})
                events.append({"type": "run.completed", "usageComplete": True})
                data = b"".join(harnessbench.canonical_json({
                    "schemaVersion": 1, "sequence": index, "runId": "aggregate-cost",
                    "timestamp": "2026-10-28T00:00:00Z", **event,
                }) + b"\n" for index, event in enumerate(events, start=1))
                validation, observed = harnessbench.validate_trajectory(
                    Path("unused.jsonl"), "aggregate-cost", harnessbench.TRAJECTORY_LIMIT,
                    data=data,
                )
                self.assertTrue(validation["valid"], validation)
                value = result(True)
                value["metrics"] = harnessbench.trajectory_metrics(observed)
                self.assertEqual(expected, value["metrics"]["usage"]["cost"])
                path = self.write_result(value)
                accepted = list(harnessbench.collect_results(path.parent).values())
                self.assertEqual(expected, harnessbench.aggregate(accepted)["cost"])

    def test_failed_incomplete_trial_remains_in_efficiency_numerator(self):
        failed = result(False, cost="0")
        failed["metrics"]["usage"]["costReported"] = False
        failed["metrics"]["usage"]["cachedInputTokensReported"] = False
        failed["metrics"]["usage"]["complete"] = False
        self.write_result(failed, task="failed")
        self.write_result(result(True, cost="0.25"), task="solved")
        aggregate = harnessbench.aggregate(
            list(harnessbench.collect_results(self.root).values()))
        self.assertEqual(1, aggregate["verifiedSuccesses"])
        self.assertEqual("20", aggregate["efficiency"]["inputTokensPerSolved"])
        self.assertEqual("200", aggregate["efficiency"]["wallClockMsPerSolved"])
        self.assertIsNone(aggregate["efficiency"]["costPerSolved"])

    def test_comparison_preserves_full_decimal_cost_difference(self):
        exact = "0.123456789012345678901234567890123456"
        self.assert_cost_difference("0", exact, exact)

    def test_comparison_preserves_negative_and_zero_cost_difference(self):
        exact = "0.123456789012345678901234567890123456"
        for candidate, expected in (("0", "-" + exact), (exact, "0")):
            with self.subTest(candidate=candidate):
                self.assert_cost_difference(exact, candidate, expected)

    def test_comparison_preserves_legal_long_integer_cost_difference(self):
        exact = "9" * 300 + ".123456"
        self.assert_cost_difference("0", exact, exact)

    def assert_cost_difference(self, baseline_cost, candidate_cost, expected):
        self.write_result(result(True, cost=baseline_cost), arm="baseline")
        self.write_result(result(True, cost=candidate_cost), arm="candidate")
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            exit_code = harnessbench.compare_results(argparse.Namespace(
                baseline=str(self.root / "baseline"),
                candidate=str(self.root / "candidate"),
                output=None,
            ))
        self.assertEqual(0, exit_code)
        comparison = json.loads(output.getvalue())
        self.assertEqual(expected, comparison["candidateMinusBaseline"]["cost"])
        self.assertEqual(1, comparison["pairedRuns"])


def retain_evidence(path, value):
    if value["verifiedTaskSuccess"] is not True:
        return
    value["runId"] = "fixture"
    trajectory = path.parent / "trajectory.jsonl"
    trajectory.write_bytes(b"".join(harnessbench.canonical_json({
        "schemaVersion": 1, "sequence": index, "runId": "fixture",
        "timestamp": "2026-10-28T00:00:00Z", **event,
    }) + b"\n" for index, event in enumerate([
        {"type": "run.started"}, {"type": "run.completed", "usageComplete": False}
    ], start=1)))
    value["trajectory"], _ = harnessbench.validate_trajectory(trajectory, "fixture", harnessbench.TRAJECTORY_LIMIT)
def contract_digest():
    return harnessbench.sha256_bytes(harnessbench.canonical_json(result(True)["verification"]["task"]))


def result(success, *, cost="0.1"):
    task = {"verification": {"commands": [{"argv": ["check"]}], "requiredChangedPaths": [],
                             "allowedChangedGlobs": [], "forbiddenChangedGlobs": []}}
    process = {"startError": None, "exitCode": 0, "timedOut": False}
    command = dict(process, argv=["check"], cwd="workspace")
    command["invocationSha256"] = harnessbench.invocation_digest(
        task["verification"]["commands"][0], command["argv"], command["cwd"])
    return {
        **({"verification": {"task": task, "commands": [command], "passed": True},
            "adapter": process} if success else {}),
        "verifiedTaskSuccess": success,
        "productCompleted": success,
        "agentDurationMs": 100,
        "agentDurationSource": "adapter-process-fallback",
        "durationMs": 120,
        "metrics": {
            "modelCalls": 1,
            "toolCalls": 1,
            "toolCallsByName": {"synthetic_tool": 1},
            "failedToolCalls": 0,
            "unknownOperations": 0,
            "manualInterventions": 0,
            "usage": {
                "inputTokens": 10,
                "cachedInputTokens": 0,
                "outputTokens": 2,
                "reasoningTokens": 0,
                "cost": cost,
                "complete": True,
                "inputTokensReported": True,
                "cachedInputTokensReported": True,
                "outputTokensReported": True,
                "reasoningTokensReported": True,
                "costReported": True,
            },
        },
        "change": {
            "paths": [],
            "pathPolicy": harnessbench.evaluate_path_policy([], task["verification"]),
            "lineChanges": {"added": 0, "deleted": 0},
        },
    }


if __name__ == "__main__":
    unittest.main()
