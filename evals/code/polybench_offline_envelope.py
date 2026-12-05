#!/usr/bin/env python3
"""Prove one frozen PolyBench task is evaluable offline before model execution."""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import tempfile
import time
from argparse import Namespace
from pathlib import Path
from typing import Any

from polybench_evaluator import (
    EvaluationError,
    FROZEN_MAVEN_SETTINGS,
    FROZEN_HYDRATED_MAVEN_SETTINGS,
    evaluate,
    load_contract,
    runtime_path,
    sha256_bytes,
    sha256_file,
    utc_now,
    validate_resource_limits,
    validate_timeout,
    write_result,
)
from polybench_workspace import prepare
from polybench_reference import extract_reference_patch


PROBE_FILE = ".compileflow-offline-envelope-probe"
PROBE_PATCH = (
    f"diff --git a/{PROBE_FILE} b/{PROBE_FILE}\n"
    "new file mode 100644\n"
    "--- /dev/null\n"
    f"+++ b/{PROBE_FILE}\n"
    "@@ -0,0 +1 @@\n"
    "+compileflow offline envelope probe v1\n"
).encode("utf-8")


def inside(path: Path, root: Path) -> bool:
    try:
        path.relative_to(root)
        return True
    except ValueError:
        return False


def result_digest(path: Path) -> str:
    return sha256_file(path) if path.is_file() else ""


