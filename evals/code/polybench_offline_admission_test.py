from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from polybench_evaluator import (
    EvaluationError,
    FROZEN_HYDRATED_MAVEN_SETTINGS,
    FROZEN_MAVEN_SETTINGS,
)
from polybench_offline_admission import (
    _contract_review,
    _hydration_identity,
    _verify_compilation_gap,
    _verify_reference_verification,
)
from polybench_offline_envelope import PROBE_PATCH
from polybench_reference import reference_identity
from polybench_evaluator import sha256_bytes


TASK = "apolloconfig__apollo-4207"
CONTRACT = {
    "id": TASK,
    "failToPass": ["new-api-one", "new-api-two"],
    "passToPass": ["stable"],
}


def complete_run() -> dict[str, object]:
    return {
        "stdoutTail": "bounded output",
        "stderrTail": "",
        "stdoutBytes": len("bounded output"),
        "stderrBytes": 0,
        # These two literal fixture strings have known, unchanged UTF-8 bytes.
        "stdoutUtf8Valid": True,
        "stderrUtf8Valid": True,
        "exitCode": 0,
        "startError": None,
        "timedOut": False,
    }


def compilation_verification() -> dict[str, object]:
    return {
        "resolved": False,
        "unresolvedReason": "compilation-failure",
        "candidatePatchSha256": sha256_bytes(PROBE_PATCH),
        "testRun": complete_run(),
        "testEvidence": {
            "buildFailure": True,
            "buildFailureKind": "compilation-failure",
            "xmlComplete": True,
            "xmlReason": "",
            "xmlFiles": 0,
            "xmlBytes": 0,
            "parsedXmlFiles": 0,
            "reports": [],
            "passedTests": [],
            "failedTests": [],
            "missingFailToPass": ["new-api-one", "new-api-two"],
            "failedPassToPass": [],
        },
    }


def reference_verification() -> dict[str, object]:
    identity = reference_identity(TASK)
    return {
        "resolved": True,
        "unresolvedReason": "",
        "candidatePatchSha256": identity["sha256"],
        "testRun": complete_run(),
        "testEvidence": {
            "buildFailure": False,
            "buildFailureKind": "none",
            "xmlComplete": True,
            "xmlReason": "",
            "parsedXmlFiles": 1,
            "passedTests": ["new-api-one", "new-api-two", "stable"],
            "failedTests": [],
        },
    }


def reference_summary() -> dict[str, object]:
    identity = reference_identity(TASK)
    return {
        "referenceCandidate": {
            "sha256": identity["sha256"],
            "bytes": identity["bytes"],
            "source": identity["source"],
            "modelGenerated": False,
            "patchRetained": False,
        }
    }


