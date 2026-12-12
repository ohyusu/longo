"""Exercise the real admission CLI with synthetic, complete retained evidence.

No OCI process, repository command, model, provider or network call creates this
fixture.  Persisted runtime and test records are literal synthetic carriers.
"""
from __future__ import annotations

import base64
from contextlib import redirect_stderr, redirect_stdout
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

import polybench_evaluator as evaluator
import polybench_offline_admission as admission
from polybench_hydration_artifact import HOST_STORAGE_COPY_MARGIN
from polybench_offline_envelope import PROBE_PATCH, readiness
from polybench_workspace import snapshot_workspace
from process_lifecycle import source_revision

OWNER = Path(__file__).with_name("polybench_offline_admission.py")
SOURCE_OVERRIDE: str | None = None
OBSERVATIONS: list[dict] = []
TASK = "example__project-1"
F2P = ["fixture.Case.first", "fixture.Case.second"]
P2P = ["fixture.Case.stable"]
LIMITS = {"cpus": "2.5", "memory": "1536m", "pids": 384}


def write_json(path: Path, value: dict) -> str:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return evaluator.sha256_file(path)


def command(stdout: str, exit_code: int = 0) -> dict:
    return {
        "stdoutTail": stdout, "stderrTail": "",
        "stdoutBytes": len(stdout.encode()), "stderrBytes": 0,
        "stdoutUtf8Valid": True, "stderrUtf8Valid": True,
        "exitCode": exit_code, "startError": None, "timedOut": False,
    }