def readiness(
    preparation: dict[str, Any],
    verification: dict[str, Any] | None,
    contract: dict[str, Any],
    reference_verification: dict[str, Any] | None = None,
) -> tuple[dict[str, Any], str]:
    preparation_policy = preparation.get("mavenCachePolicy")
    preparation_policy = (
        preparation_policy if isinstance(preparation_policy, dict) else {}
    )
    preparation_settings = (
        FROZEN_HYDRATED_MAVEN_SETTINGS
        if preparation_policy.get("dependencyHydrationSha256")
        else FROZEN_MAVEN_SETTINGS
    )
    settings_digest = sha256_bytes(preparation_settings)
    preparation_policy_ready = bool(
        preparation_policy.get("applied")
        and preparation_policy.get("settingsSha256") == settings_digest
        and preparation_policy.get("releaseUpdatePolicy") == "never"
        and preparation_policy.get("pluginReleaseUpdatePolicy") == "never"
        and preparation_policy.get("checksumPolicy") == "fail"
        and preparation_policy.get("network") == "none"
    )
    preparation_ready = bool(
        preparation.get("prepared")
        and preparation.get("settled")
        and preparation.get("cleanupVerified")
        and not preparation.get("infrastructureFailure")
        and preparation_policy_ready
    )
    if verification is None:
        return {
            "taskImageExecutionAttempted": bool(preparation.get("containerCreated")),
            "preparationReady": preparation_ready,
            "frozenMavenCachePolicyReady": False,
            "verificationPerformed": False,
            "verificationSettled": False,
            "testEvidenceReady": False,
            "baselineContractHealthy": False,
            "baselineCompileGapObserved": False,
            "referenceVerificationPerformed": False,
            "referenceVerificationSettled": False,
            "referenceTestEvidenceReady": False,
            "referenceContractHealthy": False,
            "contractEvidenceMode": "none",
            "offlineEnvelopeReady": False,
            "modelTrialEligible": False,
            "taskSuccessEvaluated": False,
            "modelResults": 0,
        }, "preparation-not-ready"

    evidence = verification.get("testEvidence")
    evidence = evidence if isinstance(evidence, dict) else {}
    verification_policy = verification.get("mavenCachePolicy")
    verification_policy = (
        verification_policy if isinstance(verification_policy, dict) else {}
    )
    verification_policy_ready = bool(
        verification_policy.get("applied")
        and verification_policy.get("settingsSha256") == settings_digest
        and verification_policy.get("releaseUpdatePolicy") == "never"
        and verification_policy.get("pluginReleaseUpdatePolicy") == "never"
        and verification_policy.get("checksumPolicy") == "fail"
        and verification_policy.get("network") == "none"
    )
    preparation_hydration = (
        preparation_policy.get("dependencyHydrationSha256", ""),
        preparation_policy.get("dependencyCacheTreeSha256", ""),
    )
    verification_hydration = (
        verification_policy.get("dependencyHydrationSha256", ""),
        verification_policy.get("dependencyCacheTreeSha256", ""),
    )
    cache_policy_ready = bool(
        preparation_policy_ready
        and verification_policy_ready
        and preparation_hydration == verification_hydration
    )
    passed = set(evidence.get("passedTests", []))
    failed = set(evidence.get("failedTests", []))
    expected_f2p = set(contract["failToPass"])
    expected_p2p = set(contract["passToPass"])
    observed = passed | failed
    missing_expected = sorted((expected_f2p | expected_p2p) - observed)
    test_run = verification.get("testRun")
    test_process_complete = bool(
        isinstance(test_run, dict)
        and test_run.get("startError") is None
        and not test_run.get("timedOut")
    )
    verification_settled = bool(
        verification.get("settled")
        and verification.get("cleanupVerified")
        and not verification.get("infrastructureFailure")
    )
    test_evidence_ready = bool(
        verification_settled
        and verification.get("testPatchApplied")
        and verification.get("candidatePatchApplied")
        and test_process_complete
        and evidence.get("xmlComplete")
        and type(evidence.get("parsedXmlFiles")) is int
        and evidence["parsedXmlFiles"] > 0
        and evidence.get("parsedXmlFiles") == evidence.get("xmlFiles")
        and isinstance(evidence.get("reports"), list)
        and len(evidence["reports"]) == evidence.get("xmlFiles")
        and not evidence.get("buildFailure")
        and not missing_expected
    )
    baseline_healthy = bool(
        test_evidence_ready
        and expected_f2p
        and bool(expected_f2p & failed)
        and expected_p2p <= passed
        and not (expected_p2p & failed)
        and verification.get("resolved") is False
    )
    baseline_compile_gap = bool(
        verification_settled
        and verification.get("testPatchApplied")
        and verification.get("candidatePatchApplied")
        and test_process_complete
        and evidence.get("xmlComplete")
        and evidence.get("parsedXmlFiles") == 0
        and evidence.get("xmlFiles") == 0
        and evidence.get("reports") == []
        and evidence.get("buildFailure") is True
        and evidence.get("buildFailureKind") == "compilation-failure"
        and verification.get("resolved") is False
        and verification.get("unresolvedReason") == "compilation-failure"
    )

    reference = reference_verification or {}
    reference_policy = reference.get("mavenCachePolicy")
    reference_policy = reference_policy if isinstance(reference_policy, dict) else {}
    reference_hydration = (
        reference_policy.get("dependencyHydrationSha256", ""),
        reference_policy.get("dependencyCacheTreeSha256", ""),
    )
    reference_evidence = reference.get("testEvidence")
    reference_evidence = (
        reference_evidence if isinstance(reference_evidence, dict) else {}
    )
    reference_run = reference.get("testRun")
    reference_process_complete = bool(
        isinstance(reference_run, dict)
        and reference_run.get("startError") is None
        and not reference_run.get("timedOut")
    )
    reference_settled = bool(
        reference_verification is not None
        and reference.get("settled")
        and reference.get("cleanupVerified")
        and not reference.get("infrastructureFailure")
    )
    reference_passed = set(reference_evidence.get("passedTests", []))
    reference_failed = set(reference_evidence.get("failedTests", []))
    reference_evidence_ready = bool(
        reference_settled
        and reference.get("testPatchApplied")
        and reference.get("candidatePatchApplied")
        and reference_process_complete
        and reference_evidence.get("xmlComplete")
        and type(reference_evidence.get("parsedXmlFiles")) is int
        and reference_evidence["parsedXmlFiles"] > 0
        and reference_evidence.get("parsedXmlFiles")
        == reference_evidence.get("xmlFiles")
        and isinstance(reference_evidence.get("reports"), list)
        and len(reference_evidence["reports"])
        == reference_evidence.get("xmlFiles")
        and reference_evidence.get("buildFailure") is False
        and reference_evidence.get("buildFailureKind") == "none"
    )
    reference_healthy = bool(
        reference_evidence_ready
        and reference.get("resolved") is True
        and not ((expected_f2p | expected_p2p) - reference_passed)
        and not ((expected_f2p | expected_p2p) & reference_failed)
    )
    reference_mode = bool(
        baseline_compile_gap
        and reference_healthy
        and reference_hydration == preparation_hydration
    )
    baseline_healthy = bool(baseline_healthy or reference_mode)
    test_evidence_ready = bool(test_evidence_ready or reference_mode)
    offline_ready = bool(preparation_ready and cache_policy_ready and baseline_healthy)
    classification = {
        "taskImageExecutionAttempted": bool(
            preparation.get("containerCreated") or verification.get("containerCreated")
        ),
        "preparationReady": preparation_ready,
        "frozenMavenCachePolicyReady": cache_policy_ready,
        "verificationPerformed": True,
        "verificationSettled": verification_settled,
        "testEvidenceReady": test_evidence_ready,
        "baselineContractHealthy": baseline_healthy,
        "baselineCompileGapObserved": baseline_compile_gap,
        "referenceVerificationPerformed": reference_verification is not None,
        "referenceVerificationSettled": reference_settled,
        "referenceTestEvidenceReady": reference_evidence_ready,
        "referenceContractHealthy": reference_healthy,
        "contractEvidenceMode": (
            "baseline-compile-gap-plus-reference"
            if reference_mode
            else "baseline-failing-tests" if baseline_healthy else "none"
        ),
        "offlineEnvelopeReady": offline_ready,
        "modelTrialEligible": offline_ready,
        "taskSuccessEvaluated": False,
        "modelResults": 0,
    }
    if offline_ready:
        reason = ""
    elif not verification_settled:
        reason = "verification-infrastructure-failure"
    elif baseline_compile_gap and reference_verification is None:
        reason = "reference-verification-required"
    elif baseline_compile_gap and not reference_healthy:
        reason = str(
            reference.get("unresolvedReason") or "reference-contract-invalid"
        )
    elif evidence.get("buildFailure"):
        reason = str(verification.get("unresolvedReason") or "generic-build-failure")
    elif not test_evidence_ready:
        reason = (
            "expected-tests-unobserved"
            if missing_expected
            else str(verification.get("unresolvedReason") or "test-evidence-not-ready")
        )
    else:
        reason = "baseline-contract-drift"
    return classification, reason


