import unittest
import argparse
import json
import tempfile
from pathlib import Path

import harnessbench
from efficiency_metrics import decimal_sum, efficiency_metrics


class HarnessBenchEfficiencyTest(unittest.TestCase):
    def test_derives_content_free_monotonic_product_milestones(self) -> None:
        events = [
            {"sequence": 1, "type": "run.started", "elapsedMs": 10},
            {"sequence": 2, "type": "model.response", "elapsedMs": 30,
             "firstModelOutputElapsedMs": 18},
            {"sequence": 3, "type": "tool.started", "elapsedMs": 40,
             "toolCallId": "patch", "tool": "apply_patch"},
            {"sequence": 4, "type": "tool.finished", "elapsedMs": 60,
             "toolCallId": "patch", "tool": "apply_patch", "outcome": "SUCCEEDED"},
            {"sequence": 5, "type": "tool.started", "elapsedMs": 70,
             "toolCallId": "verify", "tool": "run_command"},
            {"sequence": 6, "type": "tool.finished", "elapsedMs": 90,
             "toolCallId": "verify", "tool": "run_command", "outcome": "SUCCEEDED"},
            {"sequence": 7, "type": "run.completed", "elapsedMs": 160,
             "runtimeTerminalElapsedMs": 110, "authoritativeVerification": {
                 "admitted": True, "relation": "CURRENT", "scopeComplete": True,
                 "evidenceComplete": True, "attemptToolCallIds": ["verify"],
                 "admittedToolCallId": "verify",
             }},
        ]

        observed = harnessbench.content_free_timing(events)

        self.assertEqual("monotonic-agent-milestones-v1", observed["scheme"])
        self.assertTrue(observed["clockComplete"])
        self.assertEqual(8, observed["firstModelOutputMs"])
        self.assertEqual(20, observed["firstModelResponseMs"])
        self.assertEqual(30, observed["firstToolStartedMs"])
        self.assertEqual(50, observed["firstSuccessfulMutationMs"])
        self.assertEqual(80, observed["admittedVerificationMs"])
        self.assertEqual(100, observed["runtimeTerminalMs"])
        self.assertEqual(20, observed["postAdmissionWasteMs"])
        self.assertTrue(observed["toolTimingComplete"])
        self.assertEqual(40, observed["toolExecutionWallMs"])
        self.assertEqual(0, observed["parallelToolSavedMs"])
        self.assertEqual(1, observed["maxConcurrentTools"])
        self.assertEqual(60, observed["agentNonToolWallMs"])
        self.assertEqual(
            (100, "trajectory-runtime-terminal"),
            harnessbench.agent_duration({"contentFreeTiming": observed}, 150),
        )

    def test_content_free_timing_does_not_invent_a_partial_clock(self) -> None:
        observed = harnessbench.content_free_timing([
            {"sequence": 1, "type": "run.started", "elapsedMs": 0},
            {"sequence": 2, "type": "run.completed"},
        ])

        self.assertFalse(observed["clockComplete"])
        self.assertTrue(all(
            observed[field] is None for field in (
                "firstModelOutputMs", "firstModelResponseMs", "firstToolStartedMs",
                "firstSuccessfulMutationMs",
                "admittedVerificationMs", "runtimeTerminalMs", "postAdmissionWasteMs",
                "toolExecutionWallMs", "parallelToolSavedMs", "maxConcurrentTools",
                "agentNonToolWallMs",
            )
        ))

    def test_trajectory_validation_rejects_invalid_monotonic_timing(self) -> None:
        def validate(events: list[dict[str, object]]) -> dict[str, object]:
            with tempfile.TemporaryDirectory() as temporary:
                path = Path(temporary) / "trajectory.jsonl"
                path.write_text("".join(json.dumps(event) + "\n" for event in events),
                                encoding="utf-8")
                validation, _ = harnessbench.validate_trajectory(path, "run-1", 1024 * 1024)
                return validation

        base = {
            "schemaVersion": 1, "runId": "run-1", "timestamp": "2026-01-01T00:00:00Z",
        }
        non_monotonic = validate([
            {**base, "sequence": 1, "type": "run.started", "elapsedMs": 10},
            {**base, "sequence": 2, "type": "run.completed", "elapsedMs": 9,
             "usageComplete": False},
        ])
        invalid_terminal = validate([
            {**base, "sequence": 1, "type": "run.started", "elapsedMs": 10},
            {**base, "sequence": 2, "type": "run.completed", "elapsedMs": 20,
             "runtimeTerminalElapsedMs": 21, "usageComplete": False},
        ])

        self.assertFalse(non_monotonic["valid"])
        self.assertIn("non-monotonic", non_monotonic["reason"])
        self.assertFalse(invalid_terminal["valid"])
        self.assertIn("runtimeTerminalElapsedMs", invalid_terminal["reason"])

    def test_provider_http_status_is_bounded_failed_terminal_evidence(self) -> None:
        base = {
            "schemaVersion": 1, "runId": "run-1", "timestamp": "2026-01-01T00:00:00Z",
        }
        for terminal_type, status, expected_valid in (
            ("run.failed", 401, True),
            ("run.failed", 429, True),
            ("run.failed", "401", False),
            ("run.failed", 600, False),
            ("run.completed", 401, False),
        ):
            with self.subTest(terminal_type=terminal_type, status=status):
                events = [
                    {**base, "sequence": 1, "type": "run.started"},
                    {**base, "sequence": 2, "type": terminal_type,
                     "providerHttpStatus": status, "usageComplete": False},
                ]
                with tempfile.TemporaryDirectory() as temporary:
                    path = Path(temporary) / "trajectory.jsonl"
                    path.write_text(
                        "".join(json.dumps(event) + "\n" for event in events),
                        encoding="utf-8",
                    )
                    validation, _ = harnessbench.validate_trajectory(
                        path, "run-1", 1024 * 1024,
                    )
                self.assertIs(expected_valid, validation["valid"])
                if not expected_valid:
                    self.assertIn("providerHttpStatus", validation["reason"])

    def test_tool_input_identity_is_optional_for_old_evidence_but_atomic_when_present(self) -> None:
        base = {
            "schemaVersion": 1, "runId": "run-1", "timestamp": "2026-01-01T00:00:00Z",
        }

        def validate(started: dict[str, object]) -> dict[str, object]:
            events = [
                {**base, "sequence": 1, "type": "run.started"},
                {**base, "sequence": 2, "type": "tool.started", "tool": "read_file",
                 "toolCallId": "read-1", **started},
                {**base, "sequence": 3, "type": "tool.finished", "tool": "read_file",
                 "toolCallId": "read-1", "outcome": "SUCCEEDED"},
                {**base, "sequence": 4, "type": "run.completed", "usageComplete": False},
            ]
            with tempfile.TemporaryDirectory() as temporary:
                path = Path(temporary) / "trajectory.jsonl"
                path.write_text("".join(json.dumps(event) + "\n" for event in events), encoding="utf-8")
                result, _ = harnessbench.validate_trajectory(path, "run-1", 1024 * 1024)
                return result

        self.assertTrue(validate({})["valid"])
        self.assertTrue(validate({
            "inputKind": "JSON", "inputCharacters": 42, "inputFingerprint": "a" * 64,
        })["valid"])
        incomplete = validate({"inputFingerprint": "a" * 64})
        self.assertFalse(incomplete["valid"])
        self.assertIn("incomplete Tool input identity", incomplete["reason"])

    def test_counts_exact_tool_input_reuse_only_after_prior_success(self) -> None:
        fingerprint = "a" * 64
        other = "b" * 64
        observed = harnessbench.content_free_tool_input_reuse([
            {"type": "tool.started", "tool": "read_file", "toolCallId": "one",
             "inputFingerprint": fingerprint},
            {"type": "tool.finished", "tool": "read_file", "toolCallId": "one",
             "outcome": "KNOWN_FAILURE"},
            {"type": "tool.started", "tool": "read_file", "toolCallId": "two",
             "inputFingerprint": fingerprint},
            {"type": "tool.finished", "tool": "read_file", "toolCallId": "two",
             "outcome": "SUCCEEDED"},
            {"type": "tool.started", "tool": "search_files", "toolCallId": "other",
             "inputFingerprint": other},
            {"type": "tool.finished", "tool": "search_files", "toolCallId": "other",
             "outcome": "SUCCEEDED"},
            {"type": "tool.started", "tool": "read_file", "toolCallId": "three",
             "inputFingerprint": fingerprint},
            {"type": "tool.finished", "tool": "read_file", "toolCallId": "three",
             "outcome": "SUCCEEDED"},
        ])

        self.assertEqual("run-local-tool-input-hmac-sha256-v1", observed["scheme"])
        self.assertTrue(observed["complete"])
        self.assertEqual(4, observed["reportedToolCalls"])
        self.assertEqual(2, observed["distinctInputs"])
        self.assertEqual(2, observed["exactRepeatCalls"])
        self.assertEqual(1, observed["exactRepeatAfterSuccessCalls"])
        self.assertEqual({"read_file": 2}, observed["exactRepeatCallsByName"])
        self.assertEqual({"read_file": 1}, observed["exactRepeatAfterSuccessCallsByName"])

        aggregate = harnessbench.aggregate_content_free_tool_input_reuse([
            {"metrics": {"contentFreeToolInputReuse": observed}},
            {"metrics": {}},
        ])
        self.assertEqual(2, aggregate["runs"])
        self.assertEqual(1, aggregate["reportedRuns"])
        self.assertEqual(1, aggregate["completeRuns"])
        self.assertEqual(2, aggregate["exactRepeatCalls"])
        self.assertEqual(1, aggregate["exactRepeatAfterSuccessCalls"])
        self.assertEqual({"read_file": 2}, aggregate["exactRepeatCallsByName"])

    def test_aggregates_only_available_content_free_timing(self) -> None:
        complete = {
            "scheme": "monotonic-agent-milestones-v1", "clockComplete": True,
            "firstModelOutputMs": 12, "firstModelResponseMs": 20,
            "firstToolStartedMs": None,
            "firstSuccessfulMutationMs": 50,
            "admittedVerificationMs": 80, "runtimeTerminalMs": 100,
            "postAdmissionWasteMs": 20,
            "toolTimingComplete": False,
            "toolExecutionWallMs": None,
            "parallelToolSavedMs": None,
            "maxConcurrentTools": None,
            "agentNonToolWallMs": None,
        }
        partial = {
            **complete, "firstModelOutputMs": 18, "firstModelResponseMs": 40,
            "firstSuccessfulMutationMs": None,
            "admittedVerificationMs": None, "runtimeTerminalMs": 200,
            "postAdmissionWasteMs": None,
        }
        unavailable = {
            "scheme": "monotonic-agent-milestones-v1", "clockComplete": False,
            "firstModelOutputMs": None, "firstModelResponseMs": None,
            "firstSuccessfulMutationMs": None,
            "admittedVerificationMs": None, "runtimeTerminalMs": None,
            "postAdmissionWasteMs": None,
            "firstToolStartedMs": None, "toolTimingComplete": False,
            "toolExecutionWallMs": None, "parallelToolSavedMs": None,
            "maxConcurrentTools": None, "agentNonToolWallMs": None,
        }

        observed = harnessbench.aggregate_content_free_timing([
            {"metrics": {"contentFreeTiming": complete}},
            {"metrics": {"contentFreeTiming": partial}},
            {"metrics": {"contentFreeTiming": unavailable}},
            {"metrics": {}},
        ])

        self.assertEqual(4, observed["runs"])
        self.assertEqual(2, observed["clockCompleteRuns"])
        self.assertEqual(2, observed["firstModelResponseAvailableRuns"])
        self.assertEqual(12, observed["firstModelOutputP50Ms"])
        self.assertEqual(18, observed["firstModelOutputP95Ms"])
        self.assertEqual(20, observed["firstModelResponseP50Ms"])
        self.assertEqual(40, observed["firstModelResponseP95Ms"])
        self.assertEqual(1, observed["admittedVerificationAvailableRuns"])
        self.assertEqual(20, observed["postAdmissionWasteP95Ms"])

    def test_tool_timing_counts_parallel_wall_time_once(self) -> None:
        observed = harnessbench.content_free_timing([
            {"sequence": 1, "type": "run.started", "elapsedMs": 0},
            {"sequence": 2, "type": "tool.started", "elapsedMs": 10,
             "toolCallId": "a", "tool": "read_file"},
            {"sequence": 3, "type": "tool.started", "elapsedMs": 12,
             "toolCallId": "b", "tool": "read_file"},
            {"sequence": 4, "type": "tool.finished", "elapsedMs": 30,
             "toolCallId": "a", "tool": "read_file", "outcome": "SUCCEEDED"},
            {"sequence": 5, "type": "tool.finished", "elapsedMs": 35,
             "toolCallId": "b", "tool": "read_file", "outcome": "SUCCEEDED"},
            {"sequence": 6, "type": "run.completed", "elapsedMs": 40,
             "runtimeTerminalElapsedMs": 40},
        ])

        self.assertTrue(observed["toolTimingComplete"])
        self.assertEqual(10, observed["firstToolStartedMs"])
        self.assertEqual(25, observed["toolExecutionWallMs"])
        self.assertEqual(18, observed["parallelToolSavedMs"])
        self.assertEqual(2, observed["maxConcurrentTools"])
        self.assertEqual(15, observed["agentNonToolWallMs"])
        aggregate = harnessbench.aggregate_content_free_timing([
            {"metrics": {"contentFreeTiming": observed}},
        ])
        self.assertEqual(1, aggregate["toolTimingCompleteRuns"])
        self.assertEqual(2, aggregate["maxConcurrentToolsObserved"])
        self.assertEqual(1, aggregate["parallelToolBenefitRuns"])
        self.assertEqual(18, aggregate["parallelToolSavedTotalMs"])
        self.assertEqual(25, aggregate["toolExecutionWallP95Ms"])
        self.assertEqual(18, aggregate["parallelToolSavedP95Ms"])

    def test_aggregates_authoritative_provider_retry_performance(self) -> None:
        retrying = {
            "reported": True,
            "retryAttempts": 2,
            "retryScheduledAttempts": 2,
            "retryBackoffMs": 750,
            "retryFailureCodes": ["DEEPSEEK_HTTP_429"],
            "firstEventP95Ms": 180,
            "completionP95Ms": 940,
        }
        clean = {
            "reported": True,
            "retryAttempts": 0,
            "retryScheduledAttempts": 0,
            "retryBackoffMs": 0,
            "retryFailureCodes": [],
            "firstEventP95Ms": 120,
            "completionP95Ms": 700,
        }
        harnessbench.validate_provider_performance(retrying, "test")
        observed = harnessbench.aggregate_provider_performance([
            {"metrics": {"providerPerformance": retrying}},
            {"metrics": {"providerPerformance": clean}},
            {"metrics": {}},
        ])

        self.assertEqual(3, observed["runs"])
        self.assertEqual(2, observed["reportedRuns"])
        self.assertEqual(1, observed["retryFreeRuns"])
        self.assertEqual(1, observed["runsWithRetries"])
        self.assertEqual(2, observed["retryAttempts"])
        self.assertEqual(750, observed["retryBackoffMs"])
        self.assertEqual(["DEEPSEEK_HTTP_429"], observed["retryFailureCodes"])
        self.assertEqual(180, observed["maximumFirstEventP95Ms"])
        self.assertEqual(940, observed["maximumCompletionP95Ms"])

        cancelled = {**retrying, "retryAttempts": 0}
        harnessbench.validate_provider_performance(cancelled, "test")
        cancelled_summary = harnessbench.aggregate_provider_performance([
            {"metrics": {"providerPerformance": cancelled}},
        ])
        self.assertEqual(0, cancelled_summary["retryAttempts"])
        self.assertEqual(2, cancelled_summary["retryScheduledAttempts"])
        self.assertEqual(0, cancelled_summary["retryFreeRuns"])
        malformed = {**retrying, "retryAttempts": 3}
        with self.assertRaisesRegex(harnessbench.BenchError, "inconsistent Provider retry"):
            harnessbench.validate_provider_performance(malformed, "test")

    def test_attributes_response_usage_without_reading_tool_content(self) -> None:
        def event(sequence: int, kind: str, **values: object) -> dict[str, object]:
            return {"sequence": sequence, "type": kind, **values}

        observed = harnessbench.content_free_phase_attribution([
            event(1, "model.response", inputTokens=100, outputTokens=10,
                  inputTokensReported=True, outputTokensReported=True),
            event(2, "tool.finished", toolCallId="probe", tool="run_command", outcome="SUCCEEDED"),
            event(3, "model.response", inputTokens=200, outputTokens=20,
                  inputTokensReported=True, outputTokensReported=True),
            event(4, "tool.finished", tool="apply_patch", outcome="KNOWN_FAILURE"),
            event(5, "model.response", inputTokens=300, outputTokens=30,
                  inputTokensReported=True, outputTokensReported=True),
            event(6, "tool.finished", tool="apply_patch", outcome="SUCCEEDED"),
            event(7, "model.response", inputTokens=400, outputTokens=40,
                  inputTokensReported=True, outputTokensReported=True),
            event(8, "tool.finished", toolCallId="failed-check", tool="run_command",
                  outcome="KNOWN_FAILURE"),
            event(9, "model.response", inputTokens=500, outputTokens=50,
                  inputTokensReported=True, outputTokensReported=True),
            event(10, "tool.finished", toolCallId="accepted", tool="run_command", outcome="SUCCEEDED"),
            event(11, "model.response", inputTokens=600, outputTokens=60,
                  inputTokensReported=False, outputTokensReported=True),
            event(12, "run.completed", authoritativeVerification={
                "admitted": True, "relation": "CURRENT", "scopeComplete": True,
                "evidenceComplete": True, "attemptToolCallIds": ["accepted"],
                "admittedToolCallId": "accepted",
            }),
        ])

        self.assertEqual(6, observed["firstSuccessfulMutationSequence"])
        self.assertEqual("apply_patch", observed["firstSuccessfulMutationTool"])
        self.assertEqual(10, observed["admittedVerificationToolFinishedSequence"])
        self.assertTrue(observed["admittedVerificationAvailable"])
        self.assertEqual([10], observed["retainedVerificationAttemptToolFinishedSequences"])
        self.assertEqual(0, observed[
            "retainedVerificationAttemptsAfterMutationBeforeAdmittedVerification"
        ])
        self.assertEqual(0, observed[
            "otherSuccessfulCommandsAfterMutationBeforeAdmittedVerification"
        ])
        phases = observed["phases"]
        self.assertEqual((3, 600, 60), tuple(
            phases["beforeSuccessfulMutation"][key]
            for key in ("responses", "inputTokens", "outputTokens")
        ))
        self.assertEqual(900, phases["afterSuccessfulMutationBeforeAdmittedVerification"]["inputTokens"])
        self.assertEqual(600, phases["afterAdmittedVerification"]["inputTokens"])
        self.assertFalse(phases["afterAdmittedVerification"]["inputTokensReported"])
        self.assertFalse(observed["contentRetained"])

    def test_phase_attribution_preserves_unobserved_boundaries(self) -> None:
        observed = harnessbench.content_free_phase_attribution([
            {"sequence": 1, "type": "model.response", "inputTokens": 7, "outputTokens": 2,
             "inputTokensReported": True, "outputTokensReported": True},
        ])

        self.assertIsNone(observed["firstSuccessfulMutationSequence"])
        self.assertIsNone(observed["firstSuccessfulMutationTool"])
        self.assertIsNone(observed["admittedVerificationToolFinishedSequence"])
        self.assertFalse(observed["admittedVerificationAvailable"])
        self.assertFalse(observed["phases"]["afterSuccessfulMutationBeforeAdmittedVerification"]
                         ["inputTokensReported"])

    def test_edit_file_establishes_the_mutation_boundary(self) -> None:
        observed = harnessbench.content_free_phase_attribution([
            {"sequence": 1, "type": "model.response", "inputTokens": 7, "outputTokens": 2,
             "inputTokensReported": True, "outputTokensReported": True},
            {"sequence": 2, "type": "tool.finished", "tool": "edit_file",
             "outcome": "SUCCEEDED"},
            {"sequence": 3, "type": "model.response", "inputTokens": 11, "outputTokens": 3,
             "inputTokensReported": True, "outputTokensReported": True},
        ])

        self.assertEqual(2, observed["firstSuccessfulMutationSequence"])
        self.assertEqual("edit_file", observed["firstSuccessfulMutationTool"])
        self.assertEqual(7, observed["phases"]["beforeSuccessfulMutation"]["inputTokens"])
        self.assertEqual(
            11,
            observed["phases"]["afterSuccessfulMutationBeforeAdmittedVerification"]["inputTokens"],
        )

    def test_aggregate_upgrades_legacy_apply_patch_attribution(self) -> None:
        current = harnessbench.content_free_phase_attribution([
            {"sequence": 1, "type": "tool.finished", "tool": "apply_patch",
             "outcome": "SUCCEEDED"},
        ])
        legacy = {
            "scheme": "successful-apply-patch-then-admitted-verification-v1",
            "contentRetained": False,
            "firstSuccessfulApplyPatchSequence": 1,
            "admittedVerificationAvailable": False,
            "admittedVerificationToolFinishedSequence": None,
            "retainedVerificationAttemptToolFinishedSequences": [],
            "successfulCommandsAfterPatchBeforeAdmittedVerification": 0,
            "retainedVerificationAttemptsAfterPatchBeforeAdmittedVerification": 0,
            "otherSuccessfulCommandsAfterPatchBeforeAdmittedVerification": 0,
            "phases": {
                "beforeSuccessfulApplyPatch": {
                    "responses": 0, "inputTokens": 0, "outputTokens": 0,
                    "inputTokensReported": False, "outputTokensReported": False,
                },
                "afterSuccessfulApplyPatchBeforeAdmittedVerification": {
                    "responses": 0, "inputTokens": 0, "outputTokens": 0,
                    "inputTokensReported": False, "outputTokensReported": False,
                },
                "afterAdmittedVerification": {
                    "responses": 0, "inputTokens": 0, "outputTokens": 0,
                    "inputTokensReported": False, "outputTokensReported": False,
                },
            },
        }

        observed = harnessbench.aggregate_content_free_phase_attribution([
            {"metrics": {"contentFreePhaseAttribution": legacy}},
            {"metrics": {"contentFreePhaseAttribution": current}},
        ])

        self.assertEqual("successful-mutation-then-admitted-verification-v2", observed["scheme"])
        self.assertEqual(2, observed["runsWithSuccessfulMutationBoundary"])

    def test_separates_retained_verification_attempts_from_other_commands(self) -> None:
        observed = harnessbench.content_free_phase_attribution([
            {"sequence": 1, "type": "tool.finished", "toolCallId": "patch", "tool": "apply_patch",
             "outcome": "SUCCEEDED"},
            {"sequence": 2, "type": "tool.finished", "toolCallId": "probe", "tool": "run_command",
             "outcome": "SUCCEEDED"},
            {"sequence": 3, "type": "tool.finished", "toolCallId": "attempt-one",
             "tool": "run_command", "outcome": "SUCCEEDED"},
            {"sequence": 4, "type": "tool.finished", "toolCallId": "accepted",
             "tool": "run_command", "outcome": "SUCCEEDED"},
            {"sequence": 5, "type": "run.completed", "authoritativeVerification": {
                "admitted": True, "relation": "CURRENT", "scopeComplete": True,
                "evidenceComplete": True,
                "attemptToolCallIds": ["attempt-one", "accepted"],
                "admittedToolCallId": "accepted",
            }},
        ])

        self.assertEqual([3, 4], observed[
            "retainedVerificationAttemptToolFinishedSequences"
        ])
        self.assertEqual(2, observed[
            "successfulCommandsAfterMutationBeforeAdmittedVerification"
        ])
        self.assertEqual(1, observed[
            "retainedVerificationAttemptsAfterMutationBeforeAdmittedVerification"
        ])
        self.assertEqual(1, observed[
            "otherSuccessfulCommandsAfterMutationBeforeAdmittedVerification"
        ])

    def test_aggregates_phase_attribution_without_vacuous_completeness(self) -> None:
        one = harnessbench.content_free_phase_attribution([
            {"sequence": 1, "type": "model.response", "inputTokens": 7, "outputTokens": 2,
             "inputTokensReported": True, "outputTokensReported": True},
            {"sequence": 2, "type": "tool.finished", "tool": "apply_patch", "outcome": "SUCCEEDED"},
            {"sequence": 3, "type": "model.response", "inputTokens": 11, "outputTokens": 3,
             "inputTokensReported": True, "outputTokensReported": True},
        ])
        two = harnessbench.content_free_phase_attribution([
            {"sequence": 1, "type": "model.response", "inputTokens": 13, "outputTokens": 5,
             "inputTokensReported": True, "outputTokensReported": True},
        ])

        observed = harnessbench.aggregate_content_free_phase_attribution([
            {"metrics": {"contentFreePhaseAttribution": one}},
            {"metrics": {"contentFreePhaseAttribution": two}},
        ])

        self.assertEqual(1, observed["runsWithSuccessfulMutationBoundary"])
        self.assertEqual(20, observed["phases"]["beforeSuccessfulMutation"]["inputTokens"])
        self.assertEqual(1, observed["phases"]["afterSuccessfulMutationBeforeAdmittedVerification"]
                         ["runsWithResponses"])
        self.assertEqual(0, observed["phases"]["afterAdmittedVerification"]
                         ["inputTokensReportedRuns"])

    def test_verification_detour_screen_requires_cross_task_repetition(self) -> None:
        def result(task_id: str, other_commands: int) -> dict[str, object]:
            attribution = harnessbench.content_free_phase_attribution([
                {"sequence": 1, "type": "model.response", "inputTokens": 10, "outputTokens": 1,
                 "inputTokensReported": True, "outputTokensReported": True},
                {"sequence": 2, "type": "tool.finished", "toolCallId": "patch", "tool": "apply_patch",
                 "outcome": "SUCCEEDED"},
                {"sequence": 3, "type": "model.response", "inputTokens": 30, "outputTokens": 2,
                 "inputTokensReported": True, "outputTokensReported": True},
                *[
                    {"sequence": 4 + index, "type": "tool.finished", "toolCallId": f"probe-{index}",
                     "tool": "run_command", "outcome": "SUCCEEDED"}
                    for index in range(other_commands)
                ],
                {"sequence": 10, "type": "tool.finished", "toolCallId": "accepted",
                 "tool": "run_command", "outcome": "SUCCEEDED"},
                {"sequence": 11, "type": "run.completed", "authoritativeVerification": {
                    "admitted": True, "relation": "CURRENT", "scopeComplete": True,
                    "evidenceComplete": True, "attemptToolCallIds": ["accepted"],
                    "admittedToolCallId": "accepted",
                }},
            ])
            return {
                "corpus": {"taskId": task_id},
                "metrics": {"contentFreePhaseAttribution": attribution},
            }

        one_task = harnessbench.verification_detour_screen([result("task-one", 3)])
        self.assertFalse(one_task["crossTaskDetourObserved"])
        self.assertFalse(one_task["singleVariableCandidateDesignAllowed"])
        self.assertFalse(one_task["paidHeldOutAllowed"])

        repeated = harnessbench.verification_detour_screen([
            result("task-one", 3), result("task-two", 1),
        ])
        self.assertTrue(repeated["crossTaskDetourObserved"])
        self.assertTrue(repeated["singleVariableCandidateDesignAllowed"])
        self.assertFalse(repeated["productCapabilityPromotionAllowed"])
        self.assertEqual("0.750000", repeated["tasks"][0]["mutationToAdmissionInputShare"])

    def test_verification_detour_screen_rejects_duplicate_tasks(self) -> None:
        attribution = harnessbench.content_free_phase_attribution([])
        duplicate = {
            "corpus": {"taskId": "same-task"},
            "metrics": {"contentFreePhaseAttribution": attribution},
        }
        with self.assertRaisesRegex(harnessbench.BenchError, "duplicate task"):
            harnessbench.verification_detour_screen([duplicate, duplicate])

    def test_verification_detour_screen_accepts_polybench_identity_and_rejects_conflicts(self) -> None:
        attribution = harnessbench.content_free_phase_attribution([])
        polybench = {
            "taskId": "polybench-task",
            "corpus": {"id": "development"},
            "metrics": {"contentFreePhaseAttribution": attribution},
        }

        observed = harnessbench.verification_detour_screen([polybench])
        self.assertEqual("polybench-task", observed["tasks"][0]["taskId"])

        conflicting = {**polybench, "corpus": {"taskId": "other-task"}}
        with self.assertRaisesRegex(harnessbench.BenchError, "conflicting task identities"):
            harnessbench.verification_detour_screen([conflicting])

    def test_accepts_every_product_ablation_variable(self) -> None:
        for variable in ("context-projection", "request-shape", "read-batch", "finalization", "completion"):
            observed = harnessbench.experiment_from_args(argparse.Namespace(
                experiment_id="product-v1", experiment_variable=variable, experiment_arm="candidate-v1",
            ))
            self.assertEqual(variable, observed["variable"])

    def test_aggregates_content_free_context_manifests_per_model_response(self) -> None:
        manifest = {
            "digest": "a" * 64,
            "sources": ["context:repository-instructions", "system-authority", "user-input"],
            "messages": 3,
            "contextMessages": 1,
            "projectionTaggedMessages": 1,
            "toolDefinitions": 5,
        }
        harnessbench.validate_context_manifest(manifest, 2)
        observed = harnessbench.trajectory_metrics([
            {"sequence": 1, "type": "model.response", "inputTokens": 7, "outputTokens": 2,
             "inputTokensReported": True, "outputTokensReported": True, "contextManifest": manifest},
            {"sequence": 2, "type": "usage", "inputTokens": 7, "cachedInputTokens": 0,
             "outputTokens": 2, "reasoningTokens": 0, "cost": "0",
             "inputTokensReported": True, "cachedInputTokensReported": False,
             "outputTokensReported": True, "reasoningTokensReported": False, "costReported": False},
        ])

        self.assertEqual({
            "reportedResponses": 1,
            "modelResponses": 1,
            "complete": True,
            "distinctDigests": 1,
            "sources": ["context:repository-instructions", "system-authority", "user-input"],
            "projectionTaggedMessages": 1,
            "latest": manifest,
        }, observed["contextManifest"])

    def test_rejects_context_manifest_that_cannot_describe_the_admitted_request(self) -> None:
        with self.assertRaisesRegex(harnessbench.BenchError, "inconsistent contextManifest counts"):
            harnessbench.validate_context_manifest({
                "digest": "a" * 64,
                "sources": ["user-input"],
                "messages": 1,
                "contextMessages": 2,
                "projectionTaggedMessages": 0,
                "toolDefinitions": 0,
            }, 3)

    def test_derives_cache_and_per_solved_metrics_only_from_complete_facts(self) -> None:
        observed = harnessbench.aggregate([
            result(True, 100, 75, 20, "0.4", 4),
            result(False, 300, 225, 40, "0.8", 8),
        ])

        self.assertEqual(1, observed["verifiedSuccesses"])
        self.assertEqual(1, observed["productCompletedRuns"])
        self.assertEqual({"synthetic_tool": 12}, observed["toolCallsByName"])
        self.assertEqual({
            "cacheHitRatePercent": "75",
            "inputTokensPerSolved": "400",
            "outputTokensPerSolved": "60",
            "totalTokensPerSolved": "460",
            "costPerSolved": "1.2",
            "toolCallsPerSolved": "12",
            "modelCallsPerSolved": "4",
            "wallClockMsPerSolved": "200",
            "solvedPerHour": "18000",
        }, observed["efficiency"])

    def test_does_not_invent_ratios_when_usage_is_incomplete_or_nothing_was_solved(self) -> None:
        incomplete = result(False, 100, 0, 20, "0", 2)
        incomplete["metrics"]["usage"]["cachedInputTokensReported"] = False
        incomplete["metrics"]["usage"]["costReported"] = False

        observed = harnessbench.aggregate([incomplete])

        self.assertIsNone(observed["efficiency"]["cacheHitRatePercent"])
        self.assertIsNone(observed["efficiency"]["inputTokensPerSolved"])
        self.assertIsNone(observed["efficiency"]["costPerSolved"])
        self.assertIsNone(observed["efficiency"]["toolCallsPerSolved"])
        self.assertIsNone(observed["efficiency"]["wallClockMsPerSolved"])
        self.assertEqual("0", observed["efficiency"]["solvedPerHour"])

    def test_difference_preserves_unknown(self) -> None:
        self.assertEqual("-12.5", harnessbench.decimal_difference("75", "62.5"))
        self.assertIsNone(harnessbench.decimal_difference(None, "62.5"))

    def test_shared_derivation_rejects_impossible_cache_facts(self) -> None:
        with self.assertRaisesRegex(ValueError, "cached input"):
            efficiency_metrics(runs=1, solved=1, input_tokens=10, cached_tokens=11,
                               output_tokens=1, cost=harnessbench.decimal.Decimal("0"), tool_calls=1,
                               model_calls=1, wall_clock_ms=1,
                               input_reported_runs=1, cached_reported_runs=1, output_reported_runs=1,
                               cost_reported_runs=1)

        with self.assertRaisesRegex(ValueError, "wall clock"):
            efficiency_metrics(runs=1, solved=1, input_tokens=10, cached_tokens=0,
                               output_tokens=1, cost=harnessbench.decimal.Decimal("0"), tool_calls=1,
                               model_calls=1, wall_clock_ms=-1, input_reported_runs=1, cached_reported_runs=1,
                               output_reported_runs=1, cost_reported_runs=1)

    def test_cost_derivation_preserves_values_beyond_default_decimal_precision(self) -> None:
        exact = "9" * 300 + ".123456"
        observed = efficiency_metrics(runs=1, solved=1, input_tokens=1, cached_tokens=0,
                                      output_tokens=1, cost=harnessbench.decimal.Decimal(exact), tool_calls=1,
                                      model_calls=1, wall_clock_ms=1,
                                      input_reported_runs=1, cached_reported_runs=1, output_reported_runs=1,
                                      cost_reported_runs=1)

        self.assertEqual(exact, observed["costPerSolved"])
        summed = decimal_sum([
            harnessbench.decimal.Decimal("1" + "0" * 300 + ".123456"),
            harnessbench.decimal.Decimal("0.876544"),
        ])
        self.assertEqual("1" + "0" * 299 + "1.000000", format(summed, "f"))


def result(success: bool, input_tokens: int, cached_tokens: int, output_tokens: int,
           cost: str, tool_calls: int) -> dict[str, object]:
    return {
        "verifiedTaskSuccess": success,
        "productCompleted": success,
        "agentDurationMs": 100,
        "agentDurationSource": "adapter-process-fallback",
        "durationMs": 100,
        "metrics": {
            "modelCalls": 2,
            "toolCalls": tool_calls,
            "toolCallsByName": {"synthetic_tool": tool_calls},
            "failedToolCalls": 0,
            "unknownOperations": 0,
            "manualInterventions": 0,
            "usage": {
                "inputTokens": input_tokens,
                "cachedInputTokens": cached_tokens,
                "outputTokens": output_tokens,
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
            "lineChanges": {"added": 0, "deleted": 0},
        },
    }


if __name__ == "__main__":
    unittest.main()