def fixture(root: Path, outcomes: dict[str, str], fabricate_pass: bool = False) -> dict:
    materialized, raw = root / "materialized", root / "raw"
    metadata = {
        "schemaVersion": 1, "corpusId": "synthetic-offline-observation-regression",
        "purpose": "development",
        "source": {
            "dataset": evaluator.UPSTREAM_DATASET, "url": evaluator.UPSTREAM_DATASET_URL,
            "sha256": "0" * 64, "bytes": 1, "license": "MIT",
        },
        "evaluator": {
            "repository": evaluator.UPSTREAM_EVALUATOR,
            "revision": evaluator.UPSTREAM_EVALUATOR_REVISION,
            "registryPrefix": evaluator.UPSTREAM_REGISTRY_PREFIX,
            "imageTag": "v1.1", "architecture": "linux/amd64",
        },
        "selection": {
            "taskCount": 1, "repositoryCount": 1, "categories": {"Bug Fix": 1},
            "selectedRecordsSha256": "3" * 64,
        },
        "contamination": {
            "origin": "synthetic-conformance-fixture", "trainingRisk": "none",
            "benchmarkEligible": False, "notes": "No real task or execution evidence.",
        },
        "goldPatchIncluded": False,
    }
    contract = {
        "id": TASK, "repository": "example/project", "baseCommit": "1" * 40,
        "pullNumber": 1, "createdAt": "2026-11-18T00:00:00Z", "category": "Bug Fix",
        "testPatch": "diff --git a/Test.java b/Test.java\n--- a/Test.java\n+++ b/Test.java\n",
        "dockerfile": "FROM scratch", "testCommand": "mvn test",
        "failToPass": F2P, "passToPass": P2P,
        "image": evaluator.UPSTREAM_REGISTRY_PREFIX + TASK + "@sha256:" + "2" * 64,
    }
    metadata_sha = write_json(materialized / "metadata.json", metadata)
    contract_sha = write_json(materialized / "verifier" / (TASK + ".json"), contract)
    prompts = materialized / "prompts"
    prompts.mkdir()
    (prompts / (TASK + ".md")).write_text("Synthetic observation contract.\n", encoding="utf-8")
    corpus = {
        "id": metadata["corpusId"], "metadataSha256": metadata_sha,
        "sourceSha256": metadata["source"]["sha256"],
        "selectedRecordsSha256": metadata["selection"]["selectedRecordsSha256"],
        "taskContractSha256": contract_sha,
    }
    common = {
        "schemaVersion": 1, "taskId": TASK, "repository": contract["repository"],
        "baseCommit": contract["baseCommit"], "image": contract["image"],
        "platform": "linux/amd64", "corpus": corpus,
    }
    version_text = '{"Version":"literal-synthetic-fixture"}'
    runtime = {
        "path": "/synthetic-offline-fixture/podman", "sha256": "4" * 64,
        "family": "podman", "controlEnvironmentNames": [],
        "engineVersion": {
            "sha256": evaluator.sha256_bytes(version_text.encode()),
            "command": command(version_text),
        },
    }
    policy = {
        "applied": True, "settingsSha256": evaluator.sha256_bytes(evaluator.FROZEN_MAVEN_SETTINGS),
        "releaseUpdatePolicy": "never", "pluginReleaseUpdatePolicy": "never",
        "checksumPolicy": "fail", "network": "none",
    }
    preparation_root = raw / "preparation"
    workspace = preparation_root / "workspace"
    (workspace / ".git").mkdir(parents=True)
    (workspace / ".git" / "HEAD").write_text("ref: refs/heads/fixture\n", encoding="utf-8")
    (workspace / "README.md").write_text("Synthetic retained workspace.\n", encoding="utf-8")
    execution_home = preparation_root / "agent-artifacts" / "execution-home"
    (execution_home / ".m2").mkdir(parents=True)
    (execution_home / ".m2" / "settings.xml").write_bytes(evaluator.FROZEN_MAVEN_SETTINGS)
    workspace_sha, workspace_files, workspace_bytes = snapshot_workspace(workspace)
    home_sha, home_files, home_bytes = snapshot_workspace(execution_home, allow_symlinks=False)
    required_free = workspace_bytes + home_bytes + HOST_STORAGE_COPY_MARGIN
    preparation = {
        **common, "preparer": "longo-polybench-workspace-v1",
        "preparerRevision": source_revision(OWNER.with_name("polybench_workspace.py")),
        "prepared": True, "settled": True, "cleanupVerified": True,
        "containerCreated": True, "infrastructureFailure": "",
        "taskSuccessEvaluated": False, "modelResults": 0,
        "mavenCachePolicy": policy, "dependencyHydration": None, "runtime": runtime,
        "workspace": {
            "relativePath": "workspace", "treeSha256": workspace_sha,
            "files": workspace_files, "bytes": workspace_bytes,
            "imagePreflightBytes": workspace_bytes,
        },
        "commandHome": {
            "relativePath": "agent-artifacts/execution-home", "treeSha256": home_sha,
            "files": home_files, "bytes": home_bytes, "imagePreflightBytes": home_bytes,
            "mavenSettingsRelativePath": "agent-artifacts/execution-home/.m2/settings.xml",
            "mavenSettingsSha256": evaluator.sha256_bytes(evaluator.FROZEN_MAVEN_SETTINGS),
        },
        "hostStorage": {
            "copyMarginBytes": HOST_STORAGE_COPY_MARGIN, "initialFreeBytes": required_free,
            "requiredPreCopyFreeBytes": required_free, "preCopyFreeBytes": required_free,
        },
    }
    preparation_sha = write_json(preparation_root / "preparation.json", preparation)
    cases = []
    for name, outcome in outcomes.items():
        child = {"pass": "", "fail": "<failure/>", "skip": "<skipped/>"}[outcome]
        cases.append('<testcase classname="fixture.Case" name="' + name + '">' + child + "</testcase>")
    document = ("<testsuite>" + "".join(cases) + "</testsuite>").encode()
    passed = sorted("fixture.Case." + name for name, outcome in outcomes.items() if outcome == "pass")
    failed = sorted("fixture.Case." + name for name, outcome in outcomes.items() if outcome == "fail")
    if fabricate_pass:
        passed = sorted(passed + ["fixture.Case.second"])
    verification = {
        **common, "evaluator": "longo-polybench-oci-v1",
        "evaluatorRevision": evaluator.evaluator_revision(),
        "settled": True, "cleanupVerified": True, "infrastructureFailure": "",
        "isolation": {"resourceLimits": dict(LIMITS)},
        "testPatchApplied": True, "candidatePatchApplied": True, "resolved": False,
        "unresolvedReason": "fail-to-pass-missing",
        "candidatePatchSha256": evaluator.sha256_bytes(PROBE_PATCH),
        "upstreamEvaluator": {
            "repository": evaluator.UPSTREAM_EVALUATOR,
            "revision": evaluator.UPSTREAM_EVALUATOR_REVISION,
        },
        "mavenCachePolicy": policy, "dependencyHydration": None, "runtime": runtime,
        "testRun": command("Literal synthetic Maven test output.\n", 1),
        "testEvidence": {
            "buildFailure": False, "buildFailureKind": "none",
            "xmlComplete": True, "xmlReason": "", "xmlFiles": 1, "parsedXmlFiles": 1,
            "xmlBytes": len(document),
            "reports": [{
                "path": "/testbed/target/surefire-reports/TEST-fixture.xml",
                "bytes": len(document), "sha256": evaluator.sha256_bytes(document),
                "base64": base64.b64encode(document).decode("ascii"),
            }],
            "passedTests": passed, "failedTests": failed,
            "missingFailToPass": sorted(set(F2P) - set(passed)),
            "failedPassToPass": sorted(set(P2P) - set(passed)),
        },
    }
    verification_sha = write_json(raw / "verification.json", verification)
    (raw / "candidate-probe.patch").write_bytes(PROBE_PATCH)
    classification = {
        name: True for name in (
            "taskImageExecutionAttempted", "preparationReady", "frozenMavenCachePolicyReady",
            "verificationPerformed", "verificationSettled", "testEvidenceReady",
            "baselineContractHealthy", "offlineEnvelopeReady", "modelTrialEligible",
        )
    }
    classification.update({
        name: False for name in (
            "baselineCompileGapObserved", "referenceVerificationPerformed",
            "referenceVerificationSettled", "referenceTestEvidenceReady",
            "referenceContractHealthy", "taskSuccessEvaluated",
        )
    })
    classification.update({"contractEvidenceMode": "baseline-failing-tests", "modelResults": 0})
    summary = {
        **common, "probe": "longo-polybench-offline-envelope-v1",
        "probeRevision": evaluator.sha256_file(OWNER.with_name("polybench_offline_envelope.py")),
        "notReadyReason": "", "classification": classification, "runtime": runtime,
        "probeCandidate": {
            "relativePath": "candidate-probe.patch", "sha256": evaluator.sha256_bytes(PROBE_PATCH),
            "modelGenerated": False, "testBehaviorChangeExpected": False,
        },
        "preparation": {"relativePath": "preparation/preparation.json", "sha256": preparation_sha},
        "verification": {"relativePath": "verification.json", "sha256": verification_sha},
        "referenceCandidate": None, "referenceVerification": None,
        "baselineContract": {
            "expectedFailToPass": F2P, "expectedPassToPass": P2P,
            "observedFailingFailToPass": sorted(set(F2P) & set(failed)),
            "observedPassingFailToPass": sorted(set(F2P) & set(passed)),
            "observedPassingPassToPass": sorted(set(P2P) & set(passed)),
            "observedFailingPassToPass": sorted(set(P2P) & set(failed)),
            # Intentionally claim complete coverage: the CLI must check retained XML.
            "unobservedExpectedTests": [],
        },
    }
    evidence = raw / "offline-envelope.json"
    write_json(evidence, summary)
    producer, reason = readiness(preparation, verification, contract)
    return {
        "materialized": materialized, "raw": raw, "evidence": evidence,
        "producer_ready": producer["offlineEnvelopeReady"], "producer_reason": reason,
    }


