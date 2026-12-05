"""Public runner regressions for a single, non-reopenable trajectory lifecycle."""

import argparse
import contextlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest

import harnessbench


class TerminalFramingTest(unittest.TestCase):
    def test_completed_trial_is_verified_control(self):
        code, result = self.run_fixture("completed")
        self.assertEqual(0, code)
        self.assertTrue(result["trajectory"]["valid"])
        self.assertTrue(result["verifiedTaskSuccess"])
        self.assertTrue(result["productCompleted"])
        self.assertTrue(result["metrics"]["usage"]["complete"])
        self.assertEqual(11, result["metrics"]["usage"]["inputTokens"])

    def test_failed_trial_stays_failed_control(self):
        code, result = self.run_fixture("failed")
        self.assertEqual(1, code)
        self.assertTrue(result["trajectory"]["valid"])
        self.assertFalse(result["verifiedTaskSuccess"])
        self.assertFalse(result["productCompleted"])
        self.assertTrue(result["metrics"]["usage"]["complete"])
        self.assertEqual(11, result["metrics"]["usage"]["inputTokens"])

    def test_failed_terminal_cannot_be_overwritten_by_completion(self):
        code, result = self.run_fixture("failed-then-completed")
        self.assert_invalid(code, result)
        self.assertFalse(result["productCompleted"])
        self.assertEqual(6, result["trajectory"]["eventCount"])
        self.assertEqual(11, result["metrics"]["usage"]["inputTokens"])

    def test_second_start_cannot_reopen_the_same_run(self):
        code, result = self.run_fixture("duplicate-start")
        self.assert_invalid(code, result)
        self.assertEqual(1, result["trajectory"]["eventCount"])

    def test_completed_terminal_rejects_late_usage_and_another_completion(self):
        code, result = self.run_fixture("completed-then-usage")
        self.assert_invalid(code, result)
        self.assertEqual(6, result["trajectory"]["eventCount"])
        self.assertEqual(11, result["metrics"]["usage"]["inputTokens"])
        self.assertEqual("0.5", result["metrics"]["usage"]["cost"])

    def assert_invalid(self, code, result):
        self.assertEqual(1, code)
        self.assertFalse(result["trajectory"]["valid"])
        self.assertFalse(result["verifiedTaskSuccess"])
        usage = result["metrics"]["usage"]
        self.assertFalse(usage["complete"])
        self.assertFalse(usage["inputTokensReported"])
        self.assertFalse(usage["costReported"])
        self.assertFalse(result["metrics"]["contentFreeTiming"]["clockComplete"])
        self.assertIsNone(result["metrics"]["contentFreeTiming"]["runtimeTerminalMs"])
        self.assertEqual("adapter-process-fallback", result["agentDurationSource"])

    def run_fixture(self, mode):
        with tempfile.TemporaryDirectory(prefix="harnessbench-terminal-framing-") as directory:
            root = Path(directory)
            fixture = root / "fixture"
            fixture.mkdir()
            (fixture / "anchor.txt").write_text("offline framing fixture\n", encoding="utf-8")
            (root / "prompt.md").write_text("Inspect the offline fixture.\n", encoding="utf-8")
            tree_digest, _, _ = harnessbench.tree_snapshot(fixture)
            task = {
                "id": "terminal-framing", "taskType": "infrastructure",
                "language": "text", "buildSystem": "none", "promptFile": "prompt.md",
                "repository": {"fixture": "fixture", "revision": "synthetic-v1",
                               "treeSha256": tree_digest},
                "budgets": {"wallClockSeconds": 10, "maxCapturedOutputBytes": 4096,
                            "maxTrajectoryBytes": 65536},
                "verification": {
                    "commands": [{"argv": [sys.executable, "-c",
                        "from pathlib import Path; assert Path('anchor.txt').read_text() == 'offline framing fixture\\n'"],
                        "timeoutSeconds": 10}],
                    "requiredChangedPaths": [], "allowedChangedGlobs": [],
                    "forbiddenChangedGlobs": [],
                },
                "contamination": {"origin": "synthetic", "trainingRisk": "offline fixture",
                                  "benchmarkEligible": False},
            }
            manifest = root / "manifest.json"
            manifest.write_bytes(harnessbench.canonical_json({
                "schemaVersion": 1, "corpusId": "terminal-framing-self-test",
                "purpose": "infrastructure-self-test", "tasks": [task],
            }))
            adapter = root / "adapter.py"
            adapter.write_text(
                "import json, os, pathlib\n"
                + "events = " + repr(trajectory_events(mode)) + "\n"
                + "for event in events: event['runId'] = os.environ['HARNESSBENCH_RUN_ID']\n"
                + "raw = ''.join(json.dumps(event) + '\\n' for event in events)\n"
                + "pathlib.Path(os.environ['HARNESSBENCH_TRAJECTORY_FILE']).write_text(raw, encoding='utf-8')\n",
                encoding="utf-8",
            )
            output = root / "trial"
            arguments = argparse.Namespace(
                manifest=str(manifest), task=task["id"], output=str(output),
                harness="offline-fixture", harness_revision="v1", variant=mode,
                model="no-model-self-test", provider_fingerprint="offline",
                seed=0, execution_profile="host-selftest", network_policy="none",
                toolchain_fingerprint="python-self-test", allow_env=[],
                adapter_argv=json.dumps([sys.executable, str(adapter)]),
                experiment_id=None, experiment_variable=None, experiment_arm=None,
            )
            with contextlib.redirect_stdout(io.StringIO()):
                code = harnessbench.run_benchmark(arguments)
            result = json.loads((output / "result.json").read_text(encoding="utf-8"))
            self.assertTrue(result["verification"]["passed"], result["verification"])
            self.assertEqual(0, result["adapter"]["exitCode"], result["adapter"])
            self.assertEqual([], result["change"]["paths"])
            return code, result


def trajectory_events(mode):
    usage = {"type": "usage", "inputTokens": 11, "cachedInputTokens": 0,
             "outputTokens": 7, "reasoningTokens": 0, "cost": "0.5",
             "inputTokensReported": True, "cachedInputTokensReported": True,
             "outputTokensReported": True, "reasoningTokensReported": True,
             "costReported": True}
    body = [
        {"type": "run.started"},
        {"type": "model.request"},
        {"type": "model.response", "inputTokens": 11, "outputTokens": 7,
         "inputTokensReported": True, "outputTokensReported": True},
        {"type": "model.request"},
        usage,
        {"type": "run.failed" if mode in {"failed", "failed-then-completed"}
         else "run.completed", "usageComplete": True},
    ]
    if mode == "failed-then-completed":
        body.append({"type": "run.completed", "usageComplete": True})
    elif mode == "duplicate-start":
        body.insert(1, {"type": "run.started"})
    elif mode == "completed-then-usage":
        body.extend([dict(usage), {"type": "run.completed", "usageComplete": True}])
    return [{"schemaVersion": 1, "sequence": index, "runId": "assigned-by-runner",
             "timestamp": "2026-10-28T00:00:00Z", "elapsedMs": index - 1, **event}
            for index, event in enumerate(body, start=1)]


if __name__ == "__main__":
    unittest.main()
