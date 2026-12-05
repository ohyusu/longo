from __future__ import annotations

import argparse
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import deepseek_pair as pair
from provider_meter_request_budget_test import send, upstream


class ProviderPairBudgetTest(unittest.TestCase):
    def arguments(self, url):
        return argparse.Namespace(provider_meter=True, provider_upstream_base_url=url,
                                  provider_max_requests_per_arm=1, provider_max_requests_total=10,
                                  model="deepseek-flash")

    def test_five_pairs_share_one_owner_and_equal_arm_limits(self):
        with tempfile.TemporaryDirectory() as directory, upstream() as (url, calls):
            output = Path(directory)
            arguments = self.arguments(url)
            plan = {"manifest": {"tasks": [f"task-{i}" for i in range(5)]},
                    "arms": {"baseline": {}, "candidate": {}},
                    "execution": {"armOrderByTask": {
                        f"task-{i}": ["baseline", "candidate"] for i in range(5)
                    }}}
            # This test covers Python admission/routing only. The actual fresh
            # Java fixture and runtime manifest are qualified separately.
            with patch.object(pair, "verify_provider_meter_host") as verified:
                with pair.provider_budget_run(arguments, plan, output) as budget:
                    for task, arms in plan["execution"]["armOrderByTask"].items():
                        for arm in arms:
                            path = output / task / f"{arm}.json"
                            with pair.provider_meter_run(arguments, path, budget=budget,
                                                         task=task, arm=arm) as environment:
                                self.assertEqual(url, environment["LONGO_EVAL_PROVIDER_ORIGIN"])
                                self.assertEqual("deepseek-flash", environment["LONGO_EVAL_PROVIDER_MODEL"])
                                self.assertEqual(200, send(environment["LONGO_BASE_URL"]))
                                self.assertEqual(429, send(environment["LONGO_BASE_URL"]))
            self.assertEqual(10, verified.call_count)
            self.assertEqual(10, len(calls))
            final = pair.load_json(output / "provider-budget.json")
            self.assertEqual(10, final["admitted"])
            self.assertEqual(10, final["retainedRequests"])
            self.assertEqual(10, len(final["arms"]))
            self.assertEqual({1}, {row["admitted"] for row in final["arms"]})
            self.assertFalse(final["feeBoundTrusted"])
            self.assertEqual("UNVERIFIED", final["budgetComparability"])
            owners = {
                pair.load_json(output / task / f"{arm}.json")["physicalBudget"]["ownerId"]
                for task, arms in plan["execution"]["armOrderByTask"].items() for arm in arms
            }
            self.assertEqual({final["ownerId"]}, owners)

    def test_original_owner_evidence_is_written_on_failure(self):
        with tempfile.TemporaryDirectory() as directory, upstream() as (url, _):
            output = Path(directory)
            arguments = self.arguments(url)
            plan = {"manifest": {"tasks": ["task-one"]},
                    "arms": {"baseline": {}, "candidate": {}},
                    "execution": {"armOrderByTask": {"task-one": ["baseline", "candidate"]}}}
            with self.assertRaisesRegex(RuntimeError, "fixture failed"):
                with pair.provider_budget_run(arguments, plan, output):
                    raise RuntimeError("fixture failed")
            retained = pair.load_json(output / "provider-budget.json")
            self.assertEqual(0, retained["admitted"])
            self.assertEqual(2, len(retained["arms"]))
            self.assertEqual("UNVERIFIED", retained["budgetComparability"])

    def test_budget_mode_cannot_silently_create_a_new_owner_for_each_arm(self):
        with tempfile.TemporaryDirectory() as directory:
            arguments = self.arguments("https://api.deepseek.com")
            with patch.object(pair, "verify_provider_meter_host"):
                with self.assertRaisesRegex(pair.PairError, "shared"):
                    with pair.provider_meter_run(arguments, Path(directory) / "meter.json",
                                                 task="task-one", arm="baseline"):
                        self.fail("unowned execution was admitted")

    def test_unconfigured_limits_remain_unverified_and_partial_limits_fail_closed(self):
        arguments = argparse.Namespace(provider_meter=True, model="deepseek-flash")
        configuration = pair.provider_meter_configuration(arguments)
        self.assertIsNone(configuration["requestBudget"])
        self.assertEqual("UNVERIFIED", pair.unverified_run_budget()["status"])
        arguments.provider_max_requests_per_arm = 3
        with self.assertRaisesRegex(pair.PairError, "two explicit positive"):
            pair.provider_meter_configuration(arguments)
        arguments.provider_max_requests_total = True
        with self.assertRaisesRegex(pair.PairError, "two explicit positive"):
            pair.provider_meter_configuration(arguments)

    def test_allowed_child_environment_preserves_exact_original_profile_route(self):
        arguments = argparse.Namespace(provider_meter=True)
        names = pair.allowed_provider_environment(arguments)
        self.assertIn("LONGO_BASE_URL", names)
        self.assertIn("LONGO_EVAL_PROVIDER_ORIGIN", names)
        self.assertIn("LONGO_EVAL_PROVIDER_MODEL", names)
        self.assertNotIn("JAVA_TOOL_OPTIONS", names)

    def test_fixed_budget_profile_does_not_change_other_models_or_original_title_policy(self):
        for model in ("deepseek-v4-flash", "deepseek-v4-pro"):
            arguments = self.arguments("https://api.deepseek.com")
            arguments.model = model
            with self.assertRaisesRegex(pair.PairError, "canonical deepseek-flash"):
                pair.provider_meter_configuration(arguments)
            arguments.provider_max_requests_per_arm = None
            arguments.provider_max_requests_total = None
            self.assertIsNone(pair.provider_meter_configuration(arguments)["requestBudget"])

    def test_exact_java_argfile_is_in_adapter_identity(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            executable = root / "java"
            executable.write_text("fixture")
            executable.chmod(0o700)
            arguments = root / "runtime.args"
            arguments.write_text("first")
            bundle = root / "adapter.js"
            bundle.write_text("fixture")
            before = pair.adapter_execution_identity([str(executable), "@" + str(arguments)], bundle)
            arguments.write_text("second")
            after = pair.adapter_execution_identity([str(executable), "@" + str(arguments)], bundle)
            self.assertNotEqual(before["adapterInputsSha256"], after["adapterInputsSha256"])


if __name__ == "__main__":
    unittest.main()
