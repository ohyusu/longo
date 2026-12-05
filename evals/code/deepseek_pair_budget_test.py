from __future__ import annotations

import argparse
import contextlib
import decimal
import io
from pathlib import Path
import tempfile
import unittest

import deepseek_pair as pair
import deepseek_pair_test as fixtures


class CumulativeBudgetAdmissionTest(unittest.TestCase):
    @staticmethod
    def seventeenth_call_result(purpose: str, *, easy_task: bool = False) -> dict[str, object]:
        """Generate observations from a scripted Provider and an independent file oracle.

        This is an offline gate counterexample, not a real Provider/product trial.
        Both arms receive the same five tasks and response tape. Only the larger
        invocation allowance reaches the response that can create the right file.
        """
        tasks = [f"scripted-{purpose}-{index}" for index in range(5)]
        result = fixtures.DeepSeekPairTest.result(purpose, tasks)
        comparison = result["comparison"]
        observations: dict[str, list[dict[str, object]]] = {}
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for arm, limit in (("baseline", 16), ("candidate", 32)):
                runs: list[dict[str, object]] = []
                for task in tasks:
                    workspace = root / arm / task
                    workspace.mkdir(parents=True)
                    calls = 0
                    tool_calls = 0
                    for response_number in range(1, limit + 1):
                        calls += 1
                        # Each long task exposes its solution only on call 17.
                        response = (
                            {"answer": f"verified answer for {task}\n"}
                            if response_number == 17 or (easy_task and task == tasks[0])
                            else {"continue": True}
                        )
                        if "answer" in response:
                            (workspace / "answer.txt").write_text(response["answer"], encoding="utf-8")
                            break
                        tool_calls += 1
                    answer = workspace / "answer.txt"
                    solved = answer.is_file() and answer.read_text(encoding="utf-8") == (
                        f"verified answer for {task}\n"
                    )
                    runs.append({"solved": solved, "providerCalls": calls, "toolCalls": tool_calls})
                observations[arm] = runs
                solved = sum(run["solved"] for run in runs)
                calls = sum(run["providerCalls"] for run in runs)
                tools = sum(run["toolCalls"] for run in runs)
                comparison[arm] = {
                    "runs": len(tasks),
                    "verifiedSuccessRate": solved / len(tasks),
                    "inputTokens": calls,
                    "outputTokens": calls,
                    "cachedInputTokens": 0,
                    "reasoningTokens": 0,
                    "modelCalls": calls,
                    "toolCalls": tools,
                    "inputTokensReportedRuns": len(tasks),
                    "outputTokensReportedRuns": len(tasks),
                    "modelCallsReportedRuns": len(tasks),
                    "costReportedRuns": 0,
                    "cost": "0",
                    "unknownOperations": 0,
                    "manualInterventions": 0,
                    "efficiency": pair.efficiency_metrics(
                        runs=len(tasks), solved=solved, input_tokens=calls, cached_tokens=0,
                        output_tokens=calls, cost=decimal.Decimal(0), tool_calls=tools,
                        model_calls=calls, wall_clock_ms=calls, input_reported_runs=len(tasks),
                        cached_reported_runs=0, output_reported_runs=len(tasks), cost_reported_runs=0,
                    ),
                }
        for index, task_pair in enumerate(comparison["pairs"]):
            for arm in ("baseline", "candidate"):
                task_pair[f"{arm}Success"] = observations[arm][index]["solved"]
        result["comparisonSha256"] = pair.sha256_evidence(comparison)
        result["scriptedObservations"] = observations
        return result

    def test_seventeenth_call_success_does_not_qualify_an_unequal_budget(self) -> None:
        result = self.seventeenth_call_result("development")
        observations = result["scriptedObservations"]
        self.assertEqual([16] * 5, [run["providerCalls"] for run in observations["baseline"]])
        self.assertEqual([17] * 5, [run["providerCalls"] for run in observations["candidate"]])
        self.assertEqual([False] * 5, [run["solved"] for run in observations["baseline"]])
        self.assertEqual([True] * 5, [run["solved"] for run in observations["candidate"]])
        quality = pair.pair_quality(result, "development")
        self.assertEqual(5, quality["wins"])
        self.assertEqual(0, quality["regressions"])
        self.assertTrue(quality["modelCallsPerSolvedNonRegression"])
        self.assertTrue(quality["totalTokensPerSolvedNonRegression"])
        self.assertFalse(quality["passed"], "the extra 17th call must not establish equal-budget superiority")
        self.assertTrue(quality["observedQualityPassed"])
        self.assertEqual("UNVERIFIED", quality["budgetComparability"]["status"])

    def test_extra_call_is_not_equal_budget_evidence_when_baseline_also_solves(self) -> None:
        result = self.seventeenth_call_result("development", easy_task=True)
        observations = result["scriptedObservations"]
        self.assertEqual([1, 16, 16, 16, 16], [run["providerCalls"] for run in observations["baseline"]])
        self.assertEqual([1, 17, 17, 17, 17], [run["providerCalls"] for run in observations["candidate"]])
        quality = pair.pair_quality(result, "development")
        self.assertEqual(4, quality["wins"])
        self.assertEqual(0, quality["regressions"])
        self.assertEqual(0.2, quality["baselineSuccessRate"])
        self.assertEqual(1.0, quality["candidateSuccessRate"])
        self.assertTrue(quality["modelCallsPerSolvedNonRegression"])
        self.assertTrue(quality["totalTokensPerSolvedNonRegression"])
        self.assertFalse(quality["passed"], "a nonzero solved denominator does not repair unequal budgets")
        self.assertTrue(quality["observedQualityPassed"])
        self.assertEqual("UNVERIFIED", quality["budgetComparability"]["status"])

    def test_two_purposes_do_not_turn_the_extra_call_into_default_admission(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for purpose in ("development", "held-out"):
                (root / f"{purpose}.json").write_bytes(
                    pair.canonical(self.seventeenth_call_result(purpose)) + b"\n"
                )
            arguments = argparse.Namespace(
                development=str(root / "development.json"),
                held_out=str(root / "held-out.json"),
                output=str(root / "admission.json"),
                minimum_development_tasks=5,
                minimum_held_out_tasks=5,
            )
            with contextlib.redirect_stdout(io.StringIO()):
                status = pair.adjudicate(arguments)
            verdict = pair.load_json(root / "admission.json")
            self.assertFalse(verdict["admitted"], "matching task counts and profiles do not prove matched Run budgets")
            self.assertEqual(1, status)

    def test_self_declared_budget_verification_cannot_unlock_promotion(self) -> None:
        result = self.seventeenth_call_result("development")
        claimed = {"status": "VERIFIED", "matched": True, "executorBound": True}
        result["plan"]["execution"]["budgetComparability"] = claimed
        result["comparison"]["budgetComparability"] = claimed
        result["budgetComparability"] = claimed
        result["planSha256"] = pair.sha256_evidence(result["plan"])
        result["comparisonSha256"] = pair.sha256_evidence(result["comparison"])
        quality = pair.pair_quality(result, "development")
        self.assertFalse(quality["passed"])
        self.assertTrue(quality["observedQualityPassed"])
        self.assertEqual("UNVERIFIED", quality["budgetComparability"]["status"])


if __name__ == "__main__":
    unittest.main()
