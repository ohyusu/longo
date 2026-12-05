"""Frozen-rate identity regressions; in-memory meter responses and temporary evidence only."""
from __future__ import annotations

import copy
import json
import tempfile
import unittest
from decimal import Decimal
from pathlib import Path

import deepseek_pair as pair
from provider_meter_finality_test import JSON_BODY, MeterFinalityTest


class MeterRateIdentityTest(unittest.TestCase):
    def value(self, *, currency: str = "USD", source: str | None = None,
              schedule: str = "explicit", rates: tuple[str, str, str] = ("1", "0.1", "2")) -> dict:
        value, _, _ = MeterFinalityTest().exchange(JSON_BODY)
        price_source = source or "https://api-docs.deepseek.com/quick_start/pricing"
        value["cost"].update({
            "currency": currency, "source": price_source, "priceSource": price_source,
            "schedule": schedule,
            "pricesPerMillion": dict(zip(("uncachedInput", "cacheHit", "output"), rates)),
            "value": format((Decimal(50) * Decimal(rates[0])
                             + Decimal(50) * Decimal(rates[1])
                             + Decimal(20) * Decimal(rates[2])) / Decimal(1_000_000), "f"),
        })
        return value

    @staticmethod
    def plan(priced: dict | None) -> dict:
        pricing = None if priced is None else {
            "currency": priced["cost"]["currency"],
            "source": priced["cost"]["source"],
            "schedule": priced["cost"]["schedule"],
            "uncachedInputPerMillion": priced["cost"]["pricesPerMillion"]["uncachedInput"],
            "cacheHitPerMillion": priced["cost"]["pricesPerMillion"]["cacheHit"],
            "outputPerMillion": priced["cost"]["pricesPerMillion"]["output"],
        }
        return {
            "manifest": {"tasks": ["task-one", "task-two"]},
            "execution": {
                "providerBoundaryMeter": {"enabled": True, "pricing": pricing},
                "armOrderByTask": {
                    "task-one": ["baseline", "candidate"],
                    "task-two": ["candidate", "baseline"],
                },
            },
        }

    @staticmethod
    def compare(plan: dict, baseline: dict, candidate: dict) -> dict:
        harness = {
            "runs": 2, "inputTokens": 200, "outputTokens": 40, "cachedInputTokens": 100,
            "inputTokensReportedRuns": 2, "outputTokensReportedRuns": 2,
            "cachedInputTokensReportedRuns": 2,
        }
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for arm, value in (("baseline", baseline), ("candidate", candidate)):
                for task in plan["manifest"]["tasks"]:
                    path = root / "provider-meter" / arm / f"{task}.json"
                    path.parent.mkdir(parents=True, exist_ok=True)
                    path.write_bytes(pair.canonical(value) + b"\n")
            return pair.provider_meter_comparison(
                root, plan, {"baseline": copy.deepcopy(harness), "candidate": copy.deepcopy(harness)},
            )

    def test_equal_and_zero_rates_are_admissible_without_claiming_provider_debits(self) -> None:
        for rates in (("1", "0.1", "2"), ("0", "0", "0")):
            with self.subTest(rates=rates):
                value = self.value(rates=rates)
                observed = self.compare(self.plan(value), value, value)
                self.assertTrue(observed["admission"]["costEvidence"])
                self.assertEqual(Decimal(0), Decimal(observed["candidateMinusBaseline"]["cost"]))
                self.assertEqual(value["cost"]["pricesPerMillion"],
                                 observed["candidate"]["cost"]["pricesPerMillion"])
                self.assertFalse(value["cost"]["providerDebitVerified"])
                self.assertFalse(value["cost"]["feeBoundTrusted"])

    def test_numerically_equal_decimal_spellings_share_a_rate_identity(self) -> None:
        frozen = self.value()
        equivalent = self.value(rates=("1.00", "0.10", "2.0"))
        observed = self.compare(self.plan(frozen), frozen, equivalent)
        self.assertTrue(observed["admission"]["costEvidence"])
        self.assertEqual(Decimal(0), Decimal(observed["candidateMinusBaseline"]["cost"]))
        self.assertTrue(pair.aggregate_provider_meter([frozen, equivalent])["cost"]["reported"])

    def test_direct_aggregation_rejects_same_labels_with_different_actual_rates(self) -> None:
        frozen = self.value()
        for rates in (("2", "0.1", "2"), ("1", "0.2", "2"), ("1", "0.1", "3")):
            with self.subTest(rates=rates):
                changed = self.value(rates=rates)
                self.assertEqual(frozen["cost"]["currency"], changed["cost"]["currency"])
                self.assertEqual(frozen["cost"]["source"], changed["cost"]["source"])
                self.assertEqual(frozen["cost"]["schedule"], changed["cost"]["schedule"])
                with self.assertRaisesRegex(pair.PairError, "inconsistent rate identities"):
                    pair.aggregate_provider_meter([frozen, changed])

    def test_comparison_rejects_cross_arm_currency_labels_or_rates_outside_plan(self) -> None:
        frozen = self.value()
        changed_values = [
            self.value(currency="CNY"),
            self.value(source="https://example.invalid/other-pricing"),
            self.value(schedule="another-schedule"),
            self.value(rates=("2", "0.1", "2")),
            self.value(rates=("1", "0.2", "2")),
            self.value(rates=("1", "0.1", "3")),
        ]
        for changed in changed_values:
            with self.subTest(cost=changed["cost"]):
                with self.assertRaisesRegex(pair.PairError, "frozen plan"):
                    self.compare(self.plan(frozen), frozen, changed)

        mismatched_plan = self.plan(frozen)
        mismatched_plan["execution"]["providerBoundaryMeter"]["pricing"]["outputPerMillion"] = "3"
        with self.assertRaisesRegex(pair.PairError, "frozen plan"):
            self.compare(mismatched_plan, frozen, frozen)

    def test_missing_plan_and_unpriced_plan_cannot_admit_reported_cost(self) -> None:
        value = self.value()
        missing = self.plan(value)
        del missing["execution"]["providerBoundaryMeter"]["pricing"]
        with self.assertRaisesRegex(pair.PairError, "explicit frozen pricing plan"):
            self.compare(missing, value, value)
        with self.assertRaisesRegex(pair.PairError, "frozen plan"):
            self.compare(self.plan(None), value, value)

        unpriced = copy.deepcopy(value)
        unpriced["cost"].update({
            "reported": False, "calculatedFromUsage": False, "value": None,
            "currency": None, "source": None, "priceSource": None,
            "schedule": None, "pricesPerMillion": None,
        })
        observed = self.compare(self.plan(None), unpriced, unpriced)
        self.assertTrue(observed["admission"]["tokenEvidence"])
        self.assertTrue(observed["admission"]["cacheEvidence"])
        self.assertFalse(observed["admission"]["costEvidence"])
        self.assertIsNone(observed["candidateMinusBaseline"]["cost"])

    def test_loader_and_aggregate_reject_missing_nonfinite_or_negative_rates(self) -> None:
        value = self.value()
        invalid_costs = []
        for bad in ("NaN", "Infinity", "-1", 1):
            changed = copy.deepcopy(value["cost"])
            changed["pricesPerMillion"]["uncachedInput"] = bad
            invalid_costs.append(changed)
        missing_rate = copy.deepcopy(value["cost"])
        del missing_rate["pricesPerMillion"]["output"]
        invalid_costs.append(missing_rate)
        unknown_rate = copy.deepcopy(value["cost"])
        unknown_rate["pricesPerMillion"]["serverTool"] = "1"
        invalid_costs.append(unknown_rate)
        no_identity = copy.deepcopy(value["cost"])
        no_identity.update({"currency": None, "source": None, "schedule": None, "pricesPerMillion": None})
        invalid_costs.append(no_identity)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "meter.json"
            for invalid in invalid_costs:
                with self.subTest(cost=invalid):
                    changed = {**value, "cost": invalid}
                    path.write_text(json.dumps(changed), encoding="utf-8")
                    with self.assertRaises(pair.PairError):
                        pair.load_provider_meter(path)
                    with self.assertRaises(pair.PairError):
                        pair.aggregate_provider_meter([changed])
        for bad in ("NaN", "Infinity", "-1", 1):
            plan = self.plan(value)
            plan["execution"]["providerBoundaryMeter"]["pricing"]["outputPerMillion"] = bad
            with self.subTest(planRate=bad):
                with self.assertRaises(pair.PairError):
                    self.compare(plan, value, value)


if __name__ == "__main__":
    unittest.main()
