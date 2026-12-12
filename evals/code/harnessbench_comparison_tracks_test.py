"""Offline comparison contracts; every fixture is synthetic, with no Provider calls."""
import argparse
import contextlib
import copy
import io
import json
from pathlib import Path
import tempfile
import unittest

import harnessbench
from harnessbench_result_admission_test import result as retained_result, retain_evidence, contract_digest


class ComparisonTracksTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)

    def write(self, arm, *, task="task", model="fixture-model", provider="fixture-provider",
              changes=None, success=True, completed=None, verification=None, cost="0.1",
              experiment=None, directory=None):
        comparison = {
            "schemaVersion": 1, "corpusId": "offline-comparison-contract",
            "taskId": task, "taskContractSha256": contract_digest(),
            "fixtureTreeSha256": "b" * 64, "promptSha256": "c" * 64,
            "modelId": model, "providerFingerprint": provider,
            "toolchainFingerprint": "fixture-toolchain", "seed": 0,
            "budgets": {"wallClockSeconds": 60, "maxInputTokens": 1000},
            "executionProfile": "host-selftest", "networkPolicy": "none",
            "host": {"system": "fixture", "machine": "fixture", "python": "fixture"},
        }
        comparison.update(changes or {})
        value = retained_result(success, cost=cost)
        if completed is not None:
            value["productCompleted"] = completed
        if verification is not None:
            value["verification"] = verification
        value.update({
            "schemaVersion": 1, "comparisonInput": comparison,
            "comparisonFingerprint": harnessbench.sha256_bytes(harnessbench.canonical_json(comparison)),
            "corpus": {"taskId": task},
            "harness": {"id": arm, "revision": "fixture-v1", "variant": "fixture"},
        })
        if experiment is not None:
            value["harness"]["experiment"] = experiment
        path = self.root / arm / (directory or task) / "result.json"
        path.parent.mkdir(parents=True, exist_ok=True)
        retain_evidence(path, value)
        path.write_bytes(harnessbench.canonical_json(value) + b"\n")
        return value

    def compare(self, track=None):
        args = argparse.Namespace(
            baseline=str(self.root / "baseline"), candidate=str(self.root / "candidate"), output=None,
        )
        if track is not None:
            args.track = track
        captured = io.StringIO()
        with contextlib.redirect_stdout(captured):
            self.assertEqual(0, harnessbench.compare_results(args))
        return json.loads(captured.getvalue())

    def test_default_keeps_strict_same_model_pairing(self):
        self.write("baseline")
        self.write("candidate")
        report = self.compare()
        self.assertEqual("same-model", report["comparisonTrack"])
        self.assertEqual("SAME_MODEL_HARNESS_COMPARISON", report["interpretation"])
        self.assertEqual([], report["relaxedPairingFields"])
        self.assertEqual({}, report["pairs"][0]["configurationDifferences"])
        for changes in ({"modelId": "other-model"}, {"providerFingerprint": "other-provider"}):
            with self.subTest(changes=changes):
                self.write("candidate", changes=changes)
                with self.assertRaisesRegex(harnessbench.BenchError, "unpaired"):
                    self.compare()

    def test_recommended_config_retains_original_fingerprints_and_scope(self):
        baseline = self.write("baseline")
        candidate = self.write("candidate", model="candidate-model", provider="candidate-provider")
        report = self.compare("recommended-config")
        self.assertEqual("SYSTEM_CONFIGURATION_COMPARISON", report["interpretation"])
        self.assertEqual(["modelId", "providerFingerprint"], report["relaxedPairingFields"])
        self.assertIs(False, report["causalAttributionAllowed"])
        self.assertIs(False, report["capabilityPromotionAllowed"])
        pair = report["pairs"][0]
        self.assertEqual(baseline["comparisonFingerprint"], pair["baselineComparisonFingerprint"])
        self.assertEqual(candidate["comparisonFingerprint"], pair["candidateComparisonFingerprint"])
        self.assertNotEqual(pair["baselineComparisonFingerprint"], pair["candidateComparisonFingerprint"])
        self.assertEqual({
            "modelId": {"baseline": "fixture-model", "candidate": "candidate-model"},
            "providerFingerprint": {"baseline": "fixture-provider", "candidate": "candidate-provider"},
        }, pair["configurationDifferences"])
        for original in (baseline, candidate):
            self.assertEqual(original["comparisonFingerprint"],
                             harnessbench.sha256_bytes(harnessbench.canonical_json(original["comparisonInput"])))

    def test_recommended_config_rejects_every_nonconfiguration_drift(self):
        self.write("baseline")
        differences = {
            "taskContractSha256": "d" * 64, "fixtureTreeSha256": "d" * 64,
            "promptSha256": "d" * 64, "corpusId": "different-corpus", "taskId": "different-task",
            "seed": 1, "budgets": {"wallClockSeconds": 61, "maxInputTokens": 1000},
            "executionProfile": "different-profile", "networkPolicy": "online",
            "toolchainFingerprint": "different-toolchain", "host": {"system": "different-host"},
            "futureComparisonCondition": "must-not-be-dropped",
        }
        for field, value in differences.items():
            with self.subTest(field=field):
                self.write("candidate", model="other-model", changes={field: value})
                with self.assertRaisesRegex(harnessbench.BenchError, "unpaired"):
                    self.compare("recommended-config")

    def test_recommended_config_rejects_duplicate_configurations_within_an_arm(self):
        self.write("baseline")
        self.write("candidate")
        self.write("candidate", model="other-model", directory="second-attempt")
        with self.assertRaisesRegex(harnessbench.BenchError, "multiple configurations"):
            self.compare("recommended-config")

    def test_recommended_config_requires_explicit_model_and_provider(self):
        self.write("baseline")
        for field in ("modelId", "providerFingerprint"):
            for invalid in (None, "", "  ", False):
                with self.subTest(field=field, invalid=invalid):
                    self.write("candidate", changes={field: invalid})
                    with self.assertRaisesRegex(harnessbench.BenchError, "requires explicit"):
                        self.compare("recommended-config")

    def test_recommended_config_cannot_relabel_a_single_variable_experiment(self):
        for arm in ("baseline", "candidate"):
            self.write(arm, experiment={"id": "ablation", "variable": "compaction", "arm": arm})
        with self.assertRaisesRegex(harnessbench.BenchError, "single-variable experiments"):
            self.compare("recommended-config")
        self.assertEqual("ablation", self.compare()["experiment"]["id"])

    def test_unknown_track_fails_closed(self):
        self.write("baseline")
        self.write("candidate")
        with self.assertRaisesRegex(harnessbench.BenchError, "unsupported comparison track"):
            self.compare("best-unchecked")

    def test_missing_trial_is_not_selected_out_by_recommended_comparison(self):
        self.write("baseline", task="first")
        self.write("baseline", task="second", success=False)
        self.write("candidate", task="first")
        with self.assertRaisesRegex(harnessbench.BenchError, "unpaired"):
            self.compare("recommended-config")

    def test_failed_attempt_cost_and_unknown_price_remain_in_both_tracks(self):
        for arm in ("baseline", "candidate"):
            self.write(arm, task="solved", cost="0.1")
            self.write(arm, task="failed", success=False, cost="0.4")
        for track in ("same-model", "recommended-config"):
            with self.subTest(track=track):
                report = self.compare(track)
                self.assertEqual(2, report["baseline"]["runs"])
                self.assertEqual(1, report["baseline"]["verifiedSuccesses"])
                self.assertEqual("0.5", report["baseline"]["efficiency"]["costPerSolved"])
                self.assertEqual("200", report["baseline"]["efficiency"]["wallClockMsPerSolved"])
        failed_path = self.root / "candidate" / "failed" / "result.json"
        failed = json.loads(failed_path.read_bytes())
        failed["metrics"]["usage"]["costReported"] = False
        failed["metrics"]["usage"]["complete"] = False
        failed_path.write_bytes(harnessbench.canonical_json(failed) + b"\n")
        report = self.compare("recommended-config")
        self.assertIsNone(report["candidate"]["efficiency"]["costPerSolved"])
        self.assertIsNone(report["candidateMinusBaseline"]["efficiency"]["costPerSolved"])

    def test_unverified_completion_breakdown_does_not_call_missing_evidence_false_success(self):
        self.write("baseline")
        self.write("candidate", success=False, completed=True, verification=verification(1))
        report = self.compare()
        self.assertEqual({
            "runs": 1, "verificationFailed": 1, "verificationUnknown": 0, "verificationPassed": 0,
        }, report["candidate"]["unverifiedCompletions"])
        self.assertEqual(report["candidate"]["unverifiedCompletions"],
                         report["candidateMinusBaseline"]["unverifiedCompletions"])

    def test_unverified_outcomes_distinguish_rejection_unknown_and_other_failure(self):
        failed = retained_result(False)
        failed["productCompleted"] = True
        cases = (
            (None, "verificationUnknown"),
            ({}, "verificationUnknown"),
            ({"passed": False, "commands": []}, "verificationUnknown"),
            (verification(1), "verificationFailed"),
            (verification(0), "verificationPassed"),
            (verification(-9), "verificationUnknown"),
            (verification(None), "verificationUnknown"),
            (verification(True), "verificationUnknown"),
            (verification(1, timed_out=True), "verificationUnknown"),
            (verification(1, start_error="unavailable"), "verificationUnknown"),
            ({"passed": False, "commands": verification(0)["commands"]}, "verificationUnknown"),
            ({"passed": "false", "commands": verification(1)["commands"]}, "verificationUnknown"),
            ({"passed": False, "commands": [{"exitCode": 1, "timedOut": False}]}, "verificationUnknown"),
        )
        for value, category in cases:
            with self.subTest(verification=value):
                item = copy.deepcopy(failed)
                if value is not None:
                    item["verification"] = value
                aggregate = harnessbench.aggregate([item])["unverifiedCompletions"]
                self.assertEqual(1, aggregate["runs"])
                self.assertEqual(1, aggregate[category])
                self.assertEqual(1, sum(aggregate[key] for key in aggregate if key != "runs"))
        self.assertEqual(0, harnessbench.aggregate([retained_result(True)])["unverifiedCompletions"]["runs"])
        self.assertEqual(0, harnessbench.aggregate([retained_result(False)])["unverifiedCompletions"]["runs"])


def verification(exit_code, *, timed_out=False, start_error=None):
    return {
        "passed": exit_code == 0,
        "commands": [{"exitCode": exit_code, "timedOut": timed_out, "startError": start_error}],
    }


if __name__ == "__main__":
    unittest.main()
