#!/usr/bin/env python3
"""Admit complete, independently verified PolyBench offline-envelope evidence."""

from __future__ import annotations

import argparse
import base64
import binascii
import json
import stat
import sys
import xml.etree.ElementTree as ET
from pathlib import Path, PurePosixPath
from typing import Any

from polybench_evaluator import (
    COMMAND_OUTPUT_LIMIT,
    EvaluationError,
    FROZEN_MAVEN_SETTINGS,
    FROZEN_HYDRATED_MAVEN_SETTINGS,
    HEX_64,
    PROVIDER_ENVIRONMENT,
    UPSTREAM_DATASET,
    UPSTREAM_EVALUATOR,
    UPSTREAM_EVALUATOR_REVISION,
    XML_FILE_COUNT_LIMIT,
    XML_FILE_LIMIT,
    XML_TOTAL_LIMIT,
    evaluator_revision,
    inside,
    load_contract,
    load_json,
    sha256_bytes,
    sha256_file,
    utc_now,
    validate_resource_limits,
    write_result,
)
from process_lifecycle import source_revision
from polybench_offline_envelope import PROBE_PATCH
from polybench_reference import reference_identity
from polybench_hydration_artifact import HOST_STORAGE_COPY_MARGIN
from polybench_workspace import snapshot_workspace


MAX_EVIDENCE = 30
VERIFICATION_JSON_LIMIT = 64 * 1024 * 1024
OFFLINE_PROBE = "longo-polybench-offline-envelope-v1"
PREPARER = "longo-polybench-workspace-v1"
EVALUATOR = "longo-polybench-oci-v1"
CONTRACT_REVIEW_LOCK = (
    Path(__file__).with_name("corpus")
    / "polybench-java-development-v1-contract-reviews.lock.json"
)
CONTRACT_REVIEW_ID = "compileflow-polybench-prompt-verifier-contract-reviews-v1"
CONTRACT_REVIEW_DISPOSITIONS = {"ALIGNED", "AMBIGUOUS", "CONTRADICTORY"}
CONTRACT_REVIEW_REASON_CODES = {
    "PUBLIC_CONTRACT_ALIGNED",
    "EXPECTED_BEHAVIOR_CONTRADICTS_PROMPT",
    "HIDDEN_API_NOT_IN_PROMPT",
    "HIDDEN_ARCHITECTURAL_OWNER_NOT_IN_PROMPT",
    "HIDDEN_INTERNAL_SIGNATURE_NOT_IN_PROMPT",
    "HIDDEN_OVERLOAD_NOT_IN_PROMPT",
}


def _object(value: Any, where: str) -> dict[str, Any]:
    if not isinstance(value, dict):
        raise EvaluationError(f"{where} must be an object")
    return value


def _verification_limits(verification: dict[str, Any], where: str) -> dict[str, Any]:
    isolation = _object(verification.get("isolation"), f"{where}.isolation")
    limits = _object(isolation.get("resourceLimits"), f"{where}.isolation.resourceLimits")
    if set(limits) != {"cpus", "memory", "pids"}:
        raise EvaluationError(f"{where}.isolation.resourceLimits must specify cpus, memory and pids")
    validate_resource_limits(**limits)
    return limits


