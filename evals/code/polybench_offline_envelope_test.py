from __future__ import annotations

import unittest

from polybench_offline_envelope import readiness


def policy() -> dict[str, object]:
    from polybench_evaluator import FROZEN_MAVEN_SETTINGS, sha256_bytes

    return {
        "applied": True,
        "settingsSha256": sha256_bytes(FROZEN_MAVEN_SETTINGS),
        "releaseUpdatePolicy": "never",
        "pluginReleaseUpdatePolicy": "never",
        "checksumPolicy": "fail",
        "network": "none",
    }


def preparation() -> dict[str, object]:
    return {
        "prepared": True,
        "settled": True,
        "cleanupVerified": True,
        "infrastructureFailure": "",
        "containerCreated": True,
        "mavenCachePolicy": policy(),
    }


def verification(passed: list[str], failed: list[str]) -> dict[str, object]:
    return {
        "settled": True,
        "cleanupVerified": True,
        "infrastructureFailure": "",
        "containerCreated": True,
        "testPatchApplied": True,
        "candidatePatchApplied": True,
        "resolved": False,
        "unresolvedReason": "fail-to-pass-missing",
        "mavenCachePolicy": policy(),
        "testRun": {"startError": None, "timedOut": False},
        "testEvidence": {
            "xmlComplete": True,
            "parsedXmlFiles": 1,
            "xmlFiles": 1,
            "reports": [{}],
            "passedTests": passed,
            "failedTests": failed,
            "buildFailure": False,
            "buildFailureKind": "none",
        },
    }


class PolyBenchOfflineEnvelopeTest(unittest.TestCase):
    def test_admits_partially_passing_f2p_set_when_issue_remains_unresolved(self) -> None:
        contract = {"failToPass": ["issue", "already-ok"], "passToPass": ["stable"]}

        classification, reason = readiness(
            preparation(),
            verification(["already-ok", "stable"], ["issue"]),
            contract,
        )

        self.assertTrue(classification["offlineEnvelopeReady"])
        self.assertEqual("", reason)

    def test_rejects_baseline_when_all_f2p_tests_already_pass(self) -> None:
        contract = {"failToPass": ["issue", "already-ok"], "passToPass": ["stable"]}

        classification, reason = readiness(
            preparation(),
            verification(["issue", "already-ok", "stable"], []),
            contract,
        )

        self.assertFalse(classification["baselineContractHealthy"])
        self.assertEqual("baseline-contract-drift", reason)

    def test_preserves_actionable_build_failure_reason(self) -> None:
        contract = {"failToPass": ["issue"], "passToPass": []}
        observed = verification([], [])
        observed["unresolvedReason"] = "offline-dependency-closure"
        observed["testEvidence"]["buildFailure"] = True
        observed["testEvidence"]["buildFailureKind"] = (
            "offline-dependency-closure"
        )

        classification, reason = readiness(preparation(), observed, contract)

        self.assertFalse(classification["modelTrialEligible"])
        self.assertEqual("offline-dependency-closure", reason)

    def test_compile_gap_requires_reference_verification(self) -> None:
        contract = {"failToPass": ["new-api-test"], "passToPass": ["stable"]}
        baseline = verification([], [])
        baseline["unresolvedReason"] = "compilation-failure"
        baseline["testEvidence"].update(
            {
                "parsedXmlFiles": 0,
                "xmlFiles": 0,
                "reports": [],
                "buildFailure": True,
                "buildFailureKind": "compilation-failure",
            }
        )

        classification, reason = readiness(preparation(), baseline, contract)

        self.assertTrue(classification["baselineCompileGapObserved"])
        self.assertFalse(classification["modelTrialEligible"])
        self.assertEqual("reference-verification-required", reason)

    def test_hash_anchored_reference_closes_compile_gap_contract(self) -> None:
        contract = {"failToPass": ["new-api-test"], "passToPass": ["stable"]}
        baseline = verification([], [])
        baseline["unresolvedReason"] = "compilation-failure"
        baseline["testEvidence"].update(
            {
                "parsedXmlFiles": 0,
                "xmlFiles": 0,
                "reports": [],
                "buildFailure": True,
                "buildFailureKind": "compilation-failure",
            }
        )
        reference = verification(["new-api-test", "stable"], [])
        reference["resolved"] = True
        reference["unresolvedReason"] = ""

        classification, reason = readiness(
            preparation(), baseline, contract, reference
        )

        self.assertTrue(classification["referenceContractHealthy"])
        self.assertTrue(classification["baselineContractHealthy"])
        self.assertTrue(classification["modelTrialEligible"])
        self.assertEqual(
            "baseline-compile-gap-plus-reference",
            classification["contractEvidenceMode"],
        )
        self.assertEqual("", reason)

    def test_unresolved_reference_does_not_admit_compile_gap(self) -> None:
        contract = {"failToPass": ["new-api-test"], "passToPass": []}
        baseline = verification([], [])
        baseline["unresolvedReason"] = "compilation-failure"
        baseline["testEvidence"].update(
            {
                "parsedXmlFiles": 0,
                "xmlFiles": 0,
                "reports": [],
                "buildFailure": True,
                "buildFailureKind": "compilation-failure",
            }
        )
        reference = verification([], ["new-api-test"])

        classification, reason = readiness(
            preparation(), baseline, contract, reference
        )

        self.assertFalse(classification["referenceContractHealthy"])
        self.assertFalse(classification["modelTrialEligible"])
        self.assertEqual("fail-to-pass-missing", reason)


if __name__ == "__main__":
    unittest.main()