class OfflineTestObservationTest(unittest.TestCase):
    def exercise(self, outcomes: dict[str, str], expected_exit: int, *,
                 missing_f2p: bool = False, fabricate_pass: bool = False) -> None:
        with tempfile.TemporaryDirectory(prefix="longo-offline-observation-") as directory:
            root = Path(directory)
            inputs = fixture(root, outcomes, fabricate_pass)
            paths = sorted(path for path in root.rglob("*") if path.is_file())
            before = {str(path.relative_to(root)): evaluator.sha256_file(path) for path in paths}
            output = root / "admission.json"
            argv = [str(OWNER), "--materialized", str(inputs["materialized"]),
                    "--evidence", str(inputs["evidence"]), "--output", str(output)]
            stdout, stderr = io.StringIO(), io.StringIO()
            source = OWNER.read_text(encoding="utf-8") if SOURCE_OVERRIDE is None else SOURCE_OVERRIDE
            with patch.object(sys, "argv", argv), redirect_stdout(stdout), redirect_stderr(stderr):
                with self.assertRaises(SystemExit) as ended:
                    exec(compile(source, str(OWNER), "exec"), {"__name__": "__main__", "__file__": str(OWNER)})
            after = {str(path.relative_to(root)): evaluator.sha256_file(path) for path in paths}
            result = json.loads(output.read_text()) if output.exists() else None
            OBSERVATIONS.append({
                "case": self.id(), "exit_code": ended.exception.code,
                "stderr": stderr.getvalue(), "output_exists": output.exists(),
                "result": result, "producer_ready": inputs["producer_ready"],
                "producer_reason": inputs["producer_reason"],
                "fixture_sha256_before": before, "fixture_sha256_after": after,
            })
            self.assertEqual(before, after, "admission mutated retained input bytes")
            if missing_f2p:
                self.assertFalse(inputs["producer_ready"])
                self.assertEqual("expected-tests-unobserved", inputs["producer_reason"])
            self.assertEqual(expected_exit, ended.exception.code, stderr.getvalue())
            if expected_exit == 0:
                self.assertEqual("", stderr.getvalue())
                self.assertTrue(inputs["producer_ready"])
                self.assertTrue(result["allInputsFullyReverified"])
                self.assertEqual(LIMITS, result["tasks"][0]["resourceLimits"])
                self.assertEqual(1, result["counts"]["reverifiedEnvelopeTasks"])
                self.assertEqual(0, result["counts"]["officialImagesExecutedWithRealEngine"])
                self.assertEqual("UNVERIFIED", result["realEngineExecutionProvenance"])
                self.assertEqual(0, result["counts"]["admittedTasks"])
                self.assertEqual(0, result["modelResults"])
                self.assertFalse(result["allModelTrialEligible"])
            else:
                self.assertFalse(output.exists())
                self.assertTrue(stderr.getvalue().startswith("polybench-offline-admission:"))
                if missing_f2p:
                    self.assertIn("unobserved expected tests", stderr.getvalue())

    def test_accepts_complete_mixed_f2p_baseline(self) -> None:
        self.exercise({"first": "fail", "second": "pass", "stable": "pass"}, 0)

    def test_accepts_complete_all_f2p_failed_baseline(self) -> None:
        self.exercise({"first": "fail", "second": "fail", "stable": "pass"}, 0)

    def test_limits_must_come_from_a_complete_valid_verifier_receipt(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            inputs = fixture(Path(directory), {"first": "fail", "second": "fail", "stable": "pass"})
            evidence = inputs["evidence"]
            verification_path = inputs["raw"] / "verification.json"
            record = json.loads(verification_path.read_text())
            summary = json.loads(evidence.read_text())
            summary["resourceLimits"] = LIMITS
            for limits in (
                None,
                {"memory": "1536m", "pids": 384},
                {**LIMITS, "pids": True},
                {**LIMITS, "memory": "0m"},
            ):
                with self.subTest(limits=limits):
                    record["isolation"] = {"resourceLimits": limits} if limits is not None else {}
                    summary["verification"]["sha256"] = write_json(verification_path, record)
                    write_json(evidence, summary)
                    with self.assertRaises(evaluator.EvaluationError):
                        admission._admit(inputs["materialized"], evidence)

    def test_reference_uses_same_verified_limits_as_the_pristine_compile_gap(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            inputs = fixture(Path(directory), {"first": "pass", "second": "pass", "stable": "pass"})
            raw, evidence = inputs["raw"], inputs["evidence"]
            baseline_path, reference_path = raw / "verification.json", raw / "reference-verification.json"
            baseline = json.loads(baseline_path.read_text())
            reference = dict(baseline, resolved=True, unresolvedReason="", candidatePatchSha256="f" * 64,
                             testRun=command("Resolved synthetic reference."))
            baseline["unresolvedReason"] = "compilation-failure"
            baseline["testEvidence"] = {
                "buildFailure": True, "buildFailureKind": "compilation-failure",
                "xmlComplete": True, "xmlReason": "", "xmlFiles": 0, "xmlBytes": 0, "parsedXmlFiles": 0,
                "reports": [], "passedTests": [], "failedTests": [], "missingFailToPass": F2P, "failedPassToPass": [],
            }
            summary = json.loads(evidence.read_text())
            summary["verification"]["sha256"] = write_json(baseline_path, baseline)
            preparation = json.loads((raw / "preparation/preparation.json").read_text())
            contract = {"failToPass": F2P, "passToPass": P2P}
            summary["classification"], summary["notReadyReason"] = readiness(preparation, baseline, contract, reference)
            for field in ("observedFailingFailToPass", "observedPassingFailToPass", "observedPassingPassToPass"):
                summary["baselineContract"][field] = []
            summary["baselineContract"]["unobservedExpectedTests"] = sorted(F2P + P2P)
            identity = {"sha256": reference["candidatePatchSha256"], "bytes": 10, "source": "synthetic"}
            summary["referenceCandidate"] = {**identity, "modelGenerated": False, "patchRetained": False}
            with patch.object(admission, "reference_identity", return_value=identity):
                for isolation in ({"resourceLimits": LIMITS}, {"resourceLimits": {**LIMITS, "memory": "12g"}}, {}):
                    with self.subTest(isolation=isolation):
                        reference["isolation"] = isolation
                        summary["referenceVerification"] = {
                            "relativePath": reference_path.name, "sha256": write_json(reference_path, reference),
                        }
                        write_json(evidence, summary)
                        if isolation.get("resourceLimits") == LIMITS:
                            task, _ = admission._admit(inputs["materialized"], evidence)
                            self.assertEqual(LIMITS, task["resourceLimits"])
                        else:
                            with self.assertRaisesRegex(evaluator.EvaluationError, "(?i)resource"):
                                admission._admit(inputs["materialized"], evidence)

    def test_rejects_absent_f2p_despite_complete_summary(self) -> None:
        self.exercise({"first": "fail", "stable": "pass"}, 2, missing_f2p=True)

    def test_rejects_skipped_f2p_despite_complete_summary(self) -> None:
        self.exercise({"first": "fail", "second": "skip", "stable": "pass"}, 2, missing_f2p=True)

    def test_rejects_missing_p2p(self) -> None:
        self.exercise({"first": "fail", "second": "pass"}, 2)

    def test_rejects_failed_p2p(self) -> None:
        self.exercise({"first": "fail", "second": "pass", "stable": "fail"}, 2)

    def test_rejects_baseline_with_all_f2p_already_passing(self) -> None:
        self.exercise({"first": "pass", "second": "pass", "stable": "pass"}, 2)

    def test_rejects_passed_summary_without_matching_xml(self) -> None:
        self.exercise({"first": "fail", "stable": "pass"}, 2, fabricate_pass=True)


if __name__ == "__main__":
    unittest.main()