class PolyBenchOfflineAdmissionTest(unittest.TestCase):
    def test_accepts_consistent_dependency_hydration_binding(self) -> None:
        evidence_digest = "a" * 64
        cache_digest = "b" * 64
        value = {
            "mavenCachePolicy": {
                "applied": True,
                "settingsSha256": sha256_bytes(FROZEN_HYDRATED_MAVEN_SETTINGS),
                "releaseUpdatePolicy": "never",
                "pluginReleaseUpdatePolicy": "never",
                "checksumPolicy": "fail",
                "network": "none",
                "dependencyHydrationSha256": evidence_digest,
                "dependencyCacheTreeSha256": cache_digest,
            },
            "dependencyHydration": {
                "evidenceSha256": evidence_digest,
                "cacheTreeSha256": cache_digest,
                "cacheFiles": 1,
                "cacheBytes": 1,
                "hydrationCommandExitCode": 1,
            },
        }

        self.assertEqual(
            (evidence_digest, cache_digest),
            _hydration_identity(value, "verification"),
        )

    def test_rejects_dependency_hydration_fact_drift(self) -> None:
        value = {
            "mavenCachePolicy": {
                "applied": True,
                "settingsSha256": sha256_bytes(FROZEN_HYDRATED_MAVEN_SETTINGS),
                "releaseUpdatePolicy": "never",
                "pluginReleaseUpdatePolicy": "never",
                "checksumPolicy": "fail",
                "network": "none",
                "dependencyHydrationSha256": "a" * 64,
                "dependencyCacheTreeSha256": "b" * 64,
            },
            "dependencyHydration": {
                "evidenceSha256": "c" * 64,
                "cacheTreeSha256": "b" * 64,
                "cacheFiles": 1,
                "cacheBytes": 1,
                "hydrationCommandExitCode": 1,
            },
        }

        with self.assertRaisesRegex(EvaluationError, "frozen task contract"):
            _hydration_identity(value, "verification")

    def test_contract_review_requires_hash_locked_alignment_for_paid_trial(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            materialized = root / "materialized"
            prompts = materialized / "prompts"
            prompts.mkdir(parents=True)
            prompt = prompts / "example__project-1.md"
            prompt.write_text("Public task contract\n", encoding="utf-8")
            review = root / "reviews.json"
            review.write_text(json.dumps({
                "schemaVersion": 1,
                "lock": "compileflow-polybench-prompt-verifier-contract-reviews-v1",
                "corpusId": "longo-code-polybench-java-development-v1",
                "reviews": [{
                    "taskId": "example__project-1",
                    "promptSha256": sha256_bytes(prompt.read_bytes()),
                    "verifierSha256": "b" * 64,
                    "disposition": "ALIGNED",
                    "reasonCodes": ["PUBLIC_CONTRACT_ALIGNED"],
                    "rationale": "The public prompt states every behavior asserted by the verifier.",
                }],
            }), encoding="utf-8")

            observed = _contract_review(
                materialized, "example__project-1", "b" * 64, review
            )

        self.assertTrue(observed["reviewReady"])
        self.assertTrue(observed["modelTrialEligible"])
        self.assertEqual("ALIGNED", observed["disposition"])

    def test_contract_review_keeps_missing_task_out_of_paid_trial(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            materialized = root / "materialized"
            prompts = materialized / "prompts"
            prompts.mkdir(parents=True)
            (prompts / "example__project-1.md").write_text(
                "Public task contract\n", encoding="utf-8"
            )
            review = root / "reviews.json"
            review.write_text(json.dumps({
                "schemaVersion": 1,
                "lock": "compileflow-polybench-prompt-verifier-contract-reviews-v1",
                "corpusId": "longo-code-polybench-java-development-v1",
                "reviews": [],
            }), encoding="utf-8")

            observed = _contract_review(
                materialized, "example__project-1", "b" * 64, review
            )

        self.assertFalse(observed["reviewReady"])
        self.assertFalse(observed["modelTrialEligible"])
        self.assertEqual("UNREVIEWED", observed["disposition"])

    def test_contract_review_rejects_prompt_drift(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            materialized = root / "materialized"
            prompts = materialized / "prompts"
            prompts.mkdir(parents=True)
            (prompts / "example__project-1.md").write_text(
                "Changed public task contract\n", encoding="utf-8"
            )
            review = root / "reviews.json"
            review.write_text(json.dumps({
                "schemaVersion": 1,
                "lock": "compileflow-polybench-prompt-verifier-contract-reviews-v1",
                "corpusId": "longo-code-polybench-java-development-v1",
                "reviews": [{
                    "taskId": "example__project-1",
                    "promptSha256": "a" * 64,
                    "verifierSha256": "b" * 64,
                    "disposition": "ALIGNED",
                    "reasonCodes": ["PUBLIC_CONTRACT_ALIGNED"],
                    "rationale": "The reviewed prompt and verifier were aligned.",
                }],
            }), encoding="utf-8")

            with self.assertRaisesRegex(EvaluationError, "promptSha256"):
                _contract_review(
                    materialized, "example__project-1", "b" * 64, review
                )

    @patch("polybench_offline_admission._verify_complete_run")
    @patch("polybench_offline_admission._verification_base")
    def test_accepts_exact_pristine_compilation_gap(self, base, complete) -> None:
        base.return_value = (compilation_verification(), "digest", {"family": "podman"})

        verification, digest, runtime = _verify_compilation_gap(
            Path("/unused"), {}, CONTRACT, {}, "linux/amd64"
        )

        self.assertFalse(verification["resolved"])
        self.assertEqual("digest", digest)
        self.assertEqual("podman", runtime["family"])
        complete.assert_called_once()

    @patch("polybench_offline_admission._verify_complete_run")
    @patch("polybench_offline_admission._parse_reports")
    @patch("polybench_offline_admission._report_documents")
    @patch("polybench_offline_admission._verification_base")
    def test_accepts_hash_anchored_resolved_reference(
        self, base, reports, parsed, complete
    ) -> None:
        base.return_value = (reference_verification(), "digest", {"family": "podman"})
        reports.return_value = [b"xml"]
        parsed.return_value = (["new-api-one", "new-api-two", "stable"], [])
        with tempfile.TemporaryDirectory() as directory:
            verification, _, _, identity = _verify_reference_verification(
                Path(directory), reference_summary(), CONTRACT, {}, "linux/amd64"
            )

        self.assertTrue(verification["resolved"])
        self.assertEqual(reference_identity(TASK)["sha256"], identity["sha256"])
        complete.assert_called_once()

    def test_rejects_reference_candidate_digest_tampering(self) -> None:
        summary = reference_summary()
        summary["referenceCandidate"]["sha256"] = "0" * 64

        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaisesRegex(EvaluationError, "referenceCandidate.sha256"):
                _verify_reference_verification(
                    Path(directory), summary, CONTRACT, {}, "linux/amd64"
                )

    def test_rejects_retained_reference_patch_even_when_summary_denies_it(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "leaked-reference.patch").write_text("diff --git", encoding="utf-8")

            with self.assertRaisesRegex(EvaluationError, "must not retain"):
                _verify_reference_verification(
                    root, reference_summary(), CONTRACT, {}, "linux/amd64"
                )


if __name__ == "__main__":
    unittest.main()
