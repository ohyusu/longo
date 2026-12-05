import json
from pathlib import Path
import unittest

import harnessbench


class VerificationBoundaryIdentityTest(unittest.TestCase):
    def metrics(self, *, call_ids: bool, verification=None):
        events = [
            {"type": "run.started"},
            {"type": "tool.finished", "tool": "apply_patch", "outcome": "SUCCEEDED"},
            {"type": "model.response", "inputTokens": 7, "outputTokens": 2,
             "inputTokensReported": True, "outputTokensReported": True},
            {"type": "tool.finished", "tool": "run_command", "outcome": "SUCCEEDED"},
            {"type": "model.response", "inputTokens": 11, "outputTokens": 3,
             "inputTokensReported": True, "outputTokensReported": True},
            {"type": "run.completed", "usageComplete": False},
        ]
        if call_ids:
            events[1]["toolCallId"] = "patch"
            events[3]["toolCallId"] = "verify"
        if verification is not None:
            events[-1]["authoritativeVerification"] = verification
        data = b"".join(
            (json.dumps({
                "schemaVersion": 1,
                "sequence": index,
                "runId": "phase-fixture",
                "timestamp": "2026-10-28T00:00:00Z",
                **event,
            }) + "\n").encode("utf-8")
            for index, event in enumerate(events, start=1)
        )
        validation, validated = harnessbench.validate_trajectory(
            Path("unused-fixture.jsonl"), "phase-fixture", harnessbench.TRAJECTORY_LIMIT,
            data=data,
        )
        self.assertTrue(validation["valid"], validation)
        return harnessbench.trajectory_metrics(validated)

    def assert_unverified(self, metrics):
        phase = metrics["contentFreePhaseAttribution"]
        self.assertFalse(phase["admittedVerificationAvailable"])
        self.assertIsNone(
            phase["admittedVerificationToolFinishedSequence"],
            "missing verification identity must not establish a verification boundary",
        )
        self.assertEqual(2, phase["firstSuccessfulMutationSequence"])
        self.assertEqual(18, phase["phases"][
            "afterSuccessfulMutationBeforeAdmittedVerification"]["inputTokens"])
        self.assertEqual(0, phase["phases"]["afterAdmittedVerification"]["responses"])
        self.assertEqual(1, phase[
            "otherSuccessfulCommandsAfterMutationBeforeAdmittedVerification"])
        aggregate = harnessbench.aggregate_content_free_phase_attribution([
            {"metrics": metrics},
        ])
        self.assertEqual(0, aggregate["runsWithAdmittedVerificationBoundary"])

    def test_missing_authority_and_missing_call_ids_do_not_create_a_boundary(self):
        self.assert_unverified(self.metrics(call_ids=False))

    def test_explicit_nonadmission_and_missing_call_ids_do_not_create_a_boundary(self):
        self.assert_unverified(self.metrics(call_ids=False, verification={
            "admitted": False, "relation": "NONE", "scopeComplete": False,
            "evidenceComplete": False, "attemptToolCallIds": [],
            "admittedToolCallId": None,
        }))

    def test_command_identity_without_authority_does_not_create_a_boundary(self):
        self.assert_unverified(self.metrics(call_ids=True))

    def test_exact_admitted_identity_preserves_the_verification_boundary(self):
        metrics = self.metrics(call_ids=True, verification={
            "admitted": True, "relation": "CURRENT", "scopeComplete": True,
            "evidenceComplete": True, "attemptToolCallIds": ["verify"],
            "admittedToolCallId": "verify",
        })
        phase = metrics["contentFreePhaseAttribution"]
        self.assertTrue(phase["admittedVerificationAvailable"])
        self.assertEqual(4, phase["admittedVerificationToolFinishedSequence"])
        self.assertEqual([4], phase["retainedVerificationAttemptToolFinishedSequences"])
        self.assertEqual(7, phase["phases"][
            "afterSuccessfulMutationBeforeAdmittedVerification"]["inputTokens"])
        self.assertEqual(11, phase["phases"]["afterAdmittedVerification"]["inputTokens"])
        aggregate = harnessbench.aggregate_content_free_phase_attribution([
            {"metrics": metrics},
        ])
        self.assertEqual(1, aggregate["runsWithAdmittedVerificationBoundary"])


if __name__ == "__main__":
    unittest.main()
