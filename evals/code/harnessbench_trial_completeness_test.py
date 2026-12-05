import argparse
import contextlib
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest

import harnessbench


class TrialCompletenessTest(unittest.TestCase):
    def test_failed_logical_request_counts_without_discarding_known_terminal_usage(self):
        events = trajectory_events("known-failed-call", terminal="run.failed")
        validation, observed = self.validate(events)
        self.assertTrue(validation["valid"], validation)
        metrics = harnessbench.trajectory_metrics(observed)
        self.assertEqual(2, metrics["modelCalls"])
        # A failed call can have an explicit receipt even without a response event.
        # The generic metric must not override an authoritative usage declaration
        # merely because logical request and response counts differ.
        self.assertEqual(11, metrics["usage"]["inputTokens"])
        self.assertTrue(metrics["usage"]["inputTokensReported"])
        self.assertTrue(metrics["usage"]["outputTokensReported"])
        self.assertTrue(metrics["usage"]["complete"])
        self.assertTrue(metrics["contentFreeTiming"]["clockComplete"])

    def test_legacy_response_only_usage_keeps_dimension_specific_completeness(self):
        events = [event for event in trajectory_events("legacy") if event["type"] != "model.request"]
        for index, event in enumerate(events, start=1):
            event["sequence"] = index
        usage = next(event for event in events if event["type"] == "usage")
        usage["costReported"] = False
        usage["cost"] = "0"
        events[-1]["usageComplete"] = False
        validation, observed = self.validate(events)
        self.assertTrue(validation["valid"], validation)
        metrics = harnessbench.trajectory_metrics(observed)
        self.assertEqual(1, metrics["modelCalls"])
        self.assertTrue(metrics["usage"]["inputTokensReported"])
        self.assertTrue(metrics["usage"]["outputTokensReported"])
        self.assertFalse(metrics["usage"]["costReported"])
        self.assertFalse(metrics["usage"]["complete"])

    def test_runner_keeps_invalid_trial_subtotals_without_claiming_complete_usage(self):
        for mode in ("missing-terminal", "corrupt-after-terminal"):
            with self.subTest(mode=mode):
                result = self.run_fixture(mode)
                self.assertFalse(result["trajectory"]["valid"])
                self.assertFalse(result["verifiedTaskSuccess"])
                usage = result["metrics"]["usage"]
                self.assertEqual(11, usage["inputTokens"])
                self.assertEqual(7, usage["outputTokens"])
                self.assertEqual("0.5", usage["cost"])
                self.assertFalse(usage["inputTokensReported"])
                self.assertFalse(usage["outputTokensReported"])
                self.assertFalse(usage["costReported"])
                self.assertFalse(usage["complete"])

    def test_runner_never_labels_an_invalid_prefix_as_runtime_terminal_time(self):
        for mode in ("missing-terminal", "corrupt-after-terminal"):
            with self.subTest(mode=mode):
                result = self.run_fixture(mode)
                timing = result["metrics"]["contentFreeTiming"]
                self.assertFalse(timing["clockComplete"])
                self.assertIsNone(timing["runtimeTerminalMs"])
                self.assertEqual("adapter-process-fallback", result["agentDurationSource"])
                self.assertEqual(result["adapter"]["durationMs"], result["agentDurationMs"])

    def validate(self, events):
        data = b"".join(harnessbench.canonical_json(event) + b"\n" for event in events)
        return harnessbench.validate_trajectory(
            Path("unused.jsonl"), events[0]["runId"], harnessbench.TRAJECTORY_LIMIT, data=data)

    def run_fixture(self, mode):
        with tempfile.TemporaryDirectory(prefix="harnessbench-incomplete-trial-") as directory:
            root = Path(directory)
            fixture = root / "fixture"
            fixture.mkdir()
            (fixture / "anchor.txt").write_text("unchanged offline fixture\n")
            (root / "prompt.md").write_text("Inspect the offline fixture.\n")
            tree_digest, _, _ = harnessbench.tree_snapshot(fixture)
            task = {
                "id": "incomplete-fixture", "taskType": "infrastructure", "language": "text",
                "buildSystem": "none", "promptFile": "prompt.md",
                "repository": {"fixture": "fixture", "revision": "fixture-v1", "treeSha256": tree_digest},
                "budgets": {"wallClockSeconds": 10, "maxCapturedOutputBytes": 4096,
                            "maxTrajectoryBytes": 65536},
                "verification": {
                    "commands": [{"argv": [sys.executable, "-c",
                        "from pathlib import Path; assert Path('anchor.txt').read_text() == 'unchanged offline fixture\\n'"],
                        "timeoutSeconds": 10}],
                    "requiredChangedPaths": [], "allowedChangedGlobs": [],
                    "forbiddenChangedGlobs": [],
                },
                "contamination": {"origin": "synthetic", "trainingRisk": "offline fixture",
                                  "benchmarkEligible": False},
            }
            manifest = root / "manifest.json"
            manifest.write_bytes(harnessbench.canonical_json({
                "schemaVersion": 1, "corpusId": "incomplete-offline-fixture",
                "purpose": "infrastructure-self-test", "tasks": [task],
            }))
            adapter = root / "adapter.py"
            supplied = trajectory_events("replaced-by-runner")
            adapter.write_text(
                "import json, os, pathlib, sys\n"
                + "events = " + repr(supplied) + "\n"
                + "for event in events: event['runId'] = os.environ['HARNESSBENCH_RUN_ID']\n"
                + "if sys.argv[1] == 'missing-terminal': events.pop()\n"
                + "raw = ''.join(json.dumps(event) + '\\n' for event in events)\n"
                + "if sys.argv[1] == 'corrupt-after-terminal': raw += '{broken-json'\n"
                + "pathlib.Path(os.environ['HARNESSBENCH_TRAJECTORY_FILE']).write_text(raw)\n")
            output = root / "trial"
            arguments = argparse.Namespace(
                manifest=str(manifest), task=task["id"], output=str(output),
                harness="offline-fixture", harness_revision="v1", variant=mode,
                model="no-model-self-test", provider_fingerprint="offline",
                seed=0, execution_profile="host-selftest", network_policy="none",
                toolchain_fingerprint="python-self-test", allow_env=[],
                adapter_argv=json.dumps([sys.executable, str(adapter), mode]),
                experiment_id=None, experiment_variable=None, experiment_arm=None,
            )
            with contextlib.redirect_stdout(io.StringIO()):
                exit_code = harnessbench.run_benchmark(arguments)
            self.assertEqual(1, exit_code)
            result = json.loads((output / "result.json").read_text())
            self.assertTrue(result["verification"]["passed"])
            return result


def trajectory_events(run_id, terminal="run.completed"):
    body = [
        {"type": "run.started"},
        {"type": "model.request"},
        {"type": "model.response", "inputTokens": 11, "outputTokens": 7,
         "inputTokensReported": True, "outputTokensReported": True},
        {"type": "model.request"},
        {"type": "usage", "inputTokens": 11, "cachedInputTokens": 0, "outputTokens": 7,
         "reasoningTokens": 0, "cost": "0.5", "inputTokensReported": True,
         "cachedInputTokensReported": True, "outputTokensReported": True,
         "reasoningTokensReported": True, "costReported": True},
        {"type": terminal, "usageComplete": True},
    ]
    return [{"schemaVersion": 1, "sequence": index, "runId": run_id,
             "timestamp": "2026-10-28T00:00:00Z", "elapsedMs": index - 1, **event}
            for index, event in enumerate(body, start=1)]


if __name__ == "__main__":
    unittest.main()