def parser() -> argparse.ArgumentParser:
    result = argparse.ArgumentParser(description=__doc__)
    result.add_argument("--materialized", required=True, type=Path)
    result.add_argument("--task", required=True)
    result.add_argument("--runtime", required=True)
    result.add_argument("--output", required=True, type=Path)
    result.add_argument("--pull", action="store_true")
    result.add_argument("--hydrated-maven-cache", type=Path)
    result.add_argument("--reference-dataset", type=Path)
    result.add_argument("--timeout", type=int, default=1800)
    result.add_argument("--engine-timeout", type=int, default=30)
    result.add_argument("--cpus", default="4")
    result.add_argument("--memory", default="12g")
    result.add_argument("--pids", type=int, default=2048)
    return result


def run(arguments: argparse.Namespace) -> tuple[dict[str, Any], bool]:
    validate_timeout(arguments.timeout, 1, 7200, "--timeout")
    validate_timeout(arguments.engine_timeout, 1, 300, "--engine-timeout")
    validate_resource_limits(arguments.cpus, arguments.memory, arguments.pids)
    materialized = arguments.materialized.resolve(strict=True)
    metadata, contract, metadata_digest, contract_digest = load_contract(
        materialized, arguments.task
    )
    runtime = runtime_path(arguments.runtime, materialized)
    output_parent = arguments.output.absolute().parent.resolve(strict=True)
    output = output_parent / arguments.output.name
    if output.exists():
        raise EvaluationError(f"output already exists; refusing overwrite: {output}")
    if inside(output, materialized):
        raise EvaluationError("--output must remain outside the materialized corpus")
    output.mkdir(mode=0o700)

    started = utc_now()
    started_monotonic = time.monotonic()
    probe_patch = output / "candidate-probe.patch"
    probe_patch.write_bytes(PROBE_PATCH)
    probe_patch.chmod(0o400)

    preparation_root = output / "preparation"
    preparation_arguments = Namespace(
        materialized=materialized,
        task=arguments.task,
        runtime=arguments.runtime,
        output=preparation_root,
        pull=arguments.pull,
        hydrated_maven_cache=getattr(arguments, "hydrated_maven_cache", None),
        engine_timeout=arguments.engine_timeout,
        cpus=arguments.cpus,
        memory=arguments.memory,
        pids=arguments.pids,
        started_monotonic=time.monotonic(),
    )
    preparation, preparation_settled = prepare(preparation_arguments)
    preparation_result = preparation_root / "preparation.json"
    write_result(preparation_result, preparation)

    verification: dict[str, Any] | None = None
    reference_verification: dict[str, Any] | None = None
    reference_identity: dict[str, Any] | None = None
    verification_result = output / "verification.json"
    if preparation_settled:
        verification_arguments = Namespace(
            materialized=materialized,
            task=arguments.task,
            patch=probe_patch,
            runtime=arguments.runtime,
            output=verification_result,
            pull=False,
            hydrated_maven_cache=getattr(arguments, "hydrated_maven_cache", None),
            timeout=arguments.timeout,
            engine_timeout=arguments.engine_timeout,
            cpus=arguments.cpus,
            memory=arguments.memory,
            pids=arguments.pids,
        )
        verification, _ = evaluate(verification_arguments)
        write_result(verification_result, verification)

        baseline_evidence = verification.get("testEvidence")
        baseline_evidence = (
            baseline_evidence if isinstance(baseline_evidence, dict) else {}
        )
        if (
            arguments.reference_dataset is not None
            and baseline_evidence.get("buildFailureKind") == "compilation-failure"
        ):
            reference_patch, reference_identity = extract_reference_patch(
                arguments.reference_dataset,
                arguments.task,
                metadata,
                contract,
            )
            reference_scratch = Path(
                tempfile.mkdtemp(prefix="compileflow-polybench-reference-")
            )
            reference_patch_path = reference_scratch / "reference.patch"
            try:
                reference_patch_path.write_bytes(reference_patch)
                reference_patch_path.chmod(0o400)
                reference_result_path = output / "reference-verification.json"
                reference_arguments = Namespace(
                    materialized=materialized,
                    task=arguments.task,
                    patch=reference_patch_path,
                    runtime=arguments.runtime,
                    output=reference_result_path,
                    pull=False,
                    hydrated_maven_cache=getattr(
                        arguments, "hydrated_maven_cache", None
                    ),
                    timeout=arguments.timeout,
                    engine_timeout=arguments.engine_timeout,
                    cpus=arguments.cpus,
                    memory=arguments.memory,
                    pids=arguments.pids,
                )
                reference_verification, _ = evaluate(reference_arguments)
                write_result(reference_result_path, reference_verification)
            finally:
                reference_patch_path.unlink(missing_ok=True)
                reference_scratch.rmdir()

    classification, reason = readiness(
        preparation, verification, contract, reference_verification
    )
    evidence = verification.get("testEvidence", {}) if verification else {}
    passed = set(evidence.get("passedTests", []))
    failed = set(evidence.get("failedTests", []))
    expected = set(contract["failToPass"]) | set(contract["passToPass"])
    summary: dict[str, Any] = {
        "schemaVersion": 1,
        "probe": "compileflow-polybench-offline-envelope-v1",
        "probeRevision": sha256_bytes(Path(__file__).read_bytes()),
        "startedAt": started,
        "finishedAt": utc_now(),
        "durationMs": int((time.monotonic() - started_monotonic) * 1000),
        "taskId": contract["id"],
        "repository": contract["repository"],
        "baseCommit": contract["baseCommit"],
        "corpus": {
            "id": metadata["corpusId"],
            "metadataSha256": metadata_digest,
            "sourceSha256": metadata["source"]["sha256"],
            "selectedRecordsSha256": metadata["selection"]["selectedRecordsSha256"],
            "taskContractSha256": contract_digest,
        },
        "image": contract["image"],
        "platform": metadata["evaluator"]["architecture"],
        "runtime": {
            "path": str(runtime),
            "sha256": sha256_file(runtime),
        },
        "probeCandidate": {
            "relativePath": "candidate-probe.patch",
            "sha256": hashlib.sha256(PROBE_PATCH).hexdigest(),
            "testBehaviorChangeExpected": False,
            "modelGenerated": False,
        },
        "preparation": {
            "relativePath": "preparation/preparation.json",
            "sha256": result_digest(preparation_result),
            "prepared": preparation.get("prepared"),
            "settled": preparation.get("settled"),
            "cleanupVerified": preparation.get("cleanupVerified"),
            "infrastructureFailure": preparation.get("infrastructureFailure"),
            "mavenCachePolicy": preparation.get("mavenCachePolicy"),
        },
        "verification": None,
        "referenceCandidate": None,
        "referenceVerification": None,
        "baselineContract": {
            "expectedFailToPass": contract["failToPass"],
            "expectedPassToPass": contract["passToPass"],
            "observedFailingFailToPass": sorted(set(contract["failToPass"]) & failed),
            "observedPassingFailToPass": sorted(set(contract["failToPass"]) & passed),
            "observedPassingPassToPass": sorted(set(contract["passToPass"]) & passed),
            "observedFailingPassToPass": sorted(set(contract["passToPass"]) & failed),
            "unobservedExpectedTests": sorted(expected - (passed | failed)),
        },
        "classification": classification,
        "notReadyReason": reason,
    }
    if verification is not None:
        summary["verification"] = {
            "relativePath": "verification.json",
            "sha256": result_digest(verification_result),
            "settled": verification.get("settled"),
            "cleanupVerified": verification.get("cleanupVerified"),
            "infrastructureFailure": verification.get("infrastructureFailure"),
            "resolved": verification.get("resolved"),
            "unresolvedReason": verification.get("unresolvedReason"),
            "testPatchApplied": verification.get("testPatchApplied"),
            "candidatePatchApplied": verification.get("candidatePatchApplied"),
            "xmlComplete": evidence.get("xmlComplete"),
            "xmlFiles": evidence.get("xmlFiles"),
            "parsedXmlFiles": evidence.get("parsedXmlFiles"),
            "buildFailure": evidence.get("buildFailure"),
            "buildFailureKind": evidence.get("buildFailureKind"),
            "mavenCachePolicy": verification.get("mavenCachePolicy"),
        }
    if reference_verification is not None and reference_identity is not None:
        reference_evidence = reference_verification.get("testEvidence", {})
        reference_result = output / "reference-verification.json"
        reference_passed = set(reference_evidence.get("passedTests", []))
        reference_failed = set(reference_evidence.get("failedTests", []))
        summary["referenceCandidate"] = {
            "sha256": reference_identity["sha256"],
            "bytes": reference_identity["bytes"],
            "source": reference_identity["source"],
            "modelGenerated": False,
            "patchRetained": False,
        }
        summary["referenceVerification"] = {
            "relativePath": "reference-verification.json",
            "sha256": result_digest(reference_result),
            "settled": reference_verification.get("settled"),
            "cleanupVerified": reference_verification.get("cleanupVerified"),
            "infrastructureFailure": reference_verification.get(
                "infrastructureFailure"
            ),
            "resolved": reference_verification.get("resolved"),
            "unresolvedReason": reference_verification.get("unresolvedReason"),
            "testPatchApplied": reference_verification.get("testPatchApplied"),
            "candidatePatchApplied": reference_verification.get(
                "candidatePatchApplied"
            ),
            "xmlComplete": reference_evidence.get("xmlComplete"),
            "xmlFiles": reference_evidence.get("xmlFiles"),
            "parsedXmlFiles": reference_evidence.get("parsedXmlFiles"),
            "buildFailure": reference_evidence.get("buildFailure"),
            "buildFailureKind": reference_evidence.get("buildFailureKind"),
            "observedPassingFailToPass": sorted(
                set(contract["failToPass"]) & reference_passed
            ),
            "observedFailingFailToPass": sorted(
                set(contract["failToPass"]) & reference_failed
            ),
            "observedPassingPassToPass": sorted(
                set(contract["passToPass"]) & reference_passed
            ),
            "observedFailingPassToPass": sorted(
                set(contract["passToPass"]) & reference_failed
            ),
            "mavenCachePolicy": reference_verification.get("mavenCachePolicy"),
        }
    return summary, bool(classification["offlineEnvelopeReady"])


def main() -> int:
    arguments = parser().parse_args()
    try:
        result, ready = run(arguments)
        output = arguments.output.absolute() / "offline-envelope.json"
        write_result(output, result)
        print(json.dumps(result, ensure_ascii=False, indent=2, sort_keys=True))
        return 0 if ready else 2
    except (EvaluationError, OSError) as error:
        print(f"polybench-offline-envelope: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
