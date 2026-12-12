"""Synthetic control-plane recovery oracles; no Provider, OCI or paired run executes."""

from __future__ import annotations

import argparse
import contextlib
import copy
import hashlib
import io
import tempfile
import unittest
from pathlib import Path

import deepseek_pair as pair


class DeepSeekPairRecoveryTest(unittest.TestCase):
    def test_complete_subset_is_retained_as_observation_without_quality_authority(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            plan = self.plan(["complete-task", "unsettled-task"])
            self.write_run(root, plan, ["complete-task"])
            retained = self.identities(root)

            self.assertEqual(0, self.recover(root, ["complete-task"]))

            observed = pair.load_json(root / "recovered.json")
            self.assertEqual("compileflow.deepseek-pair-recovery-observation", observed["kind"])
            self.assertEqual(["complete-task"], observed["plan"]["manifest"]["tasks"])
            self.assertEqual(["complete-task", "unsettled-task"],
                             observed["plan"]["recovery"]["sourcePlannedTasks"])
            self.assertEqual(["unsettled-task"],
                             observed["plan"]["recovery"]["rejectedOrIncompleteTasksNotReclassified"])
            self.assertFalse(observed["admission"]["qualityEvidenceAdmissible"])
            self.assertFalse(observed["admission"]["promotionEligible"])
            self.assertEqual(1, observed["comparison"]["pairedRuns"])
            self.assertEqual(retained, {name: digest for name, digest in self.identities(root).items()
                                       if name != "recovered.json"})
            with self.assertRaises(pair.PairError):
                pair.product_ablation_quality(observed, "development")

            # Re-labelling the observation cannot bypass the original frozen-cohort guard.
            relabelled = copy.deepcopy(observed)
            relabelled["kind"] = "compileflow.deepseek-pair-result"
            with self.assertRaisesRegex(pair.PairError, "frozen task cohort"):
                pair.product_ablation_quality(relabelled, "development")

    def test_complete_cohort_remains_ordinary_nonwinning_pair_evidence(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.write_run(root, self.plan(["complete-task"]), ["complete-task"])

            self.assertEqual(0, self.recover(root, ["complete-task"]))

            observed = pair.load_json(root / "recovered.json")
            self.assertEqual("compileflow.deepseek-pair-result", observed["kind"])
            quality = pair.product_ablation_quality(observed, "development")
            self.assertEqual(1, quality["runs"])
            self.assertEqual(0, quality["wins"])
            self.assertFalse(quality["observedQualityPassed"])
            self.assertFalse(quality["passed"])

    def test_missing_pair_arm_creates_no_recovered_evidence(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.write_run(root, self.plan(["complete-task"]), ["complete-task"])
            (root / "candidate" / "complete-task" / "trial.json").unlink()
            retained = self.identities(root)

            with self.assertRaisesRegex(pair.PairError, "required regular file"):
                self.recover(root, ["complete-task"])

            self.assertEqual(retained, self.identities(root))
            self.assertFalse((root / "recovered.json").exists())

    def test_raw_success_cannot_override_product_verification_or_intervention(self):
        for key in ("productCompleted", "behaviorResolved", "unknownOperations", "manualInterventions"):
            with self.subTest(key=key), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                self.write_run(root, self.plan(["complete-task"]), ["complete-task"])
                trial = root / "candidate" / "complete-task" / "trial.json"
                row = pair.load_json(trial)
                if key in row:
                    row[key] = False
                else:
                    row["metrics"][key] = 1
                trial.write_bytes(pair.canonical(row))
                with self.assertRaisesRegex(pair.PairError, "success conflicts"):
                    self.recover(root, ["complete-task"])
                self.assertFalse((root / "recovered.json").exists())

    def test_unknown_fact_is_preserved_without_success_or_retry_authority(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            plan = self.plan(["observed-task", "unsettled-task"])
            self.write_run(root, plan, ["observed-task"], candidate_unknown=True)

            self.assertEqual(0, self.recover(root, ["observed-task"]))

            observed = pair.load_json(root / "recovered.json")
            self.assertEqual("compileflow.deepseek-pair-recovery-observation", observed["kind"])
            candidate = observed["comparison"]["candidate"]
            self.assertEqual(1, candidate["unknownOperations"])
            self.assertEqual(0, candidate["verifiedSuccesses"])
            self.assertFalse(observed["comparison"]["pairs"][0]["candidateSuccess"])
            self.assertFalse(observed["admission"]["qualityEvidenceAdmissible"])
            self.assertFalse(observed["admission"]["promotionEligible"])
            self.assertFalse(observed["admission"]["rerunForSelectionAllowed"])

    def test_existing_recovery_file_is_not_overwritten(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.write_run(root, self.plan(["complete-task"]), ["complete-task"])
            target = root / "recovered.json"
            target.write_bytes(b"retained exact prior evidence\n")

            with self.assertRaisesRegex(pair.PairError, "refusing overwrite"):
                self.recover(root, ["complete-task"])

            self.assertEqual(b"retained exact prior evidence\n", target.read_bytes())

    @staticmethod
    def recover(root: Path, tasks: list[str]) -> int:
        arguments = argparse.Namespace(run_directory=str(root), task=tasks,
                                       purpose="development", output=str(root / "recovered.json"))
        with contextlib.redirect_stdout(io.StringIO()):
            return pair.recover_reasoning_polybench(arguments)

    @staticmethod
    def identities(root: Path) -> dict[str, str]:
        return {str(path.relative_to(root)): hashlib.sha256(path.read_bytes()).hexdigest()
                for path in root.rglob("*") if path.is_file()}

    @staticmethod
    def plan(tasks: list[str]) -> dict:
        arms = {}
        for arm, effort in (("baseline", "high"), ("candidate", "max")):
            arms[arm] = {
                "harness": "longo-app-protocol", "revision": "synthetic-product-v1",
                "variant": "java-authoritative-code-product",
                "adapterArgvSha256": "1" * 64, "adapterInputsSha256": "2" * 64,
                "adapterExecutableSha256": "3" * 64, "adapterBundleSha256": "4" * 64,
                "experiment": {"id": "synthetic-reasoning", "variable": "reasoning-effort", "arm": effort},
            }
        return {
            "schemaVersion": 1, "kind": "compileflow.deepseek-pair-plan", "pairKind": "product-ablation",
            "generatedAt": "2026-10-28T00:00:00Z",
            "manifest": {"corpusId": "synthetic-development", "purpose": "development",
                         "materializedMetadataSha256": "5" * 64, "tasks": tasks},
            "modelProfile": {
                "provider": "deepseek", "model": "deepseek-v4-flash", "reasoningEffort": "varied",
                "reasoningEffortByArm": {"baseline": "high", "candidate": "max"},
                "providerFingerprintByArm": {"baseline": "synthetic:high", "candidate": "synthetic:max"},
                "providerFingerprint": "synthetic:high-vs-max", "maxOutputTokens": 8192,
                "providerSeedSupported": False,
            },
            "execution": {
                "seedLabel": 0, "executionProfile": "polybench-unattended", "networkPolicy": "none",
                "toolchainFingerprint": "synthetic-tools", "resources": {"cpus": "4", "memory": "12g", "pids": 2048},
                "providerBoundaryMeter": {"enabled": False},
                "armOrderByTask": {task: ["baseline", "candidate"] for task in tasks},
                "offlineAdmission": {
                    "evidence": "longo-polybench-offline-admission-v2", "modelResults": 0,
                    "admissionRevision": "6" * 64, "runtimeSha256": "7" * 64, "admissionSha256": "8" * 64,
                    "tasks": [{"taskId": task, "offlineEnvelopeSha256": "9" * 64,
                               "preparationSha256": "a" * 64, "verificationSha256": "b" * 64} for task in tasks],
                },
            },
            "arms": arms,
        }

    @classmethod
    def write_run(cls, root: Path, plan: dict, completed_tasks: list[str],
                  candidate_unknown: bool = False) -> None:
        (root / "plan.json").write_bytes(pair.canonical(plan) + b"\n")
        for task in completed_tasks:
            for arm in ("baseline", "candidate"):
                cls.write_trial(root, plan, arm, task, candidate_unknown and arm == "candidate")

    @staticmethod
    def write_trial(root: Path, plan: dict, arm: str, task: str, unknown: bool) -> None:
        trial_root = root / arm / task
        trial_root.mkdir(parents=True)
        resources = plan["execution"]["resources"]
        receipt = trial_root / "preparation/agent-artifacts/execution-control/oci-resource-profile.json"
        receipt.parent.mkdir(parents=True)
        receipt.write_bytes(pair.canonical({
            "schemaVersion": 1, "containerId": "c" * 64, "resources": resources,
            "ociArguments": ["--pids-limit=2048", "--memory=12g", "--cpus=4"],
        }) + b"\n")
        facts = plan["arms"][arm]
        profile = {"provider": "deepseek", "model": "deepseek-v4-flash",
                   "reasoningEffort": plan["modelProfile"]["reasoningEffortByArm"][arm]}
        trajectory = [{"type": "run.started", "modelProfile": profile},
                      {"type": "run.failed" if unknown else "run.completed",
                       **({"reasonCode": "operation.unknown"} if unknown else {})}]
        (trial_root / "trajectory.jsonl").write_bytes(
            b"".join(pair.canonical(event) + b"\n" for event in trajectory))
        environment = sorted(["DEEPSEEK_API_KEY", "LONGO_DEEPSEEK_REASONING_EFFORT",
                              "LONGO_MAX_OUTPUT_TOKENS"])
        fingerprint = plan["modelProfile"]["providerFingerprintByArm"][arm]
        identity = {
            "schemaVersion": 1, "corpusId": plan["manifest"]["corpusId"], "taskId": task,
            "metadataSha256": plan["manifest"]["materializedMetadataSha256"],
            "taskContractSha256": "d" * 64, "promptSha256": "e" * 64,
            "image": "example.invalid/fixture@sha256:" + "f" * 64, "platform": "linux/amd64",
            "containerWorkspacePath": "/testbed", "model": profile["model"], "providerFingerprint": fingerprint,
            "seed": 0, "executionProfile": "polybench-unattended", "networkPolicy": "none",
            "modelExecutionDeclared": True, "allowedEnvironmentNames": environment,
            "harness": facts["harness"], "harnessRevision": facts["revision"], "variant": facts["variant"],
            "adapterCommandTemplateSha256": facts["adapterArgvSha256"],
            "adapterProgramSha256": facts["adapterExecutableSha256"], "adapterInputsSha256": facts["adapterInputsSha256"],
            "experiment": facts["experiment"], "budgets": resources,
        }
        trial = {
            "schemaVersion": 1, "trial": "longo-polybench-product-v1", "taskId": task,
            "settled": True, "infrastructureFailure": "", "modelResults": 1,
            "agentDurationMs": 900, "agentDurationSource": "trajectory-runtime-terminal", "durationMs": 1000,
            "productCompleted": not unknown, "behaviorResolved": not unknown, "verifiedTaskSuccess": not unknown,
            "harness": {"id": facts["harness"], "revision": facts["revision"], "variant": facts["variant"],
                        "experiment": facts["experiment"]},
            "model": {"id": profile["model"], "providerFingerprint": fingerprint, "evidenceAccepted": True},
            "allowedEnvironmentNames": environment, "comparisonInput": identity,
            "comparisonFingerprint": pair.sha256_json(identity),
            "agentResourceReceipt": {"status": "APPLIED", "resources": resources,
                                     "receiptSha256": pair.sha256_file(receipt)},
            "metrics": {
                "modelCalls": 1, "toolCalls": 2, "toolCallsByName": {"read_file": 1, "run_command": 1},
                "failedToolCalls": 0, "unknownOperations": int(unknown), "manualInterventions": 0,
                "usage": {"inputTokens": 100, "cachedInputTokens": 0, "outputTokens": 20, "reasoningTokens": 10,
                          "cost": "0", "complete": False, "inputTokensReported": True,
                          "cachedInputTokensReported": False, "outputTokensReported": True,
                          "reasoningTokensReported": True, "costReported": False},
                "contentFreeTiming": {
                    "scheme": "monotonic-agent-milestones-v1", "clockComplete": True,
                    "firstModelOutputMs": 40, "firstModelResponseMs": 100, "firstSuccessfulMutationMs": 400,
                    "admittedVerificationMs": 800, "runtimeTerminalMs": 900, "postAdmissionWasteMs": 100,
                },
                "providerPerformance": {"reported": True, "retryAttempts": 0, "retryScheduledAttempts": 0,
                                        "retryBackoffMs": 0, "retryFailureCodes": [],
                                        "firstEventP95Ms": 120, "completionP95Ms": 700},
            },
            "candidate": {"paths": ["src/main/java/Fixture.java"], "hiddenTestOverlap": [], "pathPolicyPassed": True},
            "verification": {"resolved": not unknown},
            "adapter": {"exitCode": 0, "timedOut": False, "startError": None},
        }
        (trial_root / "trial.json").write_bytes(pair.canonical(trial) + b"\n")


if __name__ == "__main__":
    unittest.main()