def _unique_json_object(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for name, value in pairs:
        if name in result:
            raise EvaluationError(f"duplicate engine-version JSON key: {name}")
        result[name] = value
    return result


def _string_array(value: Any, where: str) -> list[str]:
    if (
        not isinstance(value, list)
        or any(not isinstance(item, str) or not item for item in value)
        or len(value) != len(set(value))
    ):
        raise EvaluationError(f"{where} must be a duplicate-free string array")
    return value


def _regular_json(
    path: Path,
    where: str,
    *,
    limit: int | None = None,
) -> tuple[dict[str, Any], str, Path]:
    absolute = path.absolute()
    if absolute.is_symlink():
        raise EvaluationError(f"{where} must not be a symbolic link")
    resolved = absolute.resolve(strict=True)
    mode = resolved.stat(follow_symlinks=False).st_mode
    if not stat.S_ISREG(mode) or resolved.stat().st_size <= 0:
        raise EvaluationError(f"{where} must be a non-empty regular file")
    value, digest = load_json(resolved) if limit is None else load_json(resolved, limit)
    return _object(value, where), digest, resolved


def _contract_review(
    materialized: Path,
    task_id: str,
    verifier_sha256: str,
    review_path: Path = CONTRACT_REVIEW_LOCK,
) -> dict[str, Any]:
    lock, lock_sha256, _ = _regular_json(review_path, "contract review lock")
    if set(lock) != {"schemaVersion", "lock", "corpusId", "reviews"}:
        raise EvaluationError("contract review lock has an invalid root schema")
    if (
        lock.get("schemaVersion") != 1
        or lock.get("lock") != CONTRACT_REVIEW_ID
        or lock.get("corpusId") != "longo-code-polybench-java-development-v1"
    ):
        raise EvaluationError("contract review lock identity has drifted")
    reviews = lock.get("reviews")
    if not isinstance(reviews, list):
        raise EvaluationError("contract review lock reviews must be an array")
    task_ids: list[str] = []
    decoded: dict[str, dict[str, Any]] = {}
    for index, value in enumerate(reviews):
        review = _object(value, f"contract review lock reviews[{index}]")
        if set(review) != {
            "taskId",
            "promptSha256",
            "verifierSha256",
            "disposition",
            "reasonCodes",
            "rationale",
        }:
            raise EvaluationError(f"contract review lock review {index} has an invalid schema")
        reviewed_task = review.get("taskId")
        prompt_digest = review.get("promptSha256")
        verifier_digest = review.get("verifierSha256")
        disposition = review.get("disposition")
        reason_codes = review.get("reasonCodes")
        rationale = review.get("rationale")
        if (
            not isinstance(reviewed_task, str)
            or not reviewed_task
            or reviewed_task in decoded
            or not isinstance(prompt_digest, str)
            or HEX_64.fullmatch(prompt_digest) is None
            or not isinstance(verifier_digest, str)
            or HEX_64.fullmatch(verifier_digest) is None
            or disposition not in CONTRACT_REVIEW_DISPOSITIONS
            or not isinstance(reason_codes, list)
            or not reason_codes
            or len(reason_codes) != len(set(reason_codes))
            or reason_codes != sorted(reason_codes)
            or any(code not in CONTRACT_REVIEW_REASON_CODES for code in reason_codes)
            or not isinstance(rationale, str)
            or not rationale
            or len(rationale.encode("utf-8")) > 2048
        ):
            raise EvaluationError(f"contract review lock review {index} is invalid")
        if disposition == "ALIGNED" and reason_codes != ["PUBLIC_CONTRACT_ALIGNED"]:
            raise EvaluationError("aligned contract reviews require the aligned reason code")
        if disposition != "ALIGNED" and "PUBLIC_CONTRACT_ALIGNED" in reason_codes:
            raise EvaluationError("non-aligned contract reviews cannot use the aligned reason code")
        task_ids.append(reviewed_task)
        decoded[reviewed_task] = review
    if task_ids != sorted(task_ids):
        raise EvaluationError("contract review lock task ids must be sorted")

    prompt = materialized / "prompts" / f"{task_id}.md"
    if prompt.is_symlink() or not prompt.is_file():
        raise EvaluationError("materialized task prompt must be a regular file")
    prompt_sha256 = sha256_file(prompt)
    review = decoded.get(task_id)
    if review is None:
        return {
            "reviewLockSha256": lock_sha256,
            "promptSha256": prompt_sha256,
            "verifierSha256": verifier_sha256,
            "disposition": "UNREVIEWED",
            "reasonCodes": ["REVIEW_MISSING"],
            "rationale": "No prompt-verifier contract review is locked for this task.",
            "reviewReady": False,
            "modelTrialEligible": False,
        }
    _same(review["promptSha256"], prompt_sha256, "contract review promptSha256")
    _same(review["verifierSha256"], verifier_sha256, "contract review verifierSha256")
    return {
        "reviewLockSha256": lock_sha256,
        "promptSha256": prompt_sha256,
        "verifierSha256": verifier_sha256,
        "disposition": review["disposition"],
        "reasonCodes": list(review["reasonCodes"]),
        "rationale": review["rationale"],
        "reviewReady": True,
        "modelTrialEligible": review["disposition"] == "ALIGNED",
    }


def _linked_file(root: Path, relative: Any, expected: str, where: str) -> Path:
    if relative != expected:
        raise EvaluationError(f"{where} relative path must be {expected}")
    candidate = root / expected
    if candidate.is_symlink():
        raise EvaluationError(f"{where} must not be a symbolic link")
    resolved = candidate.resolve(strict=True)
    if not inside(resolved, root) or not resolved.is_file():
        raise EvaluationError(f"{where} escapes its evidence root")
    return resolved


def _linked_directory(root: Path, relative: Any, expected: str, where: str) -> Path:
    if relative != expected:
        raise EvaluationError(f"{where} relative path must be {expected}")
    candidate = root / expected
    if candidate.is_symlink():
        raise EvaluationError(f"{where} must not be a symbolic link")
    resolved = candidate.resolve(strict=True)
    if not inside(resolved, root) or not resolved.is_dir():
        raise EvaluationError(f"{where} escapes its evidence root")
    return resolved


def _same(actual: Any, expected: Any, where: str) -> None:
    if actual != expected:
        raise EvaluationError(f"{where} does not match the frozen task contract")


def _policy(value: Any, where: str) -> dict[str, Any]:
    policy = _object(value, where)
    settings = (
        FROZEN_HYDRATED_MAVEN_SETTINGS
        if policy.get("dependencyHydrationSha256")
        else FROZEN_MAVEN_SETTINGS
    )
    expected = {
        "applied": True,
        "settingsSha256": sha256_bytes(settings),
        "releaseUpdatePolicy": "never",
        "pluginReleaseUpdatePolicy": "never",
        "checksumPolicy": "fail",
        "network": "none",
    }
    for name, required in expected.items():
        if policy.get(name) != required:
            raise EvaluationError(f"{where}.{name} is not the frozen policy")
    hydration_digest = policy.get("dependencyHydrationSha256", "")
    cache_digest = policy.get("dependencyCacheTreeSha256", "")
    if (hydration_digest == "") != (cache_digest == ""):
        raise EvaluationError(f"{where} has a partial dependency hydration binding")
    if hydration_digest and (
        not isinstance(hydration_digest, str)
        or HEX_64.fullmatch(hydration_digest) is None
        or not isinstance(cache_digest, str)
        or HEX_64.fullmatch(cache_digest) is None
    ):
        raise EvaluationError(f"{where} has an invalid dependency hydration binding")
    return policy


def _hydration_identity(value: dict[str, Any], where: str) -> tuple[str, str]:
    policy = _policy(value.get("mavenCachePolicy"), f"{where}.mavenCachePolicy")
    identity = (
        policy.get("dependencyHydrationSha256", ""),
        policy.get("dependencyCacheTreeSha256", ""),
    )
    hydration = value.get("dependencyHydration")
    if identity == ("", ""):
        if hydration is not None:
            raise EvaluationError(f"{where}.dependencyHydration must be null")
        return identity
    facts = _object(hydration, f"{where}.dependencyHydration")
    _same(facts.get("evidenceSha256"), identity[0], f"{where}.dependencyHydration")
    _same(facts.get("cacheTreeSha256"), identity[1], f"{where}.dependencyHydration")
    if (
        type(facts.get("cacheFiles")) is not int
        or facts["cacheFiles"] <= 0
        or type(facts.get("cacheBytes")) is not int
        or facts["cacheBytes"] <= 0
        or type(facts.get("hydrationCommandExitCode")) is not int
    ):
        raise EvaluationError(f"{where}.dependencyHydration facts are invalid")
    return identity


def _identity(
    value: dict[str, Any],
    contract: dict[str, Any],
    corpus: dict[str, Any],
    platform: str,
    where: str,
) -> None:
    expected = {
        "taskId": contract["id"],
        "repository": contract["repository"],
        "baseCommit": contract["baseCommit"],
        "image": contract["image"],
        "platform": platform,
    }
    for name, required in expected.items():
        _same(value.get(name), required, f"{where}.{name}")
    actual_corpus = _object(value.get("corpus"), f"{where}.corpus")
    allowed = set(corpus) | {"sourceDataset"}
    unknown = sorted(set(actual_corpus) - allowed)
    if unknown:
        raise EvaluationError(
            f"{where}.corpus contains unknown keys: {', '.join(unknown)}"
        )
    for name, required in corpus.items():
        _same(actual_corpus.get(name), required, f"{where}.corpus.{name}")
    if "sourceDataset" in actual_corpus:
        _same(
            actual_corpus["sourceDataset"],
            UPSTREAM_DATASET,
            f"{where}.corpus.sourceDataset",
        )


def _runtime_identity(value: Any, where: str) -> dict[str, Any]:
    runtime = _object(value, where)
    path = runtime.get("path")
    digest = runtime.get("sha256")
    engine = _object(runtime.get("engineVersion"), f"{where}.engineVersion")
    if not isinstance(path, str) or not path.startswith("/"):
        raise EvaluationError(f"{where}.path must be absolute")
    if not isinstance(digest, str) or HEX_64.fullmatch(digest) is None:
        raise EvaluationError(f"{where}.sha256 must be a SHA-256 digest")
    if (
        not isinstance(engine.get("sha256"), str)
        or HEX_64.fullmatch(engine["sha256"]) is None
    ):
        raise EvaluationError(f"{where}.engineVersion.sha256 must be a digest")
    if runtime.get("family") not in {"docker", "podman"}:
        raise EvaluationError(f"{where}.family must be docker or podman")
    environment = _string_array(
        runtime.get("controlEnvironmentNames"),
        f"{where}.controlEnvironmentNames",
    )
    if environment != sorted(environment):
        raise EvaluationError(f"{where}.controlEnvironmentNames must be sorted")
    if any(PROVIDER_ENVIRONMENT.search(name) for name in environment):
        raise EvaluationError(f"{where} contains a credential-shaped environment name")
    command = _object(engine.get("command"), f"{where}.engineVersion.command")
    stdout = command.get("stdoutTail")
    stderr = command.get("stderrTail")
    if (
        command.get("startError") is not None
        or command.get("exitCode") != 0
        or command.get("timedOut") is not False
        or not isinstance(stdout, str)
        or not stdout
        or not isinstance(stderr, str)
        or command.get("stdoutUtf8Valid") is not True
        or command.get("stderrUtf8Valid") is not True
        or command.get("stdoutBytes") != len(stdout.encode("utf-8"))
        or command.get("stderrBytes") != len(stderr.encode("utf-8"))
        or command.get("stdoutBytes", 0) > COMMAND_OUTPUT_LIMIT
        or command.get("stderrBytes", 0) > COMMAND_OUTPUT_LIMIT
        or sha256_bytes(stdout.encode("utf-8")) != engine["sha256"]
    ):
        raise EvaluationError(f"{where}.engineVersion is not complete bounded evidence")
    try:
        parsed_engine = json.loads(stdout, object_pairs_hook=_unique_json_object)
    except (json.JSONDecodeError, UnicodeDecodeError) as error:
        raise EvaluationError(f"{where}.engineVersion is not strict JSON") from error
    if not isinstance(parsed_engine, dict) or not parsed_engine:
        raise EvaluationError(f"{where}.engineVersion must contain a JSON object")
    return runtime


def _testcase_name(element: ET.Element) -> str:
    name = element.attrib.get("name", "")
    class_name = element.attrib.get("classname", "")
    return f"{class_name}.{name}" if class_name else name


def _parse_reports(documents: list[bytes]) -> tuple[list[str], list[str]]:
    passed: set[str] = set()
    failed: set[str] = set()
    for index, document in enumerate(documents):
        try:
            root = ET.fromstring(document)
        except ET.ParseError as error:
            raise EvaluationError(
                f"testEvidence.reports[{index}] is not parseable XML"
            ) from error
        for case in root.iter():
            if case.tag.rsplit("}", 1)[-1] != "testcase":
                continue
            name = _testcase_name(case)
            if not name:
                continue
            children = {child.tag.rsplit("}", 1)[-1] for child in case}
            if "failure" in children or "error" in children:
                failed.add(name)
                passed.discard(name)
            elif "skipped" not in children and name not in failed:
                passed.add(name)
    return sorted(passed), sorted(failed)


def _report_documents(evidence: dict[str, Any]) -> list[bytes]:
    reports = evidence.get("reports")
    if (
        not isinstance(reports, list)
        or not 1 <= len(reports) <= XML_FILE_COUNT_LIMIT
        or type(evidence.get("xmlFiles")) is not int
        or type(evidence.get("parsedXmlFiles")) is not int
        or type(evidence.get("xmlBytes")) is not int
        or evidence.get("xmlFiles") != len(reports)
        or evidence.get("parsedXmlFiles") != len(reports)
    ):
        raise EvaluationError("testEvidence does not retain every parsed XML report")
    documents: list[bytes] = []
    paths: list[str] = []
    total = 0
    for index, value in enumerate(reports):
        report = _object(value, f"testEvidence.reports[{index}]")
        if set(report) != {"path", "bytes", "sha256", "base64"}:
            raise EvaluationError(f"testEvidence.reports[{index}] has an invalid schema")
        path_value = report.get("path")
        if not isinstance(path_value, str) or "\0" in path_value:
            raise EvaluationError(f"testEvidence.reports[{index}].path is invalid")
        path = PurePosixPath(path_value)
        if (
            not path.is_absolute()
            or not path.parts
            or path.parts[1:2] != ("testbed",)
            or path.parent.name != "surefire-reports"
            or path.parent.parent.name != "target"
            or not path.name.startswith("TEST-")
            or not path.name.endswith(".xml")
            or ".." in path.parts
            or path.as_posix() != path_value
        ):
            raise EvaluationError(f"testEvidence.reports[{index}].path escaped /testbed")
        encoded = report.get("base64")
        if not isinstance(encoded, str):
            raise EvaluationError(f"testEvidence.reports[{index}].base64 is invalid")
        try:
            document = base64.b64decode(encoded, validate=True)
        except (binascii.Error, ValueError) as error:
            raise EvaluationError(
                f"testEvidence.reports[{index}].base64 is invalid"
            ) from error
        if (
            not document
            or len(document) > XML_FILE_LIMIT
            or type(report.get("bytes")) is not int
            or report.get("bytes") != len(document)
            or not isinstance(report.get("sha256"), str)
            or HEX_64.fullmatch(report["sha256"]) is None
            or sha256_bytes(document) != report["sha256"]
        ):
            raise EvaluationError(f"testEvidence.reports[{index}] bytes drifted")
        total += len(document)
        if total > XML_TOTAL_LIMIT:
            raise EvaluationError("testEvidence.reports exceeds the total XML bound")
        paths.append(path_value)
        documents.append(document)
    if paths != sorted(set(paths)):
        raise EvaluationError("testEvidence.reports paths must be unique and sorted")
    if evidence.get("xmlBytes") != total:
        raise EvaluationError("testEvidence.xmlBytes does not match retained reports")
    return documents


def _verify_preparation(
    root: Path,
    summary: dict[str, Any],
    contract: dict[str, Any],
    corpus: dict[str, Any],
    platform: str,
) -> tuple[dict[str, Any], str, dict[str, Any]]:
    link = _object(summary.get("preparation"), "offline.preparation")
    path = _linked_file(
        root,
        link.get("relativePath"),
        "preparation/preparation.json",
        "preparation evidence",
    )
    preparation, digest, _ = _regular_json(path, "preparation evidence")
    _same(link.get("sha256"), digest, "offline.preparation.sha256")
    _same(preparation.get("schemaVersion"), 1, "preparation.schemaVersion")
    _same(preparation.get("preparer"), PREPARER, "preparation.preparer")
    _same(
        preparation.get("preparerRevision"),
        source_revision(Path(__file__).with_name("polybench_workspace.py")),
        "preparation.preparerRevision",
    )
    _identity(preparation, contract, corpus, platform, "preparation")
    for name in ("prepared", "settled", "cleanupVerified"):
        _same(preparation.get(name), True, f"preparation.{name}")
    _same(preparation.get("infrastructureFailure"), "", "preparation.infrastructureFailure")
    _same(preparation.get("taskSuccessEvaluated"), False, "preparation.taskSuccessEvaluated")
    _same(preparation.get("modelResults"), 0, "preparation.modelResults")
    _hydration_identity(preparation, "preparation")
    runtime = _runtime_identity(preparation.get("runtime"), "preparation.runtime")

    preparation_root = path.parent
    workspace_record = _object(preparation.get("workspace"), "preparation.workspace")
    workspace = _linked_directory(
        preparation_root,
        workspace_record.get("relativePath"),
        "workspace",
        "prepared workspace",
    )
    git_directory = workspace / ".git"
    if git_directory.is_symlink() or not git_directory.is_dir():
        raise EvaluationError("prepared workspace must retain a real .git directory")
    workspace_digest, workspace_files, workspace_bytes = snapshot_workspace(workspace)
    _same(workspace_record.get("treeSha256"), workspace_digest, "workspace.treeSha256")
    _same(workspace_record.get("files"), workspace_files, "workspace.files")
    _same(workspace_record.get("bytes"), workspace_bytes, "workspace.bytes")

    home_record = _object(preparation.get("commandHome"), "preparation.commandHome")
    command_home = _linked_directory(
        preparation_root,
        home_record.get("relativePath"),
        "agent-artifacts/execution-home",
        "prepared command HOME",
    )
    home_digest, home_files, home_bytes = snapshot_workspace(
        command_home, allow_symlinks=False
    )
    _same(home_record.get("treeSha256"), home_digest, "commandHome.treeSha256")
    _same(home_record.get("files"), home_files, "commandHome.files")
    _same(home_record.get("bytes"), home_bytes, "commandHome.bytes")
    settings = _linked_file(
        preparation_root,
        home_record.get("mavenSettingsRelativePath"),
        "agent-artifacts/execution-home/.m2/settings.xml",
        "frozen Maven settings",
    )
    expected_settings = (
        FROZEN_HYDRATED_MAVEN_SETTINGS
        if preparation.get("dependencyHydration") is not None
        else FROZEN_MAVEN_SETTINGS
    )
    if settings.read_bytes() != expected_settings:
        raise EvaluationError("prepared Maven settings bytes drifted")
    _same(
        home_record.get("mavenSettingsSha256"),
        sha256_bytes(expected_settings),
        "commandHome.mavenSettingsSha256",
    )
    hydration = preparation.get("dependencyHydration")
    hydration_bytes = hydration.get("cacheBytes", 0) if isinstance(hydration, dict) else 0
    image_workspace_bytes = workspace_record.get("imagePreflightBytes")
    image_cache_bytes = home_record.get("imagePreflightBytes")
    if type(image_workspace_bytes) is not int or type(image_cache_bytes) is not int:
        raise EvaluationError("preparation image size evidence is invalid")
    required_free = (
        image_workspace_bytes
        + image_cache_bytes
        + hydration_bytes
        + HOST_STORAGE_COPY_MARGIN
    )
    storage = _object(preparation.get("hostStorage"), "preparation.hostStorage")
    if (
        storage.get("copyMarginBytes") != HOST_STORAGE_COPY_MARGIN
        or type(storage.get("initialFreeBytes")) is not int
        or storage["initialFreeBytes"] < 0
        or storage.get("requiredPreCopyFreeBytes") != required_free
        or type(storage.get("preCopyFreeBytes")) is not int
        or storage["preCopyFreeBytes"] < required_free
    ):
        raise EvaluationError("preparation host storage admission drifted")
    return preparation, digest, runtime


def _verify_verification(
    root: Path,
    summary: dict[str, Any],
    contract: dict[str, Any],
    corpus: dict[str, Any],
    platform: str,
) -> tuple[dict[str, Any], str, dict[str, Any]]:
    link = _object(summary.get("verification"), "offline.verification")
    path = _linked_file(
        root,
        link.get("relativePath"),
        "verification.json",
        "verification evidence",
    )
    verification, digest, _ = _regular_json(
        path,
        "verification evidence",
        limit=VERIFICATION_JSON_LIMIT,
    )
    _same(link.get("sha256"), digest, "offline.verification.sha256")
    _same(verification.get("schemaVersion"), 1, "verification.schemaVersion")
    _same(verification.get("evaluator"), EVALUATOR, "verification.evaluator")
    _same(
        verification.get("evaluatorRevision"),
        evaluator_revision(),
        "verification.evaluatorRevision",
    )
    _identity(verification, contract, corpus, platform, "verification")
    for name in ("settled", "cleanupVerified", "testPatchApplied", "candidatePatchApplied"):
        _same(verification.get(name), True, f"verification.{name}")
    _same(verification.get("infrastructureFailure"), "", "verification.infrastructureFailure")
    _same(verification.get("resolved"), False, "verification.resolved")
    _same(
        verification.get("unresolvedReason"),
        "fail-to-pass-missing",
        "verification.unresolvedReason",
    )
    _same(
        verification.get("candidatePatchSha256"),
        sha256_bytes(PROBE_PATCH),
        "verification.candidatePatchSha256",
    )
    _same(
        verification.get("upstreamEvaluator"),
        {"repository": UPSTREAM_EVALUATOR, "revision": UPSTREAM_EVALUATOR_REVISION},
        "verification.upstreamEvaluator",
    )
    _hydration_identity(verification, "verification")
    runtime = _runtime_identity(verification.get("runtime"), "verification.runtime")

    evidence = _object(verification.get("testEvidence"), "verification.testEvidence")
    if (
        evidence.get("buildFailure") is not False
        or evidence.get("buildFailureKind") != "none"
        or evidence.get("xmlComplete") is not True
        or evidence.get("xmlReason") != ""
        or type(evidence.get("parsedXmlFiles")) is not int
        or evidence["parsedXmlFiles"] <= 0
    ):
        raise EvaluationError("verification does not contain complete parsed XML evidence")
    documents = _report_documents(evidence)
    reparsed_passed, reparsed_failed = _parse_reports(documents)
    recorded_passed = _string_array(evidence.get("passedTests"), "testEvidence.passedTests")
    recorded_failed = _string_array(evidence.get("failedTests"), "testEvidence.failedTests")
    _same(recorded_passed, reparsed_passed, "testEvidence.passedTests")
    _same(recorded_failed, reparsed_failed, "testEvidence.failedTests")
    passed = set(recorded_passed)
    failed = set(recorded_failed)
    expected_f2p = set(contract["failToPass"])
    expected_p2p = set(contract["passToPass"])
    missing_expected = sorted((expected_f2p | expected_p2p) - (passed | failed))
    if missing_expected:
        raise EvaluationError(
            "verification has unobserved expected tests: " + ", ".join(missing_expected)
        )
    if (
        passed & failed
        or not expected_f2p
        or not (expected_f2p & failed)
        or not expected_p2p <= passed
        or expected_p2p & failed
    ):
        raise EvaluationError("verification is not a healthy unresolved baseline contract")
    run = _object(verification.get("testRun"), "verification.testRun")
    stdout = run.get("stdoutTail")
    stderr = run.get("stderrTail")
    stdout_bytes = run.get("stdoutBytes")
    stderr_bytes = run.get("stderrBytes")
    if (
        not isinstance(stdout, str)
        or not isinstance(stderr, str)
        or type(stdout_bytes) is not int
        or type(stderr_bytes) is not int
        or stdout_bytes <= 0
        or stderr_bytes < 0
        or stdout_bytes > COMMAND_OUTPUT_LIMIT
        or stderr_bytes > COMMAND_OUTPUT_LIMIT
        or run.get("stdoutUtf8Valid") is not True
        or run.get("stderrUtf8Valid") is not True
        or len(stdout.encode("utf-8")) != stdout_bytes
        or len(stderr.encode("utf-8")) != stderr_bytes
        or type(run.get("exitCode")) is not int
        or run.get("startError") is not None
        or run.get("timedOut") is not False
    ):
        raise EvaluationError("verification does not retain complete bounded test output")
    return verification, digest, runtime


def _verification_base(
    root: Path,
    summary: dict[str, Any],
    summary_field: str,
    relative_path: str,
    contract: dict[str, Any],
    corpus: dict[str, Any],
    platform: str,
) -> tuple[dict[str, Any], str, dict[str, Any]]:
    where = f"offline.{summary_field}"
    link = _object(summary.get(summary_field), where)
    path = _linked_file(root, link.get("relativePath"), relative_path, where)
    verification, digest, _ = _regular_json(
        path, where, limit=VERIFICATION_JSON_LIMIT
    )
    _same(link.get("sha256"), digest, f"{where}.sha256")
    _same(verification.get("schemaVersion"), 1, f"{where}.schemaVersion")
    _same(verification.get("evaluator"), EVALUATOR, f"{where}.evaluator")
    _same(
        verification.get("evaluatorRevision"),
        evaluator_revision(),
        f"{where}.evaluatorRevision",
    )
    _identity(verification, contract, corpus, platform, where)
    for name in (
        "settled",
        "cleanupVerified",
        "testPatchApplied",
        "candidatePatchApplied",
    ):
        _same(verification.get(name), True, f"{where}.{name}")
    _same(
        verification.get("infrastructureFailure"),
        "",
        f"{where}.infrastructureFailure",
    )
    _same(
        verification.get("upstreamEvaluator"),
        {"repository": UPSTREAM_EVALUATOR, "revision": UPSTREAM_EVALUATOR_REVISION},
        f"{where}.upstreamEvaluator",
    )
    _hydration_identity(verification, where)
    runtime = _runtime_identity(verification.get("runtime"), f"{where}.runtime")
    return verification, digest, runtime


def _verify_complete_run(verification: dict[str, Any], where: str) -> None:
    run = _object(verification.get("testRun"), f"{where}.testRun")
    stdout = run.get("stdoutTail")
    stderr = run.get("stderrTail")
    stdout_bytes = run.get("stdoutBytes")
    stderr_bytes = run.get("stderrBytes")
    if (
        not isinstance(stdout, str)
        or not isinstance(stderr, str)
        or type(stdout_bytes) is not int
        or type(stderr_bytes) is not int
        or stdout_bytes <= 0
        or stderr_bytes < 0
        or stdout_bytes > COMMAND_OUTPUT_LIMIT
        or stderr_bytes > COMMAND_OUTPUT_LIMIT
        or run.get("stdoutUtf8Valid") is not True
        or run.get("stderrUtf8Valid") is not True
        or len(stdout.encode("utf-8")) != stdout_bytes
        or len(stderr.encode("utf-8")) != stderr_bytes
        or type(run.get("exitCode")) is not int
        or run.get("startError") is not None
        or run.get("timedOut") is not False
    ):
        raise EvaluationError(f"{where} does not retain complete bounded test output")


def _verify_compilation_gap(
    root: Path,
    summary: dict[str, Any],
    contract: dict[str, Any],
    corpus: dict[str, Any],
    platform: str,
) -> tuple[dict[str, Any], str, dict[str, Any]]:
    verification, digest, runtime = _verification_base(
        root,
        summary,
        "verification",
        "verification.json",
        contract,
        corpus,
        platform,
    )
    _same(verification.get("resolved"), False, "verification.resolved")
    _same(
        verification.get("unresolvedReason"),
        "compilation-failure",
        "verification.unresolvedReason",
    )
    _same(
        verification.get("candidatePatchSha256"),
        sha256_bytes(PROBE_PATCH),
        "verification.candidatePatchSha256",
    )
    evidence = _object(verification.get("testEvidence"), "verification.testEvidence")
    expected_f2p = sorted(contract["failToPass"])
    if (
        evidence.get("buildFailure") is not True
        or evidence.get("buildFailureKind") != "compilation-failure"
        or evidence.get("xmlComplete") is not True
        or evidence.get("xmlReason") != ""
        or evidence.get("xmlFiles") != 0
        or evidence.get("xmlBytes") != 0
        or evidence.get("parsedXmlFiles") != 0
        or evidence.get("reports") != []
        or _string_array(evidence.get("passedTests"), "testEvidence.passedTests")
        or _string_array(evidence.get("failedTests"), "testEvidence.failedTests")
        or sorted(
            _string_array(
                evidence.get("missingFailToPass"), "testEvidence.missingFailToPass"
            )
        )
        != expected_f2p
        or _string_array(
            evidence.get("failedPassToPass"), "testEvidence.failedPassToPass"
        )
    ):
        raise EvaluationError("verification is not an exact pristine compilation gap")
    _verify_complete_run(verification, "verification")
    return verification, digest, runtime


def _verify_reference_verification(
    root: Path,
    summary: dict[str, Any],
    contract: dict[str, Any],
    corpus: dict[str, Any],
    platform: str,
) -> tuple[dict[str, Any], str, dict[str, Any], dict[str, Any]]:
    candidate = _object(summary.get("referenceCandidate"), "offline.referenceCandidate")
    identity = reference_identity(contract["id"])
    _same(candidate.get("sha256"), identity["sha256"], "referenceCandidate.sha256")
    _same(candidate.get("bytes"), identity["bytes"], "referenceCandidate.bytes")
    _same(candidate.get("source"), identity["source"], "referenceCandidate.source")
    _same(candidate.get("modelGenerated"), False, "referenceCandidate.modelGenerated")
    _same(candidate.get("patchRetained"), False, "referenceCandidate.patchRetained")
    if any(root.glob("*reference*.patch")):
        raise EvaluationError("offline evidence root must not retain the reference patch")

    verification, digest, runtime = _verification_base(
        root,
        summary,
        "referenceVerification",
        "reference-verification.json",
        contract,
        corpus,
        platform,
    )
    _same(verification.get("resolved"), True, "referenceVerification.resolved")
    _same(
        verification.get("unresolvedReason"),
        "",
        "referenceVerification.unresolvedReason",
    )
    _same(
        verification.get("candidatePatchSha256"),
        identity["sha256"],
        "referenceVerification.candidatePatchSha256",
    )
    evidence = _object(
        verification.get("testEvidence"), "referenceVerification.testEvidence"
    )
    if (
        evidence.get("buildFailure") is not False
        or evidence.get("buildFailureKind") != "none"
        or evidence.get("xmlComplete") is not True
        or evidence.get("xmlReason") != ""
        or type(evidence.get("parsedXmlFiles")) is not int
        or evidence["parsedXmlFiles"] <= 0
    ):
        raise EvaluationError("reference verification lacks complete parsed XML evidence")
    documents = _report_documents(evidence)
    reparsed_passed, reparsed_failed = _parse_reports(documents)
    recorded_passed = _string_array(
        evidence.get("passedTests"), "referenceTestEvidence.passedTests"
    )
    recorded_failed = _string_array(
        evidence.get("failedTests"), "referenceTestEvidence.failedTests"
    )
    _same(recorded_passed, reparsed_passed, "referenceTestEvidence.passedTests")
    _same(recorded_failed, reparsed_failed, "referenceTestEvidence.failedTests")
    expected = set(contract["failToPass"]) | set(contract["passToPass"])
    if set(recorded_failed) & expected or not expected <= set(recorded_passed):
        raise EvaluationError("reference patch does not resolve the frozen test contract")
    _verify_complete_run(verification, "referenceVerification")
    return verification, digest, runtime, identity


def _admit(
    materialized: Path,
    evidence_argument: Path,
) -> tuple[dict[str, Any], dict[str, Any]]:
    summary, summary_digest, summary_path = _regular_json(
        evidence_argument, "offline-envelope evidence"
    )
    root = summary_path.parent.resolve(strict=True)
    task_id = summary.get("taskId")
    if not isinstance(task_id, str):
        raise EvaluationError("offline-envelope taskId is missing")
    metadata, contract, metadata_digest, contract_digest = load_contract(
        materialized, task_id
    )
    contract_review = _contract_review(
        materialized,
        task_id,
        contract_digest,
    )
    corpus = {
        "id": metadata["corpusId"],
        "metadataSha256": metadata_digest,
        "sourceSha256": metadata["source"]["sha256"],
        "selectedRecordsSha256": metadata["selection"]["selectedRecordsSha256"],
        "taskContractSha256": contract_digest,
    }
    platform = metadata["evaluator"]["architecture"]
    _same(summary.get("schemaVersion"), 1, "offline.schemaVersion")
    _same(summary.get("probe"), OFFLINE_PROBE, "offline.probe")
    _same(
        summary.get("probeRevision"),
        sha256_file(Path(__file__).with_name("polybench_offline_envelope.py")),
        "offline.probeRevision",
    )
    _identity(summary, contract, corpus, platform, "offline")
    _same(summary.get("notReadyReason"), "", "offline.notReadyReason")

    classification = _object(summary.get("classification"), "offline.classification")
    for name in (
        "taskImageExecutionAttempted",
        "preparationReady",
        "frozenMavenCachePolicyReady",
        "verificationPerformed",
        "verificationSettled",
        "testEvidenceReady",
        "baselineContractHealthy",
        "offlineEnvelopeReady",
        "modelTrialEligible",
    ):
        _same(classification.get(name), True, f"offline.classification.{name}")
    contract_mode = classification.get("contractEvidenceMode")
    if contract_mode not in {
        "baseline-failing-tests",
        "baseline-compile-gap-plus-reference",
    }:
        raise EvaluationError("offline.classification.contractEvidenceMode is invalid")
    reference_mode = contract_mode == "baseline-compile-gap-plus-reference"
    _same(
        classification.get("baselineCompileGapObserved"),
        reference_mode,
        "offline.classification.baselineCompileGapObserved",
    )
    for name in (
        "referenceVerificationPerformed",
        "referenceVerificationSettled",
        "referenceTestEvidenceReady",
        "referenceContractHealthy",
    ):
        _same(classification.get(name), reference_mode, f"offline.classification.{name}")
    _same(
        classification.get("taskSuccessEvaluated"),
        False,
        "offline.classification.taskSuccessEvaluated",
    )
    _same(classification.get("modelResults"), 0, "offline.classification.modelResults")

    candidate = _object(summary.get("probeCandidate"), "offline.probeCandidate")
    patch = _linked_file(
        root,
        candidate.get("relativePath"),
        "candidate-probe.patch",
        "offline probe patch",
    )
    if patch.read_bytes() != PROBE_PATCH:
        raise EvaluationError("offline probe patch bytes drifted")
    _same(candidate.get("sha256"), sha256_bytes(PROBE_PATCH), "probeCandidate.sha256")
    _same(candidate.get("modelGenerated"), False, "probeCandidate.modelGenerated")
    _same(
        candidate.get("testBehaviorChangeExpected"),
        False,
        "probeCandidate.testBehaviorChangeExpected",
    )

    preparation, preparation_digest, preparation_runtime = _verify_preparation(
        root, summary, contract, corpus, platform
    )
    reference_verification: dict[str, Any] | None = None
    reference_digest = ""
    reference_runtime: dict[str, Any] | None = None
    reference_patch_identity: dict[str, Any] | None = None
    if reference_mode:
        verification, verification_digest, verification_runtime = (
            _verify_compilation_gap(root, summary, contract, corpus, platform)
        )
        (
            reference_verification,
            reference_digest,
            reference_runtime,
            reference_patch_identity,
        ) = _verify_reference_verification(
            root, summary, contract, corpus, platform
        )
    else:
        _same(summary.get("referenceCandidate"), None, "offline.referenceCandidate")
        _same(
            summary.get("referenceVerification"),
            None,
            "offline.referenceVerification",
        )
        verification, verification_digest, verification_runtime = _verify_verification(
            root, summary, contract, corpus, platform
        )
    resource_limits = _verification_limits(verification, "verification")
    hydration_identity = _hydration_identity(preparation, "preparation")
    _same(
        _hydration_identity(verification, "verification"),
        hydration_identity,
        "verification dependency hydration",
    )
    if reference_verification is not None:
        _same(
            _verification_limits(reference_verification, "referenceVerification"),
            resource_limits,
            "reference verification resource limits",
        )
        _same(
            _hydration_identity(reference_verification, "referenceVerification"),
            hydration_identity,
            "reference verification dependency hydration",
        )
    summary_runtime = _object(summary.get("runtime"), "offline.runtime")
    runtimes = [preparation_runtime, verification_runtime]
    if reference_runtime is not None:
        runtimes.append(reference_runtime)
    for runtime in runtimes:
        _same(runtime.get("path"), summary_runtime.get("path"), "runtime.path")
        _same(runtime.get("sha256"), summary_runtime.get("sha256"), "runtime.sha256")
        _same(
            preparation_runtime.get("family"), runtime.get("family"), "runtime.family"
        )
        _same(
            preparation_runtime.get("controlEnvironmentNames"),
            runtime.get("controlEnvironmentNames"),
            "runtime.controlEnvironmentNames",
        )
        _same(
            preparation_runtime.get("engineVersion", {}).get("sha256"),
            runtime.get("engineVersion", {}).get("sha256"),
            "runtime.engineVersion.sha256",
        )

    baseline = _object(summary.get("baselineContract"), "offline.baselineContract")
    expected_f2p = set(contract["failToPass"])
    expected_p2p = set(contract["passToPass"])
    _same(
        set(_string_array(baseline.get("expectedFailToPass"), "expectedFailToPass")),
        expected_f2p,
        "expectedFailToPass",
    )
    _same(
        set(_string_array(baseline.get("expectedPassToPass"), "expectedPassToPass")),
        expected_p2p,
        "expectedPassToPass",
    )
    verification_evidence = _object(
        verification.get("testEvidence"), "verification.testEvidence"
    )
    verification_passed = set(
        _string_array(verification_evidence.get("passedTests"), "testEvidence.passedTests")
    )
    verification_failed = set(
        _string_array(verification_evidence.get("failedTests"), "testEvidence.failedTests")
    )
    observed_failing_f2p = set(
        _string_array(
            baseline.get("observedFailingFailToPass"), "observedFailingFailToPass"
        )
    )
    observed_passing_f2p = set(
        _string_array(
            baseline.get("observedPassingFailToPass"), "observedPassingFailToPass"
        )
    )
    observed_passing_p2p = set(
        _string_array(
            baseline.get("observedPassingPassToPass"), "observedPassingPassToPass"
        )
    )
    observed_failing_p2p = set(
        _string_array(
            baseline.get("observedFailingPassToPass"), "observedFailingPassToPass"
        )
    )
    unobserved = set(
        _string_array(
            baseline.get("unobservedExpectedTests"), "unobservedExpectedTests"
        )
    )
    if reference_mode:
        if any(
            (observed_failing_f2p, observed_passing_f2p, observed_passing_p2p, observed_failing_p2p)
        ) or unobserved != expected_f2p | expected_p2p:
            raise EvaluationError("baseline summary does not preserve the compilation gap")
    else:
        _same(observed_failing_f2p, expected_f2p & verification_failed, "observedFailingFailToPass")
        _same(observed_passing_f2p, expected_f2p & verification_passed, "observedPassingFailToPass")
        _same(observed_passing_p2p, expected_p2p, "observedPassingPassToPass")
        _same(observed_failing_p2p, set(), "observedFailingPassToPass")
        _same(unobserved, set(), "unobservedExpectedTests")

    admitted = {
        "taskId": task_id,
        "repository": contract["repository"],
        "baseCommit": contract["baseCommit"],
        "image": contract["image"],
        "platform": platform,
        "offlineEnvelopeSha256": summary_digest,
        "preparationSha256": preparation_digest,
        "verificationSha256": verification_digest,
        "resourceLimits": resource_limits,
        "referenceVerificationSha256": reference_digest,
        "contractEvidenceMode": contract_mode,
        "referencePatch": (
            {
                "sha256": reference_patch_identity["sha256"],
                "bytes": reference_patch_identity["bytes"],
                "retained": False,
            }
            if reference_patch_identity is not None
            else None
        ),
        "workspaceTreeSha256": preparation["workspace"]["treeSha256"],
        "commandHomeTreeSha256": preparation["commandHome"]["treeSha256"],
        "dependencyHydrationSha256": hydration_identity[0],
        "dependencyCacheTreeSha256": hydration_identity[1],
        "completeTestStdoutSha256": sha256_bytes(
            verification["testRun"]["stdoutTail"].encode("utf-8")
        ),
        "completeTestStdoutBytes": verification["testRun"]["stdoutBytes"],
        "completeTestStderrSha256": sha256_bytes(
            verification["testRun"]["stderrTail"].encode("utf-8")
        ),
        "completeTestStderrBytes": verification["testRun"]["stderrBytes"],
        "completeReferenceTestStdoutSha256": (
            sha256_bytes(
                reference_verification["testRun"]["stdoutTail"].encode("utf-8")
            )
            if reference_verification is not None
            else ""
        ),
        "completeReferenceTestStdoutBytes": (
            reference_verification["testRun"]["stdoutBytes"]
            if reference_verification is not None
            else 0
        ),
        "expectedFailToPass": len(expected_f2p),
        "expectedPassToPass": len(expected_p2p),
        "runtime": {
            "family": preparation_runtime["family"],
            "clientSha256": preparation_runtime["sha256"],
            "engineVersionSha256": preparation_runtime["engineVersion"]["sha256"],
        },
        "promptVerifierContract": contract_review,
        "preparationReady": True,
        "offlineEnvelopeReady": True,
        "contractReviewReady": contract_review["reviewReady"],
        "modelTrialEligible": contract_review["modelTrialEligible"],
        "taskSuccessEvaluated": False,
        "modelResults": 0,
    }
    return admitted, corpus


def run(arguments: argparse.Namespace) -> dict[str, Any]:
    materialized = arguments.materialized.resolve(strict=True)
    evidence = arguments.evidence
    if not 1 <= len(evidence) <= MAX_EVIDENCE:
        raise EvaluationError(f"--evidence count must be within 1..{MAX_EVIDENCE}")
    resolved_inputs: set[Path] = set()
    admitted: list[dict[str, Any]] = []
    campaign_corpus: dict[str, Any] | None = None
    task_ids: set[str] = set()
    for path in evidence:
        resolved = path.absolute().resolve(strict=True)
        if resolved in resolved_inputs:
            raise EvaluationError("offline-envelope evidence paths must be unique")
        resolved_inputs.add(resolved)
        item, corpus = _admit(materialized, path)
        if item["taskId"] in task_ids:
            raise EvaluationError("offline-envelope task identities must be unique")
        task_ids.add(item["taskId"])
        if campaign_corpus is None:
            campaign_corpus = {name: corpus[name] for name in (
                "id", "metadataSha256", "sourceSha256", "selectedRecordsSha256"
            )}
        elif campaign_corpus != {name: corpus[name] for name in campaign_corpus}:
            raise EvaluationError("offline-envelope evidence belongs to different corpora")
        admitted.append(item)
    admitted.sort(key=lambda item: item["taskId"])
    repositories = sorted({item["repository"] for item in admitted})
    count = len(admitted)
    reviewed = sum(1 for item in admitted if item["contractReviewReady"])
    eligible = sum(1 for item in admitted if item["modelTrialEligible"])
    return {
        "schemaVersion": 1,
        "evidence": "longo-polybench-offline-admission-v2",
        "admissionRevision": sha256_file(Path(__file__)),
        "recordedAt": utc_now(),
        "corpus": campaign_corpus,
        "tasks": admitted,
        "counts": {
            "reverifiedEnvelopeTasks": count,
            "admittedTasks": eligible,
            "repositories": len(repositories),
            "officialImagesExecutedWithRealEngine": 0,
            "officialImagesProvenPreparationReady": 0,
            "officialImagesProvenOfflineTestReady": 0,
            "promptVerifierContractsReviewed": reviewed,
            "officialImagesEligibleForModelTrial": eligible,
        },
        "realEngineExecutionProvenance": "UNVERIFIED",
        "allInputsFullyReverified": True,
        "allOfflineEnvelopeReady": True,
        "allPromptVerifierContractsAligned": eligible == count,
        "allModelTrialEligible": eligible == count,
        "taskSuccessEvaluated": False,
        "modelResults": 0,
        "limitations": [
            (
                "This admits complete raw offline-envelope evidence supplied by the "
                "operator; it does not execute an OCI engine and does not require a VM."
            ),
            (
                "The admitted task list is an explicit subset, not the thirty-task "
                "corpus denominator and not a success-rate result."
            ),
            (
                "Baseline readiness does not prove a resolved candidate, model "
                "execution, held-out performance or cross-platform isolation."
            ),
            (
                "Only tasks with a hash-locked ALIGNED prompt-verifier contract "
                "review are eligible for paid model execution. Ambiguous, "
                "contradictory and unreviewed tasks remain diagnostic evidence."
            ),
        ],
    }


def parser() -> argparse.ArgumentParser:
    result = argparse.ArgumentParser(description=__doc__)
    result.add_argument("--materialized", required=True, type=Path)
    result.add_argument("--evidence", required=True, action="append", type=Path)
    result.add_argument("--output", required=True, type=Path)
    return result


def main() -> int:
    arguments = parser().parse_args()
    try:
        if not arguments.output.is_absolute():
            raise EvaluationError("--output must be absolute")
        output_parent = arguments.output.parent.resolve(strict=True)
        output = output_parent / arguments.output.name
        if output.exists():
            raise EvaluationError(f"output already exists; refusing overwrite: {output}")
        materialized = arguments.materialized.resolve(strict=True)
        if output_parent == materialized or inside(output_parent, materialized):
            raise EvaluationError("--output must remain outside the materialized corpus")
        for evidence in arguments.evidence:
            evidence_root = evidence.absolute().resolve(strict=True).parent
            if output_parent == evidence_root or inside(output_parent, evidence_root):
                raise EvaluationError("--output must remain outside raw evidence roots")
        result = run(arguments)
        write_result(output, result)
        print(json.dumps(result, ensure_ascii=False, indent=2, sort_keys=True))
        return 0
    except (EvaluationError, OSError) as error:
        print(f"polybench-offline-admission: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
