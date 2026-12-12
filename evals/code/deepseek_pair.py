#!/usr/bin/env python3
"""Run and adjudicate strict DeepSeek baseline/Product HarnessBench pairs."""

from __future__ import annotations

import argparse
import copy
import contextlib
import datetime as dt
import decimal
import hashlib
import json
import os
import re
import shutil
import stat
import subprocess
import sys
from pathlib import Path
from typing import Any

from efficiency_metrics import decimal_sum, efficiency_metrics
from harnessbench import (
    BenchError,
    autonomous,
    process_passed,
    unknown_operations,
    aggregate_content_free_phase_attribution,
    aggregate_content_free_timing,
    aggregate_provider_performance,
    load_manifest,
    run_limits_evidence,
    validate_trajectory,
)
from polybench_evaluator import EvaluationError, load_contract, validate_resource_limits
from polybench_hydration_artifact import (
    HydrationArtifactError,
    load_hydrated_maven_cache,
)
from polybench_offline_admission import run as admit_offline_envelopes
from polybench_trial import agent_resource_receipt, production_only
from pinned_product_host_manifest import require_literal_classpath_path
from provider_meter import MeterError, Pricing, ProviderMeter, ProviderRequestBudget


MINIMUM_PYTHON = (3, 10)
MODELS = ("deepseek-flash", "deepseek-v4-flash", "deepseek-v4-pro")
PURPOSES = ("development", "held-out")
DEFAULT_MAX_OUTPUT_TOKENS = 131_072
_MAX_TRAJECTORY_BYTES = 4 * 1024 * 1024
STABLE_TEXT = re.compile(r"[a-z0-9][a-z0-9._:/-]{0,255}")
UTC_INSTANT = re.compile(
    r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]+)?Z",
)
ROOT = Path(__file__).resolve().parents[2]
BENCH = ROOT / "evals" / "code" / "harnessbench.py"
POLYBENCH_TRIAL = ROOT / "evals" / "code" / "polybench_trial.py"
MINIMAL_ADAPTER = ROOT / "evals" / "code" / "minimal_shell_adapter.ts"
PRODUCT_ADAPTER = ROOT / "evals" / "code" / "app_protocol_adapter.ts"
PRODUCT_PROTOCOL_GATE = ROOT / "scripts" / "verify-app-protocol-cross-language.sh"


class PairError(RuntimeError):
    pass


def require_supported_python() -> None:
    if sys.version_info < MINIMUM_PYTHON:
        required = ".".join(str(part) for part in MINIMUM_PYTHON)
        actual = ".".join(str(part) for part in sys.version_info[:3])
        raise PairError(
            f"DeepSeek paired evaluation requires Python >={required}; found {actual}. "
            "Select a supported interpreter explicitly before planning or running trials.",
        )


def utc_now() -> str:
    return dt.datetime.now(dt.timezone.utc).isoformat().replace("+00:00", "Z")


def unique_object(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    value: dict[str, Any] = {}
    for key, item in pairs:
        if key in value:
            raise PairError(f"duplicate JSON key: {key}")
        value[key] = item
    return value


def load_json(path: Path, maximum: int = 16 * 1024 * 1024) -> Any:
    if not path.is_file() or path.is_symlink():
        raise PairError(f"required regular file is unavailable: {path}")
    if path.stat().st_size > maximum:
        raise PairError(f"JSON evidence exceeds {maximum} bytes: {path}")
    try:
        return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique_object)
    except (UnicodeError, json.JSONDecodeError) as error:
        raise PairError(f"invalid UTF-8 JSON evidence: {path}") from error


def canonical(value: Any) -> bytes:
    return json.dumps(
        value, ensure_ascii=False, sort_keys=True, separators=(",", ":"),
    ).encode("utf-8")


def sha256_file(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def sha256_json(value: Any) -> str:
    return hashlib.sha256(canonical(value)).hexdigest()


def sha256_evidence(value: Any) -> str:
    return hashlib.sha256(canonical(value) + b"\n").hexdigest()



def temporal_exploration_records(evidence: dict[str, Any], task_id: str) -> list[dict[str, Any]]:
    """Keep explicitly archived rejected/stopped explorations outside the declared cohort."""
    section = evidence.get("deliveryBudgetAblation")
    if section is None:
        return []
    if not isinstance(section, dict):
        raise PairError("temporal exploration section is malformed")
    def trajectory_ids(value: Any) -> set[str]:
        if isinstance(value, dict):
            direct = {value["trajectorySha256"]} if isinstance(value.get("trajectorySha256"), str) else set()
            return direct.union(*(trajectory_ids(item) for item in value.values()))
        if isinstance(value, list):
            return set().union(*(trajectory_ids(item) for item in value))
        return set()
    cohort_ids = trajectory_ids({key: value for key, value in evidence.items()
                                if key != "deliveryBudgetAblation"})
    records = []
    seen: set[str] = set()
    for arm in ("baseline", "candidate", "screenedCandidate"):
        source = section.get(arm)
        if source is None:
            continue
        if not isinstance(source, dict):
            raise PairError("temporal exploration record is malformed")
        digest = source.get("trajectorySha256")
        if not isinstance(digest, str) or re.fullmatch(r"[a-f0-9]{64}", digest) is None or digest in seen:
            raise PairError("temporal exploration lacks a unique trajectory identity")
        if digest in cohort_ids:
            raise PairError("temporal exploration repeats a declared-cohort trajectory")
        seen.add(digest)
        records.append({
            "taskId": task_id, "section": "deliveryBudgetAblation", "arm": arm,
            "trajectorySha256": digest, "comparisonPublished": section.get("comparisonPublished") is True,
            "stoppedByOperator": source.get("stoppedByOperator") is True,
            "verifiedTaskSuccess": source.get("verifiedTaskSuccess"),
            "reportedModelResponses": source.get("modelResponses", source.get("settledModelResponsesBeforeStop")),
            "reportedToolCalls": source.get("toolCalls", source.get("toolCallsBeforeStop")),
            "reportedInputTokens": source.get("inputTokens"),
            "reportedOutputTokens": source.get("outputTokens"),
            "costReported": False, "cost": None,
            "includedInDeclaredCohort": False, "eligibleForComparableSuccessRate": False,
        })
    return records


def temporal_attempts(value: Any):
    """Only attempt rows carry an outcome. Container model labels are not runs."""
    if isinstance(value, dict):
        if value.get("model") in MODELS and "verifiedTaskSuccess" in value:
            if type(value["verifiedTaskSuccess"]) is not bool:
                raise PairError("temporal attempt lacks a boolean outcome")
            yield value
        for item in value.values():
            yield from temporal_attempts(item)
    elif isinstance(value, list):
        for item in value:
            yield from temporal_attempts(item)


def temporal_held_out_ledger(paths: list[Path]) -> dict[str, Any]:
    """Aggregate retained public-temporal dogfood without upgrading its authority."""
    if not paths:
        raise PairError("temporal held-out ledger requires at least one evidence file")
    tasks: list[dict[str, Any]] = []
    task_ids: set[str] = set()
    models: set[str] = set()
    declared_runs = 0
    cohort_ids: set[str] = set()
    verified_task_successes = 0
    explorations: list[dict[str, Any]] = []
    for path in paths:
        evidence = load_json(path)
        if (
            not isinstance(evidence, dict)
            or evidence.get("schemaVersion") != 1
            or evidence.get("kind") != "compileflow.deepseek-temporal-held-out-dogfood-audit"
            or evidence.get("purpose") != "held-out"
        ):
            raise PairError("temporal held-out evidence has an unsupported identity")
        task = evidence.get("task")
        execution = evidence.get("execution")
        if not isinstance(task, dict) or not isinstance(execution, dict):
            raise PairError("temporal held-out evidence is missing task or execution facts")
        task_id = task.get("id")
        if not isinstance(task_id, str):
            raise PairError("temporal held-out task identity is missing")
        bounded_identifier(task_id, "temporal held-out task id")
        if task_id in task_ids:
            raise PairError(f"duplicate temporal held-out task: {task_id}")
        task_ids.add(task_id)
        contamination = task.get("contamination")
        public_temporal = (
            isinstance(contamination, dict)
            and contamination.get("origin") == "upstream-public-temporal"
        ) or (
            isinstance(contamination, str)
            and "public temporal" in contamination.lower()
        )
        if not public_temporal:
            raise PairError("temporal ledger refuses evidence without explicit public-temporal contamination facts")
        runs = execution.get("realModelRuns")
        successes = execution.get("verifiedTaskSuccesses")
        if type(runs) is not int or runs < 1 or type(successes) is not int or not 0 <= successes <= runs:
            raise PairError("temporal held-out execution totals are malformed")
        cohort = {key: value for key, value in evidence.items() if key != "deliveryBudgetAblation"}
        attempts = list(temporal_attempts(cohort))
        observed_successes = sum(row["verifiedTaskSuccess"] for row in attempts)
        if len(attempts) != runs:
            raise PairError("temporal attempt count contradicts declared aggregate")
        identified = 0
        for row in attempts:
            identity = row.get("trajectorySha256")
            if identity is None:
                continue
            if (not isinstance(identity, str) or not re.fullmatch("[a-f0-9]{64}", identity)
                    or identity in cohort_ids):
                raise PairError("temporal attempt has invalid or duplicate trajectory")
            cohort_ids.add(identity)
            identified += 1
        explorations.extend(temporal_exploration_records(evidence, task_id))
        if successes != observed_successes:
            raise PairError("temporal held-out verified-success aggregate contradicts its model facts")
        observed_models = {row["model"] for row in attempts}
        if not observed_models:
            raise PairError("temporal held-out evidence contains no reviewed DeepSeek model")
        models.update(observed_models)
        declared_runs += runs
        verified_task_successes += successes
        retention = execution.get("sourceEvidenceRetention")
        retained = retention == "repository-self-contained"
        tasks.append({
            "taskId": task_id,
            "evidenceSha256": sha256_file(path),
            "classification": "public-temporal",
            "declaredModelRuns": runs,
            "identifiedAttempts": identified,
            "realModelRuns": 0,
            "attemptIdentityComplete": identified == runs,
            "verifiedTaskSuccesses": successes,
            "models": sorted(observed_models),
            "rawArtifactsRetentionClaimed": retained,
            "rawArtifactsRetained": False,
        })
    tasks.sort(key=lambda item: item["taskId"])
    exploration_ids = {record["trajectorySha256"] for record in explorations}
    if len(exploration_ids) != len(explorations) or exploration_ids.intersection(cohort_ids):
        raise PairError("temporal exploration trajectory is repeated across tasks")
    return {
        "schemaVersion": 1,
        "kind": "compileflow.deepseek-temporal-held-out-ledger",
        "evidenceClass": "public-temporal-dogfood",
        "countingScope": "declared-archive-cohort; repeated attempts are not independent tasks",
        "additionalExplorations": explorations,
        "laterTaskEvidenceIncluded": False,
        "overallSuccessRate": None,
        "tasks": tasks,
        "summary": {
            "distinctPublicTemporalTasks": len(tasks),
            "privateHeldOutTasks": 0,
            "declaredModelRuns": declared_runs,
            "identifiedAttempts": len(cohort_ids),
            "realModelRuns": 0,
            "executionProvenance": "UNVERIFIED",
            "additionalExplorationRecords": len(explorations),
            "allProjectRunsKnown": False,
            "completeCostKnown": False,
            "totalCost": None,
            "verifiedTaskSuccesses": verified_task_successes,
            "models": sorted(models),
            "rawArtifactsRetainedInRepository": False,
            "recomputableFromRepository": False,
        },
        "admission": {
            "realDogfoodObserved": False,
            "privateHeldOutRequirementMet": False,
            "defaultHarnessPromotionAllowed": False,
            "modelRankingAllowed": False,
            "runtimeChangeAllowed": False,
            "durableChangeAllowed": False,
        },
    }


def bounded_identifier(value: str, name: str) -> str:
    if STABLE_TEXT.fullmatch(value) is None:
        raise PairError(f"{name} must be a stable identifier of at most 256 characters")
    return value


def adapter_argv(text: str | None, default: list[str], name: str) -> list[str]:
    if text is None:
        return default
    try:
        decoded = json.loads(text, object_pairs_hook=unique_object)
    except json.JSONDecodeError as error:
        raise PairError(f"{name} must be a strict JSON string array") from error
    if (not isinstance(decoded, list) or not decoded or len(decoded) > 256
            or any(not isinstance(item, str) or not item or "\0" in item
                   or len(item.encode("utf-8")) > 64 * 1024 for item in decoded)
            or sum(len(item.encode("utf-8")) for item in decoded) > 256 * 1024):
        raise PairError(f"{name} must be a bounded non-empty JSON string array")
    return decoded


def manifest_facts(path: Path, expected_purpose: str, selected: list[str]) -> dict[str, Any]:
    if not path.is_file() or path.is_symlink():
        raise PairError(f"required regular manifest is unavailable: {path}")
    try:
        manifest, _ = load_manifest(path)
    except (BenchError, OSError) as error:
        raise PairError(f"invalid HarnessBench manifest: {error}") from error
    if manifest.get("purpose") != expected_purpose:
        raise PairError(
            f"manifest purpose must be {expected_purpose}; got {manifest.get('purpose')!r}",
        )
    tasks = manifest.get("tasks")
    if not isinstance(tasks, list) or not tasks:
        raise PairError("HarnessBench manifest must contain tasks")
    task_ids = [item.get("id") for item in tasks if isinstance(item, dict)]
    if len(task_ids) != len(tasks) or any(not isinstance(item, str) for item in task_ids):
        raise PairError("HarnessBench manifest contains an invalid task identity")
    for task_id in task_ids:
        bounded_identifier(task_id, "task identity")
        if Path(task_id).name != task_id:
            raise PairError("task identity must be a single path component")
    if expected_purpose == "held-out" and any(
        task["contamination"]["benchmarkEligible"] is not True
        or task["contamination"]["origin"] == "synthetic"
        for task in tasks
    ):
        raise PairError("held-out tasks must be non-synthetic and explicitly benchmark eligible")
    if len(set(task_ids)) != len(task_ids):
        raise PairError("HarnessBench manifest contains duplicate task identities")
    chosen = selected or task_ids
    unknown = sorted(set(chosen) - set(task_ids))
    if unknown:
        raise PairError(f"unknown task: {unknown[0]}")
    if len(set(chosen)) != len(chosen):
        raise PairError("selected tasks must be unique")
    corpus_id = manifest.get("corpusId")
    if not isinstance(corpus_id, str):
        raise PairError("HarnessBench manifest is missing its corpus identity")
    return {
        "corpusId": bounded_identifier(corpus_id, "corpus identity"),
        "purpose": expected_purpose,
        "manifestSha256": sha256_file(path),
        "tasks": chosen,
    }


def private_held_out_intake_facts(
    arguments: argparse.Namespace,
    held_out_plan: dict[str, Any],
) -> dict[str, Any]:
    """Binds paid held-out use to externally supplied, sealed and unseen corpus facts."""
    manifest_path = Path(arguments.manifest).resolve()
    require_outside_repository(manifest_path, "private held-out manifest")

    attestation_value = getattr(arguments, "held_out_attestation", None)
    if not isinstance(attestation_value, str) or not attestation_value:
        raise PairError(
            "paid held-out runs require --held-out-attestation before credential admission",
        )
    attestation_path = Path(attestation_value).resolve()
    require_outside_repository(attestation_path, "private held-out attestation")

    attestation = load_json(attestation_path, 64 * 1024)
    if not isinstance(attestation, dict) or set(attestation) != {
        "schemaVersion", "kind", "issuer", "issuedAt", "corpusId", "manifestSha256",
        "corpusSealSha256", "assertions",
    }:
        raise PairError("private held-out attestation has an invalid closed schema")
    if attestation["schemaVersion"] != 1 or attestation["kind"] != (
        "compileflow.private-held-out-attestation"
    ):
        raise PairError("private held-out attestation has an unsupported identity")
    issuer = attestation["issuer"]
    if not isinstance(issuer, str):
        raise PairError("private held-out attestation issuer is invalid")
    bounded_identifier(issuer, "private held-out issuer")
    issued_at = attestation["issuedAt"]
    if not isinstance(issued_at, str) or UTC_INSTANT.fullmatch(issued_at) is None:
        raise PairError("private held-out attestation issuedAt must be a UTC instant")
    assertions = attestation["assertions"]
    if assertions != {
        "independentSource": True,
        "privateSource": True,
        "candidateUnseenBeforeFreeze": True,
        "verifierSealedBeforeExecution": True,
    }:
        raise PairError("private held-out attestation assertions are incomplete")

    selected = held_out_plan.get("manifest", {}).get("tasks")
    if not isinstance(selected, list) or any(not isinstance(item, str) for item in selected):
        raise PairError("private held-out plan has invalid selected tasks")
    manifest, sealed_tasks, seal = private_held_out_seal(manifest_path, selected)
    expected = held_out_plan.get("manifest", {})
    if (
        attestation["corpusId"] != expected.get("corpusId")
        or attestation["manifestSha256"] != expected.get("manifestSha256")
        or attestation["corpusSealSha256"] != seal
        or len(sealed_tasks) != len(selected)
    ):
        raise PairError("private held-out attestation does not bind the selected sealed corpus")
    return {
        "evidence": "compileflow-private-held-out-intake-v1",
        "attestationSha256": sha256_file(attestation_path),
        "issuer": issuer,
        "issuedAt": issued_at,
        "corpusSealSha256": seal,
        "selectedTasks": len(sealed_tasks),
        "independentSource": True,
        "privateSource": True,
        "candidateUnseenBeforeFreeze": True,
        "verifierSealedBeforeExecution": True,
    }


def require_outside_repository(path: Path, label: str) -> None:
    try:
        path.relative_to(ROOT)
    except ValueError:
        return
    raise PairError(f"{label} must remain outside the CompileFlow repository")


def private_held_out_seal(
    manifest_path: Path,
    selected: list[str],
) -> tuple[dict[str, Any], list[dict[str, str]], str]:
    """Validates and hashes exactly the externally selected private held-out task bytes."""
    require_outside_repository(manifest_path, "private held-out manifest")
    try:
        manifest, manifest_root = load_manifest(manifest_path)
    except (BenchError, OSError) as error:
        raise PairError(f"invalid private held-out manifest: {error}") from error
    if manifest.get("purpose") != "held-out":
        raise PairError("private held-out manifest purpose must be held-out")
    task_ids = [task["id"] for task in manifest["tasks"]]
    chosen = selected or task_ids
    if len(chosen) != len(set(chosen)):
        raise PairError("selected private held-out tasks must be unique")
    unknown = sorted(set(chosen) - set(task_ids))
    if unknown:
        raise PairError(f"unknown private held-out task: {unknown[0]}")
    chosen_set = set(chosen)
    sealed_tasks: list[dict[str, str]] = []
    for task in manifest["tasks"]:
        if task["id"] not in chosen_set:
            continue
        contamination = task["contamination"]
        if (
            contamination["origin"] != "derived"
            or not contamination["trainingRisk"].startswith("private-")
        ):
            raise PairError(
                "private held-out tasks must be derived from a private source and declare private-* training risk",
            )
        prompt = (manifest_root / task["promptFile"]).resolve()
        sealed_tasks.append({
            "id": task["id"],
            "promptSha256": sha256_file(prompt),
            "repositoryTreeSha256": task["repository"]["treeSha256"],
        })
    manifest_sha256 = sha256_file(manifest_path)
    return manifest, sealed_tasks, sha256_json({
        "manifestSha256": manifest_sha256,
        "tasks": sealed_tasks,
    })


def seal_private_held_out(arguments: argparse.Namespace) -> int:
    """Writes an owner-private, external attestation without reading credentials or running a model."""
    manifest_path = Path(arguments.manifest).resolve()
    output = Path(arguments.output).resolve()
    require_outside_repository(output, "private held-out attestation")
    if output.exists() or output.is_symlink():
        raise PairError(f"attestation output already exists; refusing overwrite: {output}")
    if not output.parent.is_dir() or output.parent.is_symlink():
        raise PairError("attestation output parent must be an existing regular directory")
    issuer = bounded_identifier(arguments.issuer, "private held-out issuer")
    confirmations = {
        "independentSource": arguments.confirm_independent_source,
        "privateSource": arguments.confirm_private_source,
        "candidateUnseenBeforeFreeze": arguments.confirm_candidate_unseen_before_freeze,
        "verifierSealedBeforeExecution": arguments.confirm_verifier_sealed_before_execution,
    }
    if any(value is not True for value in confirmations.values()):
        raise PairError("all private held-out provenance confirmations are required")
    manifest, _sealed_tasks, seal = private_held_out_seal(manifest_path, arguments.task)
    attestation = {
        "schemaVersion": 1,
        "kind": "compileflow.private-held-out-attestation",
        "issuer": issuer,
        "issuedAt": utc_now(),
        "corpusId": manifest["corpusId"],
        "manifestSha256": sha256_file(manifest_path),
        "corpusSealSha256": seal,
        "assertions": confirmations,
    }
    descriptor = os.open(output, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        with os.fdopen(descriptor, "wb") as stream:
            stream.write(canonical(attestation) + b"\n")
    except BaseException:
        output.unlink(missing_ok=True)
        raise
    print(json.dumps({
        "attestation": str(output),
        "corpusId": manifest["corpusId"],
        "selectedTasks": len(arguments.task or manifest["tasks"]),
        "corpusSealSha256": seal,
        "credentialRead": False,
        "modelExecuted": False,
    }, ensure_ascii=False, indent=2))
    return 0


def product_adapter_default(
    profile: str,
    effort: str,
    adapter: Path = PRODUCT_ADAPTER,
    context_projection_arm: str | None = None,
    request_shape_arm: str | None = None,
    read_batch_arm: str | None = None,
    verification_guidance_arm: str | None = None,
    meter_runtime: dict[str, Any] | None = None,
) -> list[str]:
    result = [
        "bun", str(adapter),
        "--runtime-command", "mvn",
        "--runtime-cwd", str(ROOT),
        "--runtime-arg", "-q",
        "--runtime-arg", "-Dstyle.color=never",
        "--runtime-arg", "-Djansi.force=false",
        "--runtime-arg", "-pl",
        # Launch from the Product composition root. The generic App Server is
        # intentionally unaware of LongoCodeProductHost; the Product Host
        # module contributes that sole trusted ServiceLoader implementation.
        "--runtime-arg", ":longo-product-host",
        "--runtime-arg", "-Dexec.classpathScope=runtime",
        "--runtime-arg", "-Dexec.mainClass=io.github.ohyusu.longo.appserver.LongoAppServerMain",
        # exec:java otherwise waits up to 15 seconds for application daemon
        # threads after main returns. The App Protocol transport intentionally
        # enforces a shorter 10-second process-exit bound, so Maven's build-time
        # cleanup must not outlive an already accepted runtime/shutdown.
        "--runtime-arg", "-Dexec.cleanupDaemonThreads=false",
        "--runtime-arg", "-Dlongo.runtime.version=harnessbench-deepseek-pair-v1",
        "--runtime-arg", "exec:java",
        "--auto-approve-profile", profile,
        "--expected-provider", "deepseek",
        "--expected-reasoning-effort", effort,
    ]
    if meter_runtime is not None:
        marker = result.index("--auto-approve-profile")
        result = [*result[:2], "--runtime-command", meter_runtime["command"],
                  "--runtime-cwd", str(ROOT),
                  *[part for value in meter_runtime["arguments"] for part in ("--runtime-arg", value)],
                  *result[marker:]]
    if context_projection_arm is not None:
        result.extend(["--context-projection-arm", context_projection_arm])
    if request_shape_arm is not None:
        result.extend(["--request-shape-arm", request_shape_arm])
    if read_batch_arm is not None:
        result.extend(["--read-batch-arm", read_batch_arm])
    if verification_guidance_arm is not None:
        result.extend(["--verification-guidance-arm", verification_guidance_arm])
    return result


def adapter_execution_identity(argv: list[str], bundle: Path) -> dict[str, Any]:
    resolved_value = shutil.which(argv[0]) if "/" not in argv[0] else argv[0]
    executable = None if resolved_value is None else Path(resolved_value).resolve(strict=True)
    if executable is not None and (not executable.is_file() or not os.access(executable, os.X_OK)):
        raise PairError("Agent adapter executable is not an executable regular file")
    inputs: list[dict[str, Any]] = []
    for index, argument in enumerate(argv[1:], start=1):
        candidate = Path(argument[1:] if argument.startswith("@") else argument)
        if not candidate.is_absolute() or not candidate.exists():
            continue
        resolved = candidate.resolve(strict=True)
        if not resolved.is_file() or candidate.is_symlink():
            continue
        inputs.append({
            "argvIndex": index,
            "path": str(resolved),
            "sha256": sha256_file(resolved),
        })
    return {
        "adapterExecutableSha256": None if executable is None else sha256_file(executable),
        "adapterInputsSha256": sha256_json(inputs),
        "adapterBundleSha256": sha256_file(bundle),
    }


def require_exact_adapter_identities(plan: dict[str, Any]) -> None:
    arms = plan.get("arms")
    if not isinstance(arms, dict) or not arms:
        raise PairError("paid plan is missing adapter identities")
    for arm in arms.values():
        if (
            not isinstance(arm, dict)
            or any(
                not isinstance(arm.get(field), str)
                or re.fullmatch(r"[0-9a-f]{64}", arm[field]) is None
                for field in (
                    "adapterArgvSha256", "adapterExecutableSha256",
                    "adapterInputsSha256", "adapterBundleSha256",
                )
            )
        ):
            raise PairError("paid plan lacks an exact executable and bundled adapter identity")


def require_product_profile_binding(
    argv: list[str], effort: str, label: str, adapter: Path = PRODUCT_ADAPTER,
) -> None:
    if str(adapter) not in argv:
        raise PairError(f"{label} arm must use the first-party App Protocol adapter")
    expected = {
        "--expected-provider": "deepseek",
        "--expected-reasoning-effort": effort,
    }
    for flag, value in expected.items():
        indexes = [index for index, item in enumerate(argv) if item == flag]
        if len(indexes) != 1 or indexes[0] + 1 >= len(argv) or argv[indexes[0] + 1] != value:
            raise PairError(f"{label} adapter must bind {flag} {value}")


def ablation_experiment(arguments: argparse.Namespace) -> dict[str, dict[str, str]] | None:
    pair_kind = getattr(arguments, "pair_kind", "minimal-product")
    if pair_kind == "minimal-product":
        supplied = [
            getattr(arguments, name, None)
            for name in ("experiment_id", "experiment_variable", "baseline_arm", "candidate_arm")
        ]
        if any(value is not None for value in supplied):
            raise PairError("minimal-product pairs must not declare ablation metadata")
        return None
    if pair_kind != "product-ablation":
        raise PairError("pair kind must be minimal-product or product-ablation")
    experiment_id = getattr(arguments, "experiment_id", None)
    variable = getattr(arguments, "experiment_variable", None)
    baseline_arm = getattr(arguments, "baseline_arm", None)
    candidate_arm = getattr(arguments, "candidate_arm", None)
    if not all(isinstance(value, str) and value for value in (
        experiment_id, variable, baseline_arm, candidate_arm,
    )):
        raise PairError("product-ablation requires experiment id, variable, baseline arm and candidate arm")
    bounded_identifier(experiment_id, "experiment id")
    bounded_identifier(baseline_arm, "baseline experiment arm")
    bounded_identifier(candidate_arm, "candidate experiment arm")
    allowed_arms = {
        "context-projection": ("capacity-v1", "budget-aware-v1"),
        "request-shape": ("canonical-v1", "stable-task-prefix-v1"),
        "read-batch": ("serial-v1", "parallel-read-batch-v1"),
        "verification-guidance": (
            "accepted-evidence-v1",
            "product-scope-v2",
            "evidence-convergence-v3",
            "evidence-convergence-v4",
        ),
        "reasoning-effort": ("high", "max"),
    }
    if variable not in allowed_arms:
        raise PairError(
            "Product ablation variable must be context-projection, request-shape, read-batch, "
            "verification-guidance or reasoning-effort"
        )
    if baseline_arm not in allowed_arms[variable] or candidate_arm not in allowed_arms[variable]:
        raise PairError(f"invalid {variable} experiment arm")
    if baseline_arm == candidate_arm:
        raise PairError("paired experiment arms must be distinct")
    return {
        "baseline": {"id": experiment_id, "variable": variable, "arm": baseline_arm},
        "candidate": {"id": experiment_id, "variable": variable, "arm": candidate_arm},
    }


def paired_arm_orders(seed: int, corpus: str, tasks: list[str]) -> dict[str, list[str]]:
    start = hashlib.sha256(f"{seed}:{corpus}".encode("utf-8")).digest()[0] % 2
    return {
        task: (
            ["baseline", "candidate"]
            if (index + start) % 2 == 0
            else ["candidate", "baseline"]
        )
        for index, task in enumerate(tasks)
    }


def experiment_plan(arguments: argparse.Namespace, facts: dict[str, Any]) -> dict[str, Any]:
    require_supported_python()
    minimal_adapter = Path(getattr(arguments, "_minimal_adapter", MINIMAL_ADAPTER))
    product_adapter = Path(getattr(arguments, "_product_adapter", PRODUCT_ADAPTER))
    experiments = ablation_experiment(arguments)
    pair_kind = getattr(arguments, "pair_kind", "minimal-product")
    def effort_for(arm: str) -> str:
        if experiments is not None and experiments[arm]["variable"] == "reasoning-effort":
            return experiments[arm]["arm"]
        return arguments.reasoning_effort

    def experiment_adapter(arm: str) -> list[str]:
        assert experiments is not None
        variable = experiments["baseline"]["variable"]
        experiment_arm = experiments[arm]["arm"]
        return product_adapter_default(
            arguments.execution_profile,
            effort_for(arm),
            product_adapter,
            experiment_arm if variable == "context-projection" else None,
            experiment_arm if variable == "request-shape" else None,
            experiment_arm if variable == "read-batch" else None,
            experiment_arm if variable == "verification-guidance" else None,
            meter_runtime=getattr(arguments, "_provider_meter_runtime", None),
        )

    baseline_default = (
        ["bun", str(minimal_adapter)]
        if experiments is None
        else experiment_adapter("baseline")
    )
    baseline = adapter_argv(arguments.baseline_adapter_argv, baseline_default, "--baseline-adapter-argv")
    candidate = adapter_argv(
        arguments.candidate_adapter_argv,
        product_adapter_default(
            arguments.execution_profile,
            arguments.reasoning_effort,
            product_adapter,
            meter_runtime=getattr(arguments, "_provider_meter_runtime", None),
        ) if experiments is None else experiment_adapter("candidate"),
        "--candidate-adapter-argv",
    )
    if experiments is not None:
        require_product_profile_binding(baseline, effort_for("baseline"), "baseline", product_adapter)
    require_product_profile_binding(candidate, effort_for("candidate"), "candidate", product_adapter)
    provider = bounded_identifier(arguments.provider_fingerprint, "provider fingerprint")
    execution_profile = bounded_identifier(arguments.execution_profile, "execution profile")
    network_policy = bounded_identifier(arguments.network_policy, "network policy")
    toolchain = bounded_identifier(arguments.toolchain_fingerprint, "toolchain fingerprint")
    baseline_revision = bounded_identifier(arguments.baseline_revision, "baseline revision")
    candidate_revision = bounded_identifier(arguments.candidate_revision, "candidate revision")
    reasoning_ablation = experiments is not None \
        and experiments["baseline"]["variable"] == "reasoning-effort"
    if reasoning_ablation and "materializedMetadataSha256" not in facts:
        raise PairError("reasoning-effort ablation requires the independently verified PolyBench envelope")
    if reasoning_ablation and baseline_revision != candidate_revision:
        raise PairError("reasoning-effort ablation must use the same Product revision in both arms")
    effort_by_arm = {arm: effort_for(arm) for arm in ("baseline", "candidate")}
    provider_fingerprint_by_arm = {
        arm: f"{provider}:thinking-{effort}:max-output-{arguments.max_output_tokens}"
        for arm, effort in effort_by_arm.items()
    }
    effective_provider = (
        f"{provider}:thinking-{arguments.reasoning_effort}:max-output-{arguments.max_output_tokens}"
        if not reasoning_ablation else
        f"{provider}:thinking-{effort_by_arm['baseline']}-vs-{effort_by_arm['candidate']}:"
        f"max-output-{arguments.max_output_tokens}"
    )
    if len(effective_provider) > 512:
        raise PairError("effective provider fingerprint exceeds 512 characters")
    meter = provider_meter_configuration(arguments)
    arm_order = paired_arm_orders(arguments.seed, facts["corpusId"], facts["tasks"])
    baseline_identity = adapter_execution_identity(
        baseline, minimal_adapter if experiments is None else product_adapter,
    )
    candidate_identity = adapter_execution_identity(candidate, product_adapter)
    return {
        "schemaVersion": 1,
        "kind": "compileflow.deepseek-pair-plan",
        "pairKind": pair_kind,
        "generatedAt": utc_now(),
        "manifest": facts,
        "modelProfile": {
            "provider": "deepseek",
            "model": arguments.model,
            "reasoningEffort": "varied" if reasoning_ablation else arguments.reasoning_effort,
            **({"reasoningEffortByArm": effort_by_arm} if reasoning_ablation else {}),
            **({"providerFingerprintByArm": provider_fingerprint_by_arm} if reasoning_ablation else {}),
            "maxOutputTokens": arguments.max_output_tokens,
            "providerFingerprint": effective_provider,
            "providerSeedSupported": False,
        },
        "execution": {
            "seedLabel": arguments.seed,
            **({"resources": polybench_resources(arguments)}
               if "materializedMetadataSha256" in facts else {}),
            "executionProfile": execution_profile,
            "networkPolicy": network_policy,
            "toolchainFingerprint": toolchain,
            "budgetComparability": unverified_run_budget(),
            "armOrderByTask": arm_order,
            "providerBoundaryMeter": (
                {"enabled": False}
                if meter is None
                else {
                    "enabled": True,
                    "upstreamOrigin": meter["upstreamOrigin"],
                    "logicalEndpoint": meter["logicalEndpoint"],
                    "pricing": meter["pricing"],
                    "requestBudget": meter["requestBudget"],
                    "capabilitySource": "original-product-provider-configuration",
                    "feeBoundTrusted": False,
                }
            ),
        },
        "arms": {
            "baseline": {
                "harness": "minimal-shell" if experiments is None else "longo-app-protocol",
                "revision": baseline_revision,
                "variant": "unrestricted-shell-one-tool"
                if experiments is None else "java-authoritative-code-product",
                "adapterArgvSha256": sha256_json(baseline),
                **baseline_identity,
                **({} if experiments is None or not hasattr(arguments, "_provider_meter_runtime") else {
                    "providerMeterHostManifestSha256": arguments._provider_meter_runtime["manifestSha256"],
                }),
                **({} if experiments is None else {"experiment": experiments["baseline"]}),
            },
            "candidate": {
                "harness": "longo-app-protocol",
                "revision": candidate_revision,
                "variant": "java-authoritative-code-product",
                "adapterArgvSha256": sha256_json(candidate),
                **candidate_identity,
                **({} if not hasattr(arguments, "_provider_meter_runtime") else {
                    "providerMeterHostManifestSha256": arguments._provider_meter_runtime["manifestSha256"],
                }),
                **({} if experiments is None else {"experiment": experiments["candidate"]}),
            },
        },
        "_adapterArgv": {"baseline": baseline, "candidate": candidate},
    }


def pair_plan(arguments: argparse.Namespace) -> dict[str, Any]:
    manifest = Path(arguments.manifest).resolve()
    facts = manifest_facts(manifest, arguments.purpose, arguments.task)
    plan = experiment_plan(arguments, facts)
    return admit_candidate_first_fail_fast(arguments, plan)


def admit_candidate_first_fail_fast(
    arguments: argparse.Namespace,
    plan: dict[str, Any],
) -> dict[str, Any]:
    if getattr(arguments, "candidate_first_fail_fast", False):
        if plan["pairKind"] != "product-ablation" or len(plan["manifest"]["tasks"]) != 1:
            raise PairError("candidate-first fail-fast requires one-task product-ablation")
        task = plan["manifest"]["tasks"][0]
        if plan["execution"]["armOrderByTask"][task][0] != "candidate":
            raise PairError("candidate-first fail-fast requires a seed whose first arm is candidate")
        plan["execution"]["candidateFailureStopsPair"] = True
    return plan


def polybench_facts(materialized_value: str, selected: list[str]) -> dict[str, Any]:
    materialized = Path(materialized_value).resolve()
    if not materialized.is_dir() or materialized.is_symlink():
        raise PairError(f"required materialized PolyBench directory is unavailable: {materialized}")
    verifier = materialized / "verifier"
    if not verifier.is_dir() or verifier.is_symlink():
        raise PairError("materialized PolyBench verifier directory is unavailable")
    available: list[str] = []
    for path in sorted(verifier.iterdir()):
        if path.is_symlink() or not path.is_file() or path.suffix != ".json":
            raise PairError(f"materialized PolyBench verifier contains an unsafe entry: {path.name}")
        available.append(bounded_identifier(path.stem, "task identity"))
    if not available or len(set(available)) != len(available):
        raise PairError("materialized PolyBench task identities are empty or duplicate")
    chosen = selected or available
    if len(set(chosen)) != len(chosen):
        raise PairError("selected tasks must be unique")
    unknown = sorted(set(chosen) - set(available))
    if unknown:
        raise PairError(f"unknown PolyBench task: {unknown[0]}")
    metadata_digest = ""
    corpus_id = ""
    for task in chosen:
        try:
            metadata, _, observed_metadata_digest, _ = load_contract(materialized, task)
        except (EvaluationError, OSError) as error:
            raise PairError(f"invalid materialized PolyBench contract: {error}") from error
        if metadata.get("purpose") != "development":
            raise PairError("the public PolyBench evaluator is development-only")
        if metadata["contamination"].get("benchmarkEligible") is not False:
            raise PairError("public PolyBench development tasks must not claim held-out eligibility")
        if metadata_digest and metadata_digest != observed_metadata_digest:
            raise PairError("materialized PolyBench metadata changed between task contracts")
        metadata_digest = observed_metadata_digest
        observed_corpus = bounded_identifier(metadata["corpusId"], "corpus identity")
        if corpus_id and corpus_id != observed_corpus:
            raise PairError("materialized PolyBench task contracts disagree on corpus identity")
        corpus_id = observed_corpus
    return {
        "corpusId": corpus_id,
        "purpose": "development",
        "materializedMetadataSha256": metadata_digest,
        "tasks": chosen,
    }


def polybench_plan(arguments: argparse.Namespace) -> dict[str, Any]:
    plan = experiment_plan(
        arguments,
        polybench_facts(arguments.materialized, arguments.task),
    )
    return admit_candidate_first_fail_fast(arguments, plan)


def polybench_resources(arguments: argparse.Namespace) -> dict[str, Any]:
    resources = {
        "cpus": getattr(arguments, "cpus", "4"),
        "memory": getattr(arguments, "memory", "12g"),
        "pids": getattr(arguments, "pids", 2048),
    }
    try:
        validate_resource_limits(**resources)
    except EvaluationError as error:
        raise PairError(f"invalid PolyBench resource limits: {error}") from error
    return resources


def polybench_screen_plan(arguments: argparse.Namespace) -> dict[str, Any]:
    facts = polybench_facts(arguments.materialized, arguments.task)
    if len(facts["tasks"]) != 1:
        raise PairError("Product screen requires exactly one development task")
    paired = experiment_plan(arguments, facts)
    execution = {
        key: value for key, value in paired["execution"].items()
        if key != "armOrderByTask"
    }
    execution["screen"] = {
        "singleProductArm": True,
        "pairedComparison": False,
        "promotionEligible": False,
        "selectionUse": "diagnostic-only",
    }
    return {
        "schemaVersion": 1,
        "kind": "compileflow.deepseek-product-screen-plan",
        "generatedAt": paired["generatedAt"],
        "manifest": paired["manifest"],
        "modelProfile": paired["modelProfile"],
        "execution": execution,
        "arms": {"candidate": paired["arms"]["candidate"]},
        "_adapterArgv": {"candidate": paired["_adapterArgv"]["candidate"]},
    }


def offline_admission_plan_facts(
    admission: dict[str, Any],
    plan: dict[str, Any],
    runtime_value: str,
) -> dict[str, Any]:
    """Bind paid model execution to independently reverified offline readiness."""
    manifest = plan.get("manifest")
    if not isinstance(manifest, dict):
        raise PairError("PolyBench plan is missing its manifest")
    expected_tasks = sorted(manifest.get("tasks", []))
    corpus = admission.get("corpus")
    tasks = admission.get("tasks")
    counts = admission.get("counts")
    if (admission.get("schemaVersion") != 1
            or admission.get("evidence") != "longo-polybench-offline-admission-v2"
            or not isinstance(admission.get("admissionRevision"), str)
            or not isinstance(corpus, dict)
            or not isinstance(tasks, list)
            or not isinstance(counts, dict)
            or admission.get("allInputsFullyReverified") is not True
            or admission.get("allOfflineEnvelopeReady") is not True
            or admission.get("allPromptVerifierContractsAligned") is not True
            or admission.get("allModelTrialEligible") is not True
            or admission.get("taskSuccessEvaluated") is not False
            or admission.get("modelResults") != 0):
        raise PairError("offline admission is incomplete or claims model/task results")
    if (corpus.get("id") != manifest.get("corpusId")
            or corpus.get("metadataSha256") != manifest.get("materializedMetadataSha256")):
        raise PairError("offline admission belongs to a different materialized corpus")
    observed_tasks = sorted(
        item.get("taskId") for item in tasks if isinstance(item, dict)
    )
    if len(observed_tasks) != len(tasks) or observed_tasks != expected_tasks:
        raise PairError("offline admission must cover exactly the selected paid tasks")
    if (counts.get("admittedTasks") != len(expected_tasks)
            or counts.get("officialImagesEligibleForModelTrial") != len(expected_tasks)):
        raise PairError("offline admission task counts do not match the paid plan")
    try:
        runtime = Path(runtime_value).absolute().resolve(strict=True)
    except OSError as error:
        raise PairError("paid PolyBench runtime is unavailable") from error
    runtime_digest = sha256_file(runtime)
    execution = plan.get("execution")
    planned_resources = execution.get("resources") if isinstance(execution, dict) else None
    if not isinstance(planned_resources, dict):
        raise PairError("PolyBench plan is missing its OCI resource limits")
    task_evidence: list[dict[str, Any]] = []
    for item in tasks:
        item_runtime = item.get("runtime")
        prompt_verifier_contract = item.get("promptVerifierContract")
        if (item.get("preparationReady") is not True
                or item.get("offlineEnvelopeReady") is not True
                or item.get("contractReviewReady") is not True
                or item.get("modelTrialEligible") is not True
                or item.get("taskSuccessEvaluated") is not False
                or item.get("modelResults") != 0
                or not isinstance(prompt_verifier_contract, dict)
                or prompt_verifier_contract.get("disposition") != "ALIGNED"
                or prompt_verifier_contract.get("reviewReady") is not True
                or prompt_verifier_contract.get("modelTrialEligible") is not True
                or not isinstance(item_runtime, dict)
                or item_runtime.get("clientSha256") != runtime_digest):
            raise PairError("offline admission is not ready for the selected runtime")
        if canonical(item.get("resourceLimits")) != canonical(planned_resources):
            raise PairError(f"offline verification resource limits differ from the plan for {item['taskId']}")
        task_evidence.append({
            "taskId": item["taskId"],
            "resourceLimits": item["resourceLimits"],
            "offlineEnvelopeSha256": item.get("offlineEnvelopeSha256"),
            "preparationSha256": item.get("preparationSha256"),
            "verificationSha256": item.get("verificationSha256"),
            "dependencyHydrationSha256": item.get(
                "dependencyHydrationSha256", ""
            ),
            "dependencyCacheTreeSha256": item.get(
                "dependencyCacheTreeSha256", ""
            ),
        })
    return {
        "evidence": admission["evidence"],
        "admissionRevision": admission["admissionRevision"],
        "admissionSha256": sha256_json(admission),
        "runtimeSha256": runtime_digest,
        "tasks": task_evidence,
        "modelResults": 0,
    }


def hydrated_maven_cache_paths(arguments: argparse.Namespace) -> dict[str, Path]:
    values = getattr(arguments, "hydrated_maven_cache", [])
    if not isinstance(values, list):
        raise PairError("--hydrated-maven-cache values must be repeated TASK=PATH entries")
    result: dict[str, Path] = {}
    for value in values:
        if not isinstance(value, str) or value.count("=") != 1:
            raise PairError("--hydrated-maven-cache must use exact TASK=PATH syntax")
        task, path_value = value.split("=", 1)
        bounded_identifier(task, "hydrated Maven cache task identity")
        candidate = Path(path_value)
        if not candidate.is_absolute() or candidate.is_symlink():
            raise PairError("hydrated Maven cache paths must be absolute non-symlinks")
        try:
            resolved = candidate.resolve(strict=True)
        except OSError as error:
            raise PairError(f"hydrated Maven cache is unavailable for {task}") from error
        if not resolved.is_dir() or task in result:
            raise PairError("hydrated Maven cache tasks must be unique directories")
        result[task] = resolved
    return result


def verified_offline_admission(
    arguments: argparse.Namespace,
    plan: dict[str, Any],
) -> dict[str, Any]:
    evidence = getattr(arguments, "offline_evidence", None)
    if not isinstance(evidence, list) or not evidence:
        raise PairError("paid PolyBench runs require --offline-evidence for every selected task")
    try:
        admission = admit_offline_envelopes(argparse.Namespace(
            materialized=Path(arguments.materialized),
            evidence=[Path(path) for path in evidence],
        ))
    except (EvaluationError, OSError) as error:
        raise PairError(f"offline admission failed before model execution: {error}") from error
    facts = offline_admission_plan_facts(admission, plan, arguments.runtime)
    cache_paths = hydrated_maven_cache_paths(arguments)
    admitted = {
        item["taskId"]: item for item in admission["tasks"] if isinstance(item, dict)
    }
    if set(cache_paths) - set(admitted):
        raise PairError("hydrated Maven cache contains an unselected task")
    materialized = Path(arguments.materialized).resolve(strict=True)
    for task, item in admitted.items():
        evidence_digest = item.get("dependencyHydrationSha256", "")
        cache_digest = item.get("dependencyCacheTreeSha256", "")
        path = cache_paths.get(task)
        if evidence_digest:
            if path is None:
                raise PairError(f"paid PolyBench task requires hydrated Maven cache: {task}")
            try:
                metadata, verifier, metadata_digest, task_digest = load_contract(
                    materialized, task
                )
                _, hydration = load_hydrated_maven_cache(
                    path,
                    materialized,
                    metadata,
                    verifier,
                    metadata_digest,
                    task_digest,
                )
            except (EvaluationError, HydrationArtifactError, OSError) as error:
                raise PairError(
                    f"hydrated Maven cache failed paid admission for {task}: {error}"
                ) from error
            if (
                hydration is None
                or hydration["evidenceSha256"] != evidence_digest
                or hydration["cacheTreeSha256"] != cache_digest
            ):
                raise PairError(f"hydrated Maven cache drifted for paid task: {task}")
        elif path is not None:
            raise PairError(f"offline admission does not bind a hydrated cache: {task}")
    arguments._hydrated_maven_cache_by_task = cache_paths
    return facts


def bench_run_command(
    arguments: argparse.Namespace,
    plan: dict[str, Any],
    task: str,
    arm: str,
    output: Path,
) -> list[str]:
    arm_facts = plan["arms"][arm]
    command = [
        sys.executable, str(BENCH), "run",
        "--manifest", str(Path(arguments.manifest).resolve()),
        "--task", task,
        "--output", str(output),
        "--harness", arm_facts["harness"],
        "--harness-revision", arm_facts["revision"],
        "--variant", arm_facts["variant"],
        "--model", arguments.model,
        "--provider-fingerprint", plan["modelProfile"]["providerFingerprint"],
        "--seed", str(arguments.seed),
        "--execution-profile", arguments.execution_profile,
        "--network-policy", arguments.network_policy,
        "--toolchain-fingerprint", arguments.toolchain_fingerprint,
        "--adapter-argv", json.dumps(plan["_adapterArgv"][arm], separators=(",", ":")),
    ]
    for name in allowed_provider_environment(arguments):
        command.extend(["--allow-env", name])
    experiment = arm_facts.get("experiment")
    if experiment is not None:
        command.extend([
            "--experiment-id", experiment["id"],
            "--experiment-variable", experiment["variable"],
            "--experiment-arm", experiment["arm"],
        ])
    return command


def run_process(
    command: list[str],
    stdout: Path,
    allow_unresolved: bool = False,
    environment: dict[str, str] | None = None,
) -> None:
    with stdout.open("xb") as output:
        result = subprocess.run(
            command,
            stdin=subprocess.DEVNULL,
            stdout=output,
            stderr=subprocess.STDOUT,
            check=False,
            env=environment,
        )
    if result.returncode == 0:
        return
    if allow_unresolved and result.returncode == 1:
        return
    raise PairError(f"subprocess failed with exit {result.returncode}: {command[1]}")


def build_environment() -> dict[str, str]:
    environment: dict[str, str] = {}
    for name in ("PATH", "JAVA_HOME", "MAVEN_OPTS", "LANG", "LC_ALL", "TMPDIR"):
        value = os.environ.get(name)
        if value:
            environment[name] = value
    environment.setdefault("PATH", os.defpath)
    environment["HOME"] = str(Path.home())
    return environment


def bundle_first_party_adapters(arguments: argparse.Namespace, output: Path) -> None:
    if arguments.baseline_adapter_argv is not None or arguments.candidate_adapter_argv is not None:
        raise PairError(
            "paired runs require the bundled first-party adapters; custom adapter argv is plan-only"
        )
    adapters = output / "adapters"
    adapters.mkdir(mode=0o700)
    minimal = adapters / "minimal-shell-adapter.js"
    product = adapters / "app-protocol-adapter.js"
    environment = build_environment()
    run_process(
        ["bun", "build", str(MINIMAL_ADAPTER), "--target=bun", "--outfile", str(minimal)],
        output / "minimal-adapter-build.stdout",
        environment=environment,
    )
    run_process(
        ["bun", "build", str(PRODUCT_ADAPTER), "--target=bun", "--outfile", str(product)],
        output / "product-adapter-build.stdout",
        environment=environment,
    )
    if not minimal.is_file() or minimal.is_symlink() or not product.is_file() or product.is_symlink():
        raise PairError("Bun did not produce regular self-contained adapter artifacts")
    arguments._minimal_adapter = minimal.resolve(strict=True)
    arguments._product_adapter = product.resolve(strict=True)
    if provider_meter_enabled(arguments):
        arguments._provider_meter_runtime = bundle_provider_meter_host(output)


def _runtime_input_identity(path: Path) -> dict[str, Any]:
    resolved = path.resolve(strict=True)
    if resolved.is_file():
        return {"path": str(resolved), "kind": "file", "sha256": sha256_file(resolved)}
    if not resolved.is_dir():
        raise PairError("Provider meter runtime input is not a regular file or class directory")
    files = []
    for item in sorted(resolved.rglob("*")):
        if item.is_symlink():
            raise PairError("Provider meter runtime class directory contains a symlink")
        if item.is_file():
            files.append({"path": item.relative_to(resolved).as_posix(), "sha256": sha256_file(item)})
    if not files:
        raise PairError("Provider meter runtime class directory is empty")
    return {"path": str(resolved), "kind": "directory", "files": len(files), "sha256": sha256_json(files)}


def _provider_meter_literal_classpath_path(path: Path) -> None:
    try:
        require_literal_classpath_path(path)
    except ValueError as error:
        raise PairError(f"Provider meter {error}") from error


def _provider_meter_classpath_entries(value: str) -> list[Path]:
    parts = value.split(os.pathsep)
    if any(not part for part in parts):
        raise PairError("Provider meter Host classpath must not contain empty entries")
    entries = [Path(part).resolve(strict=True) for part in parts]
    if len(entries) != len(set(entries)):
        raise PairError("Provider meter Host requires an exact non-duplicated runtime classpath")
    for entry in entries:
        _provider_meter_literal_classpath_path(entry)
    return entries


def bundle_provider_meter_host(output: Path, runtime_classpath: str | None = None) -> dict[str, Any]:
    """Fresh-compile the eval-only composition against the actual Product runtime."""
    adapters = (output / "adapters").resolve()
    artifact = adapters / "provider-meter-host.jar"
    _provider_meter_literal_classpath_path(artifact)
    entries = None if runtime_classpath is None else _provider_meter_classpath_entries(runtime_classpath)
    adapters.mkdir(mode=0o700, exist_ok=True)
    environment = build_environment()
    def execute(command: list[str], name: str) -> None:
        with (output / name).open("xb") as log:
            result = subprocess.run(
                command, cwd=ROOT, env=environment, stdin=subprocess.DEVNULL,
                stdout=log, stderr=subprocess.STDOUT, check=False,
            )
        if result.returncode != 0:
            raise PairError(f"Provider meter Host build failed: {name}")
    if runtime_classpath is None:
        dependencies = adapters / "product-runtime.classpath"
        execute([
            "mvn", "-q", "-pl", ":longo-product-host",
            "-DincludeScope=runtime", f"-Dmdep.outputFile={dependencies}",
            "dependency:build-classpath",
        ], "provider-meter-classpath.stdout")
        runtime_classpath = str(ROOT / "product/longo-product-host/target/classes") \
            + os.pathsep + dependencies.read_text(encoding="utf-8").strip()
        entries = _provider_meter_classpath_entries(runtime_classpath)
    assert entries is not None
    before = [_runtime_input_identity(path) for path in entries]
    source = ROOT / "evals/code/provider-meter-host-src/ProviderMeterProductHost.java"
    classes = adapters / "provider-meter-host-classes"
    classes.mkdir(mode=0o700)
    def jdk_tool(name: str) -> str:
        java_home = environment.get("JAVA_HOME")
        found = str(Path(java_home) / "bin" / name) if java_home else shutil.which(name)
        if found is None or not Path(found).is_file():
            raise PairError(f"Provider meter Host requires {name}")
        return str(Path(found).resolve(strict=True))
    java, javac, jar = (jdk_tool(name) for name in ("java", "javac", "jar"))
    execute([javac, "--release", "17", "-cp", os.pathsep.join(map(str, entries)),
             "-d", str(classes), str(source)], "provider-meter-host-javac.stdout")
    execute([jar, "--create", "--file", str(artifact), "-C", str(classes), "."],
            "provider-meter-host-jar.stdout")
    after = [_runtime_input_identity(path) for path in entries]
    if before != after:
        raise PairError("Product runtime changed while compiling the evaluation Host")
    arguments = [
        "-Dlongo.appserver.host=io.github.ohyusu.longo.evals.ProviderMeterProductHost",
        "-Dlongo.runtime.version=harnessbench-deepseek-pair-meter-v1",
        "--class-path", os.pathsep.join([str(artifact), *map(str, entries)]),
        "io.github.ohyusu.longo.appserver.LongoAppServerMain",
    ]
    def argument_line(value: str) -> str:
        if any(character in value for character in "\r\n\0"):
            raise PairError("Provider meter Java argument contains a forbidden control character")
        return '"' + value.replace("\\", "\\\\").replace('"', '\\"') + '"'
    argument_file = adapters / "provider-meter-java.args"
    argument_file.write_text("\n".join(argument_line(value) for value in arguments) + "\n", encoding="utf-8")
    inputs = [*after, *(_runtime_input_identity(path) for path in
                        (source, artifact, argument_file, Path(java)))]
    manifest = {"schemaVersion": 1, "kind": "compileflow.eval-provider-meter-host",
                "inputs": inputs, "sourceSha256": sha256_file(source),
                "artifactSha256": sha256_file(artifact),
                "capabilitySource": "original-product-provider-configuration",
                "transportSource": "evaluation-owned-loopback-route",
                "feeBoundTrusted": False}
    manifest_path = adapters / "provider-meter-host.json"
    manifest_path.write_bytes(canonical(manifest) + b"\n")
    return {"command": java, "arguments": ["@" + str(argument_file)],
            "manifest": str(manifest_path), "manifestSha256": sha256_file(manifest_path)}


def verify_provider_meter_host(arguments: argparse.Namespace) -> None:
    runtime = getattr(arguments, "_provider_meter_runtime", None)
    if not isinstance(runtime, dict):
        raise PairError("Provider meter execution requires the freshly bundled evaluation Host")
    manifest_path = Path(runtime["manifest"])
    if sha256_file(manifest_path) != runtime["manifestSha256"]:
        raise PairError("Provider meter Host manifest changed after planning")
    manifest = load_json(manifest_path)
    if [_runtime_input_identity(Path(row["path"])) for row in manifest["inputs"]] != manifest["inputs"]:
        raise PairError("Provider meter Host runtime changed after planning")


def verify_product_protocol_before_credential(output: Path) -> None:
    """Exercise the real Java terminal event through the TypeScript parser."""
    run_process(
        ["sh", str(PRODUCT_PROTOCOL_GATE)],
        output / "product-protocol-gate.stdout",
        environment=build_environment(),
    )


def credential_from_file(value: str) -> str:
    path = Path(value)
    if not path.is_absolute():
        raise PairError("--credential-file must be an absolute path")
    flags = os.O_RDONLY | getattr(os, "O_CLOEXEC", 0) | getattr(os, "O_NOFOLLOW", 0)
    try:
        descriptor = os.open(path, flags)
    except OSError as error:
        raise PairError("--credential-file must be an available owner-private regular file") from error
    try:
        facts = os.fstat(descriptor)
        if (not stat.S_ISREG(facts.st_mode)
                or facts.st_uid != os.geteuid()
                or stat.S_IMODE(facts.st_mode) & 0o077
                or facts.st_size < 1
                or facts.st_size > 16_385):
            raise PairError("--credential-file must be an owner-private regular file of at most 16385 bytes")
        raw = os.read(descriptor, 16_386)
    finally:
        os.close(descriptor)
    return credential_from_bytes(raw, "--credential-file")


def credential_from_stdin() -> str:
    if sys.stdin.isatty():
        raise PairError("--credential-stdin requires a non-interactive pipe")
    raw = sys.stdin.buffer.read(16_386)
    return credential_from_bytes(raw, "--credential-stdin")


def credential_from_bytes(raw: bytes, source: str) -> str:
    if len(raw) > 16_385:
        raise PairError(f"{source} exceeds 16385 bytes")
    if raw.endswith(b"\n"):
        raw = raw[:-1]
    try:
        credential = raw.decode("utf-8")
    except UnicodeError as error:
        raise PairError(f"{source} must contain one UTF-8 credential") from error
    if not credential or len(credential) > 16_384 or any(char in credential for char in "\r\n\0"):
        raise PairError(f"{source} must contain one bounded credential line")
    return credential


def require_model_environment(arguments: argparse.Namespace) -> None:
    credential = os.environ.get("DEEPSEEK_API_KEY", "")
    credential_file = getattr(arguments, "credential_file", None)
    credential_stdin = getattr(arguments, "credential_stdin", False) is True
    configured_sources = int(bool(credential)) + int(credential_file is not None) + int(credential_stdin)
    if configured_sources > 1:
        raise PairError("use exactly one of DEEPSEEK_API_KEY, --credential-file, or --credential-stdin")
    if credential_file is not None:
        credential = credential_from_file(credential_file)
        # The secret enters the process environment only after every offline
        # task envelope has been reverified. It is never placed in argv or
        # persisted evidence, and only explicitly allow-listed Provider
        # subprocesses inherit it.
        os.environ["DEEPSEEK_API_KEY"] = credential
    elif credential_stdin:
        credential = credential_from_stdin()
        os.environ["DEEPSEEK_API_KEY"] = credential
    if not credential or len(credential) > 16_384 or any(char in credential for char in "\r\n\0"):
        raise PairError("DEEPSEEK_API_KEY must be a bounded single-line credential")
    existing_effort = os.environ.get("LONGO_DEEPSEEK_REASONING_EFFORT")
    reasoning_ablation = getattr(arguments, "experiment_variable", None) == "reasoning-effort"
    if reasoning_ablation and existing_effort is not None:
        raise PairError("ambient DeepSeek reasoning effort conflicts with a per-arm paired plan")
    if not reasoning_ablation and existing_effort not in (None, arguments.reasoning_effort):
        raise PairError("ambient DeepSeek reasoning effort conflicts with the paired plan")
    existing_tokens = os.environ.get("LONGO_MAX_OUTPUT_TOKENS")
    if existing_tokens not in (None, str(arguments.max_output_tokens)):
        raise PairError("ambient max output tokens conflict with the paired plan")
    if not reasoning_ablation:
        os.environ["LONGO_DEEPSEEK_REASONING_EFFORT"] = arguments.reasoning_effort
    os.environ["LONGO_MAX_OUTPUT_TOKENS"] = str(arguments.max_output_tokens)


def planned_reasoning_effort(plan: dict[str, Any], arm: str) -> str:
    profile = plan.get("modelProfile")
    if not isinstance(profile, dict):
        raise PairError("paired plan is missing its model profile")
    by_arm = profile.get("reasoningEffortByArm")
    effort = by_arm.get(arm) if isinstance(by_arm, dict) else profile.get("reasoningEffort")
    if effort not in ("high", "max"):
        raise PairError(f"{arm} arm has no exact reasoning effort")
    return effort


def planned_provider_fingerprint(plan: dict[str, Any], arm: str) -> str:
    profile = plan.get("modelProfile")
    if not isinstance(profile, dict):
        raise PairError("paired plan is missing its model profile")
    by_arm = profile.get("providerFingerprintByArm")
    fingerprint = by_arm.get(arm) if isinstance(by_arm, dict) else profile.get("providerFingerprint")
    if not isinstance(fingerprint, str) or not fingerprint:
        raise PairError(f"{arm} arm has no exact Provider fingerprint")
    return fingerprint


def arm_model_environment(
    arguments: argparse.Namespace,
    plan: dict[str, Any],
    arm: str,
    environment: dict[str, str] | None,
) -> dict[str, str]:
    result = dict(os.environ if environment is None else environment)
    result["LONGO_DEEPSEEK_REASONING_EFFORT"] = planned_reasoning_effort(plan, arm)
    result["LONGO_MAX_OUTPUT_TOKENS"] = str(arguments.max_output_tokens)
    return result


def provider_meter_enabled(arguments: argparse.Namespace) -> bool:
    return getattr(arguments, "provider_meter", False) is True


def provider_meter_configuration(arguments: argparse.Namespace) -> dict[str, Any] | None:
    enabled = provider_meter_enabled(arguments)
    upstream = getattr(arguments, "provider_upstream_base_url", None)
    request_limits = (
        getattr(arguments, "provider_max_requests_per_arm", None),
        getattr(arguments, "provider_max_requests_total", None),
    )
    if any(value is not None for value in request_limits):
        if not enabled or any(type(value) is not int or value < 1 for value in request_limits):
            raise PairError("Provider request limits require --provider-meter and two explicit positive integers")
        if arguments.model != "deepseek-flash":
            raise PairError("The fixed request-budget profile currently requires canonical deepseek-flash")
    prices = (
        getattr(arguments, "provider_price_uncached_input_per_million", None),
        getattr(arguments, "provider_price_cache_hit_per_million", None),
        getattr(arguments, "provider_price_output_per_million", None),
        getattr(arguments, "provider_price_currency", None),
        getattr(arguments, "provider_price_source", None),
        getattr(arguments, "provider_price_schedule", None),
    )
    if not enabled:
        if upstream is not None or any(value is not None for value in prices):
            raise PairError("Provider meter upstream and pricing require --provider-meter")
        return None
    effective_upstream = upstream or os.environ.get("LONGO_BASE_URL") or "https://api.deepseek.com"
    try:
        meter = ProviderMeter(effective_upstream)
        origin = meter.snapshot()["upstreamOrigin"]
    except MeterError as error:
        raise PairError(str(error)) from error
    pricing = None
    if any(value is not None for value in prices):
        if not all(isinstance(value, str) and value for value in prices):
            raise PairError("Provider meter prices, currency, source and schedule must be supplied together")
        try:
            parsed = Pricing.create(*prices)
        except MeterError as error:
            raise PairError(str(error)) from error
        pricing = {
            "uncachedInputPerMillion": format(parsed.uncached_input_per_million, "f"),
            "cacheHitPerMillion": format(parsed.cache_hit_per_million, "f"),
            "outputPerMillion": format(parsed.output_per_million, "f"),
            "currency": parsed.currency,
            "source": parsed.source,
            "schedule": parsed.schedule,
        }
    return {
        "enabled": True,
        "upstream": effective_upstream,
        "logicalEndpoint": effective_upstream if upstream or os.environ.get("LONGO_BASE_URL") else "default",
        "upstreamOrigin": origin,
        "pricing": pricing,
        "requestBudget": None if request_limits == (None, None) else {
            "perArmRequestLimit": request_limits[0],
            "totalRequestLimit": request_limits[1],
            "scope": "physical-chat-dispatches-including-retry-title-compaction",
            "feeBoundTrusted": False,
        },
    }


def allowed_provider_environment(arguments: argparse.Namespace | None = None) -> list[str]:
    names = [
        "DEEPSEEK_API_KEY",
        "LONGO_DEEPSEEK_REASONING_EFFORT",
        "LONGO_MAX_OUTPUT_TOKENS",
    ]
    if os.environ.get("LONGO_BASE_URL") or (
        arguments is not None and provider_meter_enabled(arguments)
    ):
        names.append("LONGO_BASE_URL")
    if arguments is not None and provider_meter_enabled(arguments):
        names.extend(["LONGO_EVAL_PROVIDER_ORIGIN", "LONGO_EVAL_PROVIDER_MODEL"])
    return names


def provider_pricing(configuration: dict[str, Any]) -> Pricing | None:
    value = configuration.get("pricing")
    if value is None:
        return None
    return Pricing.create(
        value["uncachedInputPerMillion"],
        value["cacheHitPerMillion"],
        value["outputPerMillion"],
        value["currency"],
        value["source"],
        value["schedule"],
    )


def provider_budget_evidence(output: Path) -> dict[str, Any] | None:
    path = output / "provider-budget.json"
    if not path.is_file():
        return None
    value = load_json(path)
    return {
        "path": "provider-budget.json", "sha256": sha256_file(path),
        "admitted": value["admitted"], "retainedRequests": value["retainedRequests"],
        "unknown": value["unknown"], "inFlight": value["inFlight"],
        "feeBoundTrusted": False, "budgetComparability": "UNVERIFIED",
    }


@contextlib.contextmanager
def provider_budget_run(
    arguments: argparse.Namespace, plan: dict[str, Any], output: Path,
) -> Any:
    configuration = provider_meter_configuration(arguments)
    policy = None if configuration is None else configuration["requestBudget"]
    if policy is None:
        yield None
        return
    members = [(task, arm) for task in plan["manifest"]["tasks"] for arm in plan["arms"]]
    budget = ProviderRequestBudget(
        configuration["upstream"], arguments.model, members,
        policy["perArmRequestLimit"], policy["totalRequestLimit"],
    )
    try:
        yield budget
    finally:
        # One original owner survives all arms; an aborted run still retains its
        # final admission/UNKNOWN counts. Existing output paths are never reused.
        with (output / "provider-budget.json").open("xb") as stream:
            stream.write(canonical(budget.snapshot()) + b"\n")


@contextlib.contextmanager
def provider_meter_run(
    arguments: argparse.Namespace,
    evidence_path: Path,
    *, budget: ProviderRequestBudget | None = None,
    task: str | None = None, arm: str | None = None,
) -> Any:
    configuration = provider_meter_configuration(arguments)
    if configuration is None:
        yield None
        return
    verify_provider_meter_host(arguments)
    if configuration["requestBudget"] is not None and budget is None:
        raise PairError("Provider request budget must be shared by the original evaluation owner")
    meter = ProviderMeter(
        configuration["upstream"], provider_pricing(configuration), budget=budget,
        task=task if budget is not None else None, arm=arm if budget is not None else None,
    )
    evidence_path.parent.mkdir(parents=True, exist_ok=True)
    try:
        with meter.serving() as base_url:
            environment = dict(os.environ)
            environment["LONGO_BASE_URL"] = base_url
            environment["LONGO_EVAL_PROVIDER_ORIGIN"] = configuration["logicalEndpoint"]
            environment["LONGO_EVAL_PROVIDER_MODEL"] = arguments.model
            yield environment
    finally:
        meter.write_snapshot(evidence_path)


def _read_trajectory_bytes(path: Path, maximum: int = _MAX_TRAJECTORY_BYTES) -> bytes:
    """Bound actual bytes from one regular-file descriptor before decoding."""
    if type(maximum) is not int or maximum < 0:
        raise PairError("trajectory byte limit must be a nonnegative integer")
    flags = os.O_RDONLY | getattr(os, "O_CLOEXEC", 0) | getattr(os, "O_BINARY", 0)
    flags |= getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    try:
        if not stat.S_ISREG(path.lstat().st_mode):
            raise PairError(f"required regular trajectory is unavailable: {path}")
        descriptor = os.open(path, flags)
    except OSError as error:
        raise PairError(f"required regular trajectory is unavailable: {path}") from error
    try:
        metadata = os.fstat(descriptor)
        named = path.lstat()
        if (
            not stat.S_ISREG(metadata.st_mode)
            or not stat.S_ISREG(named.st_mode)
            or (metadata.st_dev, metadata.st_ino) != (named.st_dev, named.st_ino)
        ):
            raise PairError(f"required regular trajectory is unavailable: {path}")
        if metadata.st_size > maximum:
            raise PairError(f"trajectory evidence exceeds {maximum} bytes: {path}")
        buffer = bytearray()
        size = 0
        while True:
            chunk = os.read(descriptor, min(65536, maximum + 1 - size))
            if not chunk:
                break
            size += len(chunk)
            if size > maximum:
                raise PairError(f"trajectory evidence exceeds {maximum} bytes: {path}")
            buffer.extend(chunk)
        return bytes(buffer)
    except OSError as error:
        raise PairError(f"trajectory evidence could not be read: {path}") from error
    finally:
        os.close(descriptor)


def trajectory_profile(path: Path) -> dict[str, Any]:
    try:
        first = json.loads(_read_trajectory_bytes(path).decode("utf-8").splitlines()[0], object_pairs_hook=unique_object)
    except (IndexError, UnicodeError, json.JSONDecodeError) as error:
        raise PairError(f"invalid trajectory profile evidence: {path}") from error
    profile = first.get("modelProfile") if isinstance(first, dict) else None
    if not isinstance(profile, dict):
        raise PairError(f"trajectory did not bind a model profile: {path}")
    return profile


def trajectory_terminal_event(path: Path, maximum: int = _MAX_TRAJECTORY_BYTES) -> dict[str, Any]:
    try:
        lines = _read_trajectory_bytes(path, maximum).decode("utf-8").splitlines()
        terminal = json.loads(lines[-1], object_pairs_hook=unique_object)
    except (IndexError, UnicodeError, json.JSONDecodeError) as error:
        raise PairError(f"invalid terminal trajectory evidence: {path}") from error
    if not isinstance(terminal, dict) or terminal.get("type") not in {
        "run.completed", "run.failed",
    }:
        raise PairError(f"trajectory is not terminally framed: {path}")
    return terminal


def provider_admission_http_status(path: Path) -> int | None:
    """Return only deterministic credential/authorization admission failures.

    The pair controller deliberately consumes a structured adapter fact. It
    must not infer admission from localized diagnostics or fold rate limits,
    timeouts, UNKNOWN outcomes, and ordinary model failures into this gate.
    """
    terminal = trajectory_terminal_event(path)
    if terminal.get("type") != "run.failed":
        return None
    status = terminal.get("providerHttpStatus")
    return status if type(status) is int and status in {401, 403} else None


def polybench_trial_command(
    arguments: argparse.Namespace,
    plan: dict[str, Any],
    task: str,
    arm: str,
    output: Path,
) -> list[str]:
    arm_facts = plan["arms"][arm]
    resources = plan["execution"]["resources"]
    command = [
        sys.executable, str(POLYBENCH_TRIAL),
        "--materialized", str(Path(arguments.materialized).resolve()),
        "--task", task,
        # Preserve the explicit docker/podman launcher name. Homebrew's
        # `podman` is commonly a symlink to `podman-remote`; resolving it here
        # changes the security-relevant basename before polybench_trial can
        # validate the user-selected OCI family. The trial still resolves and
        # fingerprints the executable after validating this stable entrypoint.
        "--runtime", str(Path(arguments.runtime).absolute()),
        "--output", str(output),
        "--adapter-argv", json.dumps(plan["_adapterArgv"][arm], separators=(",", ":")),
        "--harness", arm_facts["harness"],
        "--harness-revision", arm_facts["revision"],
        "--variant", arm_facts["variant"],
        "--model", arguments.model,
        "--provider-fingerprint", planned_provider_fingerprint(plan, arm),
        "--seed", str(arguments.seed),
        "--execution-profile", arguments.execution_profile,
        "--network-policy", "none",
        "--model-executed",
        "--wall-clock-seconds", str(arguments.wall_clock_seconds),
        "--test-timeout-seconds", str(arguments.test_timeout_seconds),
        "--engine-timeout", str(arguments.engine_timeout),
        "--cpus", resources["cpus"],
        "--memory", resources["memory"],
        "--pids", str(resources["pids"]),
    ]
    for name in allowed_provider_environment(arguments):
        command.extend(["--allow-env", name])
    experiment = arm_facts.get("experiment")
    if experiment is not None:
        command.extend([
            "--experiment-id", experiment["id"],
            "--experiment-variable", experiment["variable"],
            "--experiment-arm", experiment["arm"],
        ])
    if arguments.pull:
        command.append("--pull")
    hydration = getattr(arguments, "_hydrated_maven_cache_by_task", {}).get(task)
    if hydration is not None:
        command.extend(["--hydrated-maven-cache", str(hydration)])
    return command


POLYBENCH_ARM_FIELDS = frozenset({
    "harness", "harnessRevision", "variant",
    "adapterCommandTemplateSha256", "adapterProgramSha256", "adapterInputsSha256",
})


def normalized_polybench_input(value: Any) -> tuple[dict[str, Any], str]:
    if not isinstance(value, dict):
        raise PairError("PolyBench trial comparisonInput is missing")
    normalized = {key: item for key, item in value.items() if key not in POLYBENCH_ARM_FIELDS}
    if set(value) - set(normalized) != POLYBENCH_ARM_FIELDS:
        raise PairError("PolyBench trial comparisonInput is missing an arm-specific identity")
    experiment = normalized.get("experiment")
    if experiment is not None:
        if (
            not isinstance(experiment, dict)
            or set(experiment) != {"id", "variable", "arm"}
            or any(not isinstance(experiment[key], str) or not experiment[key] for key in experiment)
        ):
            raise PairError("PolyBench trial comparisonInput has malformed experiment identity")
        normalized["experiment"] = {
            "id": experiment["id"],
            "variable": experiment["variable"],
        }
        if experiment["variable"] == "reasoning-effort":
            normalized["providerFingerprint"] = "arm-specific-reasoning-effort"
    return normalized, sha256_json(normalized)



def retained_run_limits_receipt(
    trajectory_path: Path, result: dict[str, Any], arm_facts: dict[str, Any],
) -> dict[str, Any] | None:
    """Recompute new evidence from original trajectory and already checked executor identities."""
    raw = _read_trajectory_bytes(trajectory_path)
    try:
        raw_events = [json.loads(line, object_pairs_hook=unique_object) for line in raw.splitlines()]
    except (UnicodeError, json.JSONDecodeError) as error:
        raise PairError("Run limits trajectory has invalid JSON") from error
    receipt = result.get("runLimitsReceipt")
    metrics = result.get("metrics", {})
    observed_claim = metrics.get("runLimitsEvidence") if isinstance(metrics, dict) else None
    has_limits = any(isinstance(event, dict) and ("runLimits" in event or event.get("type") == "run.limits")
                     for event in raw_events)
    if result.get("verifiedTaskSuccess") is True and (
            not raw_events or not all(isinstance(event, dict) for event in raw_events)
            or raw_events[-1].get("type") != "run.completed" or unknown_operations(raw_events)
            or any(event.get("type") == "manual.intervention" for event in raw_events)):
        raise PairError("Success conflicts with retained trajectory")
    if receipt is None and observed_claim is None and not has_limits:
        return None  # Historical evidence remains unverified; do not invent a default.
    if not isinstance(result.get("runId"), str) or not 1 <= len(result["runId"]) <= 160:
        raise PairError("Run limits lack their original evaluator Run identity")
    validation, events = validate_trajectory(trajectory_path, result["runId"], _MAX_TRAJECTORY_BYTES, data=raw)
    if not validation["valid"]:
        raise PairError(f"Run limits trajectory is invalid: {validation['reason']}")
    observed = run_limits_evidence(events)
    expected = {
        "scheme": "retained-run-limits-executor-binding-v1",
        "trajectorySha256": validation["sha256"],
        "adapterExecutableSha256": arm_facts["adapterExecutableSha256"],
        "adapterInputsSha256": arm_facts["adapterInputsSha256"],
        "observation": observed,
    }
    recorded_trajectory = result.get("trajectory")
    if (receipt != expected or observed_claim != observed
            or not isinstance(recorded_trajectory, dict)
            or recorded_trajectory.get("sha256") != validation["sha256"]):
        raise PairError("Run limits receipt differs from retained trajectory or frozen executor")
    return expected


def compare_run_limits(baseline: dict[str, Any], candidate: dict[str, Any]) -> dict[str, Any]:
    """Compare invocation facts only. This is not full budget or cost qualification."""
    receipts = [value.get("runLimitsReceipt") for value in (baseline, candidate)]
    observations = [value.get("observation") if isinstance(value, dict) else None for value in receipts]
    observed = all(isinstance(value, dict) and value.get("status") == "OBSERVED" for value in observations)
    limits_match = None
    if observed:
        limits_match = observations[0]["limits"] == observations[1]["limits"]
        if not limits_match:
            raise PairError("baseline/candidate applied Run limits differ")
    return {
        "originalInvocationLimitsObserved": observed,
        "limitsMatch": limits_match,
        "enforcementSemantics": "UNVERIFIED",
        "completeAccountingScope": "UNVERIFIED",
        "budgetQualificationAllowed": False,
    }


def validate_polybench_trial(
    path: Path,
    plan: dict[str, Any],
    arguments: argparse.Namespace,
    arm: str,
    task: str,
    *,
    accept_rejected_model: bool = False,
    expected_allowed_environment_names: list[str] | None = None,
) -> tuple[dict[str, Any], str]:
    result = load_json(path)
    arm_facts = plan["arms"][arm]
    if (not isinstance(result, dict)
            or result.get("schemaVersion") != 1
            or result.get("trial") != "longo-polybench-product-v1"
            or result.get("taskId") != task):
        raise PairError(f"{arm}/{task} is not an exact PolyBench trial result")
    if result.get("settled") is not True or result.get("infrastructureFailure") not in ("", None):
        raise PairError(f"{arm}/{task} did not settle without infrastructure failure")
    model_results = result.get("modelResults")
    if (type(model_results) is not int
            or model_results not in ({0, 1} if accept_rejected_model else {1})):
        raise PairError(f"{arm}/{task} is not accepted real-model evidence")
    model = result.get("model")
    if (not isinstance(model, dict)
            or model.get("id") != arguments.model
            or model.get("providerFingerprint") != planned_provider_fingerprint(plan, arm)
            or type(model.get("evidenceAccepted")) is not bool
            or model.get("evidenceAccepted") is not (model_results == 1)):
        raise PairError(f"{arm}/{task} executed a different or unproven model")
    expected_experiment = arm_facts.get("experiment")
    expected_harness = {
        "id": arm_facts["harness"],
        "revision": arm_facts["revision"],
        "variant": arm_facts["variant"],
        **({} if expected_experiment is None else {"experiment": expected_experiment}),
    }
    if result.get("harness") != expected_harness:
        raise PairError(f"{arm}/{task} harness identity differs from the plan")
    comparison_input = result.get("comparisonInput")
    budgets = comparison_input.get("budgets") if isinstance(comparison_input, dict) else None
    resources = plan["execution"].get("resources")
    if (
        not isinstance(resources, dict)
        or set(resources) != {"cpus", "memory", "pids"}
        or not isinstance(budgets, dict)
        or any(budgets.get(key) != value for key, value in resources.items())
    ):
        raise PairError(f"{arm}/{task} resource limits differ from the frozen plan")
    applied_resources = result.get("agentResourceReceipt")
    if (not isinstance(applied_resources, dict)
            or applied_resources.get("status") != "APPLIED"
            or applied_resources.get("resources") != resources
            or not isinstance(applied_resources.get("receiptSha256"), str)
            or re.fullmatch(r"[a-f0-9]{64}", applied_resources["receiptSha256"]) is None):
        raise PairError(f"{arm}/{task} agent resource limits lack matching executor evidence")
    try:
        retained_resources = agent_resource_receipt(
            path.parent / "preparation" / "agent-artifacts",
            resources["cpus"], resources["memory"], resources["pids"],
        )
    except EvaluationError as error:
        raise PairError(f"{arm}/{task} agent resource limits lack retained executor evidence") from error
    if applied_resources != retained_resources:
        raise PairError(f"{arm}/{task} agent resource limits differ from retained executor evidence")
    if (not isinstance(comparison_input, dict)
            or result.get("comparisonFingerprint") != sha256_json(comparison_input)
            or comparison_input.get("adapterCommandTemplateSha256")
            != arm_facts["adapterArgvSha256"]
            or comparison_input.get("adapterProgramSha256")
            != arm_facts["adapterExecutableSha256"]
            or comparison_input.get("adapterInputsSha256")
            != arm_facts["adapterInputsSha256"]
            or comparison_input.get("corpusId") != plan["manifest"]["corpusId"]
            or comparison_input.get("metadataSha256")
            != plan["manifest"]["materializedMetadataSha256"]
            or comparison_input.get("taskId") != task
            or comparison_input.get("containerWorkspacePath") != "/testbed"
            or comparison_input.get("model") != arguments.model
            or comparison_input.get("providerFingerprint")
            != planned_provider_fingerprint(plan, arm)
            or comparison_input.get("seed") != arguments.seed
            or comparison_input.get("executionProfile") != arguments.execution_profile
            or comparison_input.get("networkPolicy") != "none"
            or comparison_input.get("modelExecutionDeclared") is not True
            or comparison_input.get("experiment") != expected_experiment):
        raise PairError(f"{arm}/{task} comparison identity is invalid")
    expected_names = sorted(
        allowed_provider_environment(arguments)
        if expected_allowed_environment_names is None
        else expected_allowed_environment_names
    )
    if result.get("allowedEnvironmentNames") != expected_names:
        raise PairError(f"{arm}/{task} received a different environment allow-list")
    expected_profile = {
        "provider": "deepseek",
        "model": arguments.model,
        "reasoningEffort": planned_reasoning_effort(plan, arm),
    }
    if trajectory_profile(path.parent / "trajectory.jsonl") != expected_profile:
        raise PairError(f"{arm}/{task} trajectory executed a different model profile")
    retained_run_limits_receipt(path.parent / "trajectory.jsonl", result, arm_facts)
    metrics = result.get("metrics")
    usage = metrics.get("usage") if isinstance(metrics, dict) else None
    usage_counts = ("inputTokens", "cachedInputTokens", "outputTokens", "reasoningTokens")
    usage_flags = (
        "inputTokensReported", "cachedInputTokensReported", "outputTokensReported",
        "reasoningTokensReported", "costReported", "complete",
    )
    if (not isinstance(usage, dict)
            or any(type(usage.get(name)) is not int or usage[name] < 0 for name in usage_counts)
            or any(type(usage.get(name)) is not bool for name in usage_flags)
            or (model_results == 1 and usage.get("inputTokensReported") is not True)
            or (model_results == 1 and usage.get("outputTokensReported") is not True)
            or (model_results == 1 and usage["inputTokens"] + usage["outputTokens"] <= 0)
            or not isinstance(usage.get("cost"), str)
            or any(type(metrics.get(name)) is not int or metrics[name] < 0 for name in (
                "modelCalls", "toolCalls", "failedToolCalls", "unknownOperations", "manualInterventions",
            ))
            or not isinstance(metrics.get("toolCallsByName"), dict)
            or any(not isinstance(name, str) or not name or len(name) > 128
                   or type(count) is not int or count < 0
                   for name, count in metrics["toolCallsByName"].items())
            or sum(metrics["toolCallsByName"].values()) != metrics["toolCalls"]
            or type(result.get("agentDurationMs")) is not int
            or result["agentDurationMs"] < 0
            or result.get("agentDurationSource") not in {
                "trajectory-runtime-terminal", "adapter-process-fallback",
            }
            or (model_results == 1
                and result["agentDurationSource"] != "trajectory-runtime-terminal")
            or type(result.get("durationMs")) is not int
            or result["durationMs"] < 0
            or type(result.get("verifiedTaskSuccess")) is not bool
            or type(result.get("productCompleted")) is not bool
            or type(result.get("behaviorResolved")) is not bool
            or not isinstance(result.get("candidate"), dict)
            or not isinstance(result["candidate"].get("paths"), list)
            or any(not isinstance(item, str) for item in result["candidate"]["paths"])):
        raise PairError(f"{arm}/{task} lacks complete nonzero input/output usage")
    if result["verifiedTaskSuccess"]:
        candidate = result["candidate"]
        verification = result.get("verification")
        if not (result["productCompleted"] and result["behaviorResolved"] and autonomous(metrics)
                and process_passed(result.get("adapter"))
                and isinstance(verification, dict) and verification.get("resolved") is True
                and candidate.get("pathPolicyPassed") is True and production_only(candidate["paths"])
                and candidate.get("hiddenTestOverlap") == []):
            raise PairError(f"{arm}/{task} success conflicts with retained Product or verification evidence")
    if model_results == 0 and (
        result["verifiedTaskSuccess"]
        or result["productCompleted"]
        or result["behaviorResolved"]
    ):
        raise PairError(f"{arm}/{task} rejected model evidence claims Product success")
    timing = metrics.get("contentFreeTiming")
    if model_results == 1 and (
        not isinstance(timing, dict)
        or timing.get("scheme") != "monotonic-agent-milestones-v1"
        or timing.get("clockComplete") is not True
        or type(timing.get("firstModelOutputMs")) is not int
        or type(timing.get("firstModelResponseMs")) is not int
        or timing.get("runtimeTerminalMs") != result["agentDurationMs"]
    ):
        raise PairError(f"{arm}/{task} lacks authoritative monotonic runtime timing")
    if model_results == 1:
        try:
            aggregate_content_free_timing([result])
            provider_performance = aggregate_provider_performance([result])
        except BenchError as error:
            raise PairError(
                f"{arm}/{task} has inconsistent authoritative performance evidence"
            ) from error
        if provider_performance["reportedRuns"] != 1:
            raise PairError(f"{arm}/{task} lacks authoritative Provider performance evidence")
    try:
        observed_cost = decimal.Decimal(usage["cost"])
        if not observed_cost.is_finite() or observed_cost < 0:
            raise PairError(f"{arm}/{task} reports a negative or non-finite model cost")
    except decimal.InvalidOperation as error:
        raise PairError(f"{arm}/{task} model cost is malformed") from error
    return result, normalized_polybench_input(comparison_input)[1]


def reasoning_aggregation_signature(plan: dict[str, Any]) -> dict[str, Any]:
    """Identity that must remain exact when disjoint paid reasoning pairs are joined."""
    signature = experiment_signature(plan)
    if signature["variable"] != "reasoning-effort":
        raise PairError("reasoning pair aggregation only accepts reasoning-effort experiments")
    manifest = plan.get("manifest")
    execution = plan.get("execution")
    if not isinstance(manifest, dict) or not isinstance(execution, dict):
        raise PairError("reasoning pair aggregation requires an exact PolyBench plan")
    arms = plan.get("arms")
    if not isinstance(arms, dict):
        raise PairError("reasoning pair aggregation requires exact arm identities")
    stable_arms: dict[str, dict[str, Any]] = {}
    for arm in ("baseline", "candidate"):
        value = arms.get(arm)
        if not isinstance(value, dict):
            raise PairError("reasoning pair aggregation requires exact arm identities")
        # argv/input digests intentionally include the shard output's absolute bundle path.
        # Each source trial is validated against those source-local values above; cross-shard
        # identity is the executed Bun binary plus byte-identical self-contained bundle.
        stable_arms[arm] = {
            key: value.get(key)
            for key in (
                "harness", "revision", "variant", "adapterExecutableSha256",
                "adapterBundleSha256", "experiment",
            )
        }
    return {
        "schemaVersion": plan.get("schemaVersion"),
        "kind": plan.get("kind"),
        "pairKind": plan.get("pairKind"),
        "purpose": manifest.get("purpose"),
        "corpusId": manifest.get("corpusId"),
        "materializedMetadataSha256": manifest.get("materializedMetadataSha256"),
        "modelProfile": plan.get("modelProfile"),
        "arms": stable_arms,
        "execution": {
            key: execution.get(key)
            for key in (
                "executionProfile", "networkPolicy", "toolchainFingerprint",
                "providerBoundaryMeter", "resources",
            )
        },
    }


def report_output_path(value: str, description: str) -> Path:
    requested = Path(value)
    output = requested.parent.resolve() / requested.name
    if output.exists() or output.is_symlink():
        raise PairError(f"{description} already exists; refusing overwrite: {output}")
    return output


def write_report_output(output: Path, encoded: bytes) -> None:
    try:
        output.parent.mkdir(parents=True, exist_ok=True)
        with output.open("xb") as report:
            report.write(encoded)
    except OSError as error:
        raise PairError(f"report output could not be created exclusively: {output}") from error


def aggregate_reasoning_polybench(arguments: argparse.Namespace) -> int:
    """Recompute one immutable result from disjoint raw paid pair directories."""
    paths = [Path(value).resolve() for value in arguments.pair_result]
    if len(paths) < 2:
        raise PairError("reasoning pair aggregation requires at least two pair results")
    output = report_output_path(arguments.output, "aggregation output")

    source_results: list[tuple[Path, dict[str, Any]]] = []
    expected_signature: dict[str, Any] | None = None
    task_ids: set[str] = set()
    baseline_results: list[dict[str, Any]] = []
    candidate_results: list[dict[str, Any]] = []
    pairs: list[dict[str, Any]] = []
    arm_order: dict[str, list[str]] = {}
    offline_tasks: list[dict[str, Any]] = []
    source_admissions: list[dict[str, Any]] = []

    for path in paths:
        result = load_json(path)
        # Structural validation is required even when an individual shard is not a winner.
        pair_quality(result, arguments.purpose, "product-ablation")
        plan = result["plan"]
        signature = reasoning_aggregation_signature(plan)
        if expected_signature is None:
            expected_signature = signature
        elif signature != expected_signature:
            raise PairError("reasoning pair sources do not share one frozen experiment identity")
        if plan["execution"]["providerBoundaryMeter"].get("enabled") is not False:
            raise PairError(
                "reasoning pair aggregation currently requires Provider-meter-disabled sources; "
                "priced optimization evidence must remain in its original paired run"
            )
        source_tasks = plan["manifest"].get("tasks")
        if not isinstance(source_tasks, list) or not source_tasks:
            raise PairError("reasoning pair source has no tasks")
        admission = plan["execution"].get("offlineAdmission")
        admission_tasks = admission.get("tasks") if isinstance(admission, dict) else None
        if (
            not isinstance(admission_tasks, list)
            or {item.get("taskId") for item in admission_tasks if isinstance(item, dict)}
            != set(source_tasks)
            or admission.get("modelResults") != 0
        ):
            raise PairError("reasoning pair source lacks exact zero-model offline admission")
        source_admissions.append({
            "pairResultSha256": sha256_file(path),
            "admissionSha256": admission.get("admissionSha256"),
            "admissionRevision": admission.get("admissionRevision"),
            "runtimeSha256": admission.get("runtimeSha256"),
            "tasks": list(source_tasks),
        })
        offline_tasks.extend(copy.deepcopy(admission_tasks))
        archived_arguments = argparse.Namespace(
            model=plan["modelProfile"]["model"],
            seed=plan["execution"]["seedLabel"],
            execution_profile=plan["execution"]["executionProfile"],
        )
        expected_environment = [
            "DEEPSEEK_API_KEY",
            "LONGO_DEEPSEEK_REASONING_EFFORT",
            "LONGO_MAX_OUTPUT_TOKENS",
        ]
        source_pairs = {
            item.get("taskId"): item
            for item in result["comparison"]["pairs"]
            if isinstance(item, dict)
        }
        for task in source_tasks:
            if task in task_ids:
                raise PairError(f"duplicate reasoning aggregation task: {task}")
            task_ids.add(task)
            order = plan["execution"]["armOrderByTask"].get(task)
            if order not in (["baseline", "candidate"], ["candidate", "baseline"]):
                raise PairError(f"reasoning pair source has invalid arm order for {task}")
            arm_order[task] = list(order)
            validated: dict[str, tuple[dict[str, Any], str, Path]] = {}
            for arm in ("baseline", "candidate"):
                trial_path = path.parent / arm / task / "trial.json"
                trial, fingerprint = validate_polybench_trial(
                    trial_path, plan, archived_arguments, arm, task,
                    expected_allowed_environment_names=expected_environment,
                )
                validated[arm] = (trial, fingerprint, trial_path)
            baseline, baseline_fingerprint, baseline_path = validated["baseline"]
            candidate, candidate_fingerprint, candidate_path = validated["candidate"]
            if baseline_fingerprint != candidate_fingerprint:
                raise PairError(f"reasoning pair mechanical environment differs for {task}")
            reconstructed = {
                "comparisonFingerprint": baseline_fingerprint,
                "taskId": task,
                "baselineHarness": baseline["harness"],
                "candidateHarness": candidate["harness"],
                "baselineSuccess": baseline["verifiedTaskSuccess"],
                "candidateSuccess": candidate["verifiedTaskSuccess"],
                "baselineProductCompleted": baseline["productCompleted"],
                "candidateProductCompleted": candidate["productCompleted"],
                "baselineBehaviorResolved": baseline["behaviorResolved"],
                "candidateBehaviorResolved": candidate["behaviorResolved"],
                "baselineTrialSha256": sha256_file(baseline_path),
                "candidateTrialSha256": sha256_file(candidate_path),
            **({} if "runLimitsReceipt" not in baseline and "runLimitsReceipt" not in candidate else {
                "runLimitsComparison": compare_run_limits(baseline, candidate),
            }),
            }
            if source_pairs.get(task) != reconstructed:
                raise PairError(f"reasoning pair summary differs from raw trial evidence for {task}")
            baseline_results.append(baseline)
            candidate_results.append(candidate)
            pairs.append(reconstructed)
        source_results.append((path, result))

    assert expected_signature is not None
    source_times = [result.get("generatedAt") for _, result in source_results]
    if any(not isinstance(value, str) or UTC_INSTANT.fullmatch(value) is None for value in source_times):
        raise PairError("reasoning pair source has an invalid generatedAt UTC instant")
    aggregate_time = max(source_times)
    base_plan = copy.deepcopy(source_results[0][1]["plan"])
    base_plan["generatedAt"] = aggregate_time
    base_plan["manifest"]["tasks"] = [item["taskId"] for item in pairs]
    base_plan["execution"]["armOrderByTask"] = arm_order
    base_plan["execution"].pop("seedLabel", None)
    base_plan["execution"].pop("candidateFailureStopsPair", None)
    for arm in ("baseline", "candidate"):
        base_plan["arms"][arm].pop("adapterArgvSha256", None)
        base_plan["arms"][arm].pop("adapterInputsSha256", None)
    base_plan["aggregation"] = {
        "scheme": "disjoint-paid-shards-v1",
        "sourcePlanSha256": [result["planSha256"] for _, result in source_results],
        "sourceSeedLabels": [result["plan"]["execution"]["seedLabel"] for _, result in source_results],
        "pathLocalAdapterIdentityRetainedInSourcePlans": True,
    }
    common_admission_fields = {}
    for name in ("admissionRevision", "runtimeSha256"):
        values = {item[name] for item in source_admissions}
        if len(values) != 1 or next(iter(values)) is None:
            raise PairError(f"reasoning pair sources use inconsistent {name}")
        common_admission_fields[name] = next(iter(values))
    base_plan["execution"]["offlineAdmission"] = {
        "evidence": "longo-polybench-offline-admission-aggregate-v1",
        "modelResults": 0,
        **common_admission_fields,
        "tasks": offline_tasks,
        "sourceAdmissions": source_admissions,
    }

    baseline_aggregate = aggregate_polybench(baseline_results)
    candidate_aggregate = aggregate_polybench(candidate_results)
    comparison = {
        "schemaVersion": 1,
        "generatedAt": aggregate_time,
        "pairedRuns": len(pairs),
        "baseline": baseline_aggregate,
        "candidate": candidate_aggregate,
        "candidateMinusBaseline": {
            key: candidate_aggregate[key] - baseline_aggregate[key]
            for key, value in baseline_aggregate.items()
            if isinstance(value, (int, float)) and type(value) is not bool
        },
        "pairs": pairs,
        "verificationEnvelope": "polybench-fresh-container-v1",
        "aggregation": {
            "scheme": "raw-trial-recomputation-v1",
            "sourcePairResultSha256": [sha256_file(path) for path, _ in source_results],
        },
    }
    comparison["candidateMinusBaseline"]["cost"] = format(
        decimal.Decimal(candidate_aggregate["cost"])
        - decimal.Decimal(baseline_aggregate["cost"]),
        "f",
    )
    summary = {
        "schemaVersion": 1,
        "kind": "compileflow.deepseek-pair-result",
        "generatedAt": aggregate_time,
        "purpose": arguments.purpose,
        "planSha256": sha256_evidence(base_plan),
        "comparisonSha256": sha256_evidence(comparison),
        "plan": base_plan,
        "comparison": comparison,
    }
    # Validate structural/quality evidence while retaining observations.
    # Retention does not grant promotion when cumulative Run budgets are unverified.
    product_ablation_quality(summary, arguments.purpose)
    write_report_output(output, canonical(summary) + b"\n")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


def recover_reasoning_polybench(arguments: argparse.Namespace) -> int:
    """Finalize complete accepted tasks from an interrupted/rejected multi-task paid shard."""
    run_root = Path(arguments.run_directory).resolve()
    plan_path = run_root / "plan.json"
    plan = load_json(plan_path)
    reasoning_aggregation_signature(plan)
    if plan.get("manifest", {}).get("purpose") != arguments.purpose:
        raise PairError("recovered reasoning shard purpose differs from the plan")
    selected = list(arguments.task)
    if not selected or len(set(selected)) != len(selected):
        raise PairError("recovered reasoning shard requires unique selected tasks")
    planned_tasks = plan["manifest"].get("tasks")
    if not isinstance(planned_tasks, list) or not set(selected).issubset(set(planned_tasks)):
        raise PairError("recovered reasoning tasks are not a subset of the paid plan")
    output = report_output_path(arguments.output, "recovered result")
    if output.parent != run_root:
        raise PairError(
            "recovered result must be written at the paid run root so raw trials remain relocatable"
        )

    archived_arguments = argparse.Namespace(
        model=plan["modelProfile"]["model"],
        seed=plan["execution"]["seedLabel"],
        execution_profile=plan["execution"]["executionProfile"],
    )
    expected_environment = [
        "DEEPSEEK_API_KEY",
        "LONGO_DEEPSEEK_REASONING_EFFORT",
        "LONGO_MAX_OUTPUT_TOKENS",
    ]
    baseline_results: list[dict[str, Any]] = []
    candidate_results: list[dict[str, Any]] = []
    pairs: list[dict[str, Any]] = []
    for task in selected:
        validated: dict[str, tuple[dict[str, Any], str, Path]] = {}
        for arm in ("baseline", "candidate"):
            trial_path = run_root / arm / task / "trial.json"
            trial, fingerprint = validate_polybench_trial(
                trial_path, plan, archived_arguments, arm, task,
                expected_allowed_environment_names=expected_environment,
            )
            validated[arm] = (trial, fingerprint, trial_path)
        baseline, baseline_fingerprint, baseline_path = validated["baseline"]
        candidate, candidate_fingerprint, candidate_path = validated["candidate"]
        if baseline_fingerprint != candidate_fingerprint:
            raise PairError(f"recovered reasoning pair mechanical environment differs for {task}")
        baseline_results.append(baseline)
        candidate_results.append(candidate)
        pairs.append({
            "comparisonFingerprint": baseline_fingerprint,
            "taskId": task,
            "baselineHarness": baseline["harness"],
            "candidateHarness": candidate["harness"],
            "baselineSuccess": baseline["verifiedTaskSuccess"],
            "candidateSuccess": candidate["verifiedTaskSuccess"],
            "baselineProductCompleted": baseline["productCompleted"],
            "candidateProductCompleted": candidate["productCompleted"],
            "baselineBehaviorResolved": baseline["behaviorResolved"],
            "candidateBehaviorResolved": candidate["behaviorResolved"],
            "baselineTrialSha256": sha256_file(baseline_path),
            "candidateTrialSha256": sha256_file(candidate_path),
            **({} if "runLimitsReceipt" not in baseline and "runLimitsReceipt" not in candidate else {
                "runLimitsComparison": compare_run_limits(baseline, candidate),
            }),
        })

    recovered_plan = copy.deepcopy(plan)
    recovered_plan["generatedAt"] = utc_now()
    recovered_plan["manifest"]["tasks"] = selected
    recovered_plan["execution"]["armOrderByTask"] = {
        task: plan["execution"]["armOrderByTask"][task] for task in selected
    }
    admission = plan["execution"].get("offlineAdmission")
    admission_tasks = admission.get("tasks") if isinstance(admission, dict) else None
    if not isinstance(admission_tasks, list):
        raise PairError("recovered reasoning shard lacks offline admission")
    selected_admission_tasks = [
        copy.deepcopy(item) for item in admission_tasks
        if isinstance(item, dict) and item.get("taskId") in set(selected)
    ]
    if {item["taskId"] for item in selected_admission_tasks} != set(selected):
        raise PairError("recovered reasoning tasks lack exact offline admission")
    recovered_plan["execution"]["offlineAdmission"] = {
        "evidence": "longo-polybench-offline-admission-subset-recovery-v1",
        "modelResults": 0,
        "admissionRevision": admission.get("admissionRevision"),
        "runtimeSha256": admission.get("runtimeSha256"),
        "sourceAdmissionSha256": admission.get("admissionSha256"),
        "tasks": selected_admission_tasks,
    }
    recovered_plan["recovery"] = {
        "scheme": "complete-accepted-raw-trial-subset-v1",
        "sourcePlanSha256": sha256_file(plan_path),
        "sourcePlannedTasks": planned_tasks,
        "selectedTasks": selected,
        "rejectedOrIncompleteTasksNotReclassified": sorted(set(planned_tasks) - set(selected)),
    }

    baseline_aggregate = aggregate_polybench(baseline_results)
    candidate_aggregate = aggregate_polybench(candidate_results)
    comparison = {
        "schemaVersion": 1,
        "generatedAt": utc_now(),
        "pairedRuns": len(pairs),
        "baseline": baseline_aggregate,
        "candidate": candidate_aggregate,
        "candidateMinusBaseline": {
            key: candidate_aggregate[key] - baseline_aggregate[key]
            for key, value in baseline_aggregate.items()
            if isinstance(value, (int, float)) and type(value) is not bool
        },
        "pairs": pairs,
        "verificationEnvelope": "polybench-fresh-container-v1",
        "recovery": recovered_plan["recovery"],
    }
    comparison["candidateMinusBaseline"]["cost"] = format(
        decimal.Decimal(candidate_aggregate["cost"])
        - decimal.Decimal(baseline_aggregate["cost"]),
        "f",
    )
    complete_cohort = len(selected) == len(planned_tasks) and set(selected) == set(planned_tasks)
    summary = {
        "schemaVersion": 1,
        "kind": (
            "compileflow.deepseek-pair-result" if complete_cohort
            else "compileflow.deepseek-pair-recovery-observation"
        ),
        "generatedAt": utc_now(),
        "purpose": arguments.purpose,
        "planSha256": sha256_evidence(recovered_plan),
        "comparisonSha256": sha256_evidence(comparison),
        "plan": recovered_plan,
        "comparison": comparison,
    }
    if complete_cohort:
        product_ablation_quality(summary, arguments.purpose)
    else:
        # Retain observations without making a selected subset comparable quality evidence.
        summary["admission"] = {
            "qualityEvidenceAdmissible": False,
            "promotionEligible": False,
            "rerunForSelectionAllowed": False,
        }
    write_report_output(output, canonical(summary) + b"\n")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


def write_candidate_screening_rejection(
    output: Path,
    plan: dict[str, Any],
    task: str,
    candidate: dict[str, Any],
    *,
    recorded_after_run: bool = False,
) -> dict[str, Any]:
    trial_path = output / "candidate" / task / "trial.json"
    trajectory_path = output / "candidate" / task / "trajectory.jsonl"
    model_results = candidate["modelResults"]
    reason = (
        "Candidate did not produce accepted real-model evidence; baseline was not run "
        "to avoid non-informative Provider spend."
        if model_results == 0
        else "Candidate failed strict Product plus fresh-container verification; baseline "
        "was not run to avoid non-informative Provider spend."
    )
    rejection = {
        "schemaVersion": 1,
        "kind": "compileflow.deepseek-candidate-screening-rejection",
        "generatedAt": utc_now(),
        "purpose": "development",
        "planSha256": sha256_file(output / "plan.json"),
        "taskId": task,
        "firstArm": "candidate",
        "candidateResultSha256": sha256_file(trial_path),
        "candidateTrajectorySha256": sha256_file(trajectory_path),
        "modelResults": model_results,
        "productCompleted": candidate["productCompleted"],
        "behaviorResolved": candidate["behaviorResolved"],
        "verifiedTaskSuccess": False,
        "pairCompleted": False,
        "rerunAllowedForSelection": False,
        "recordedAfterRun": recorded_after_run,
        "reason": reason,
    }
    (output / "screening-rejection.json").write_bytes(canonical(rejection) + b"\n")
    return rejection


def write_provider_admission_rejection(
    output: Path,
    plan: dict[str, Any],
    task: str,
    arm: str,
    trial: dict[str, Any],
    http_status: int,
) -> dict[str, Any]:
    trial_path = output / arm / task / "trial.json"
    trajectory_path = output / arm / task / "trajectory.jsonl"
    order = plan["execution"]["armOrderByTask"][task]
    rejection = {
        "schemaVersion": 1,
        "kind": "compileflow.provider-admission-rejection",
        "generatedAt": utc_now(),
        "purpose": plan["manifest"]["purpose"],
        "planSha256": sha256_file(output / "plan.json"),
        "taskId": task,
        "rejectedArm": arm,
        "armPosition": order.index(arm) + 1,
        "trialResultSha256": sha256_file(trial_path),
        "trajectorySha256": sha256_file(trajectory_path),
        "providerHttpStatus": http_status,
        "modelResults": trial["modelResults"],
        "pairCompleted": False,
        "qualityEvidenceAdmissible": False,
        "credentialReviewRequired": True,
        "retryableAfterCredentialCorrection": True,
        "reason": (
            "Provider rejected credential admission; remaining pair arms were not run. "
            "Rotate or correct the credential and start a fresh paired attempt."
        ),
    }
    (output / "provider-admission-rejection.json").write_bytes(
        canonical(rejection) + b"\n"
    )
    return rejection


def aggregate_polybench(results: list[dict[str, Any]]) -> dict[str, Any]:
    if not results:
        raise PairError("cannot aggregate an empty PolyBench arm")
    usages = [result["metrics"]["usage"] for result in results]
    try:
        cost = decimal_sum([decimal.Decimal(usage["cost"]) for usage in usages])
    except (decimal.InvalidOperation, KeyError, TypeError) as error:
        raise PairError("PolyBench usage cost evidence is malformed") from error
    runs = len(results)
    solved = sum(result["verifiedTaskSuccess"] is True for result in results)
    product_completed = sum(result["productCompleted"] is True for result in results)
    behavior_resolved = sum(result["behaviorResolved"] is True for result in results)
    input_tokens = sum(usage["inputTokens"] for usage in usages)
    cached_tokens = sum(usage["cachedInputTokens"] for usage in usages)
    output_tokens = sum(usage["outputTokens"] for usage in usages)
    input_reported = sum(usage["inputTokensReported"] is True for usage in usages)
    cached_reported = sum(usage["cachedInputTokensReported"] is True for usage in usages)
    output_reported = sum(usage["outputTokensReported"] is True for usage in usages)
    cost_reported = sum(usage["costReported"] is True for usage in usages)
    tool_calls = sum(result["metrics"]["toolCalls"] for result in results)
    model_calls = sum(result["metrics"]["modelCalls"] for result in results)
    model_calls_reported = sum(result["metrics"].get("modelCallsReported", True) is True for result in results)
    tool_calls_by_name = aggregate_tool_calls_by_name(results)
    wall_clock_ms = decimal_sum([decimal.Decimal(result["agentDurationMs"]) for result in results])
    return {
        "runs": runs,
        "productCompletedRuns": product_completed,
        "behaviorResolvedRuns": behavior_resolved,
        "resolvedBehaviorWithoutProductCompletionRuns": sum(
            result["behaviorResolved"] is True and result["productCompleted"] is False
            for result in results
        ),
        "verifiedSuccesses": solved,
        "verifiedSuccessRate": solved / runs,
        "meanAgentDurationMs": sum(result["agentDurationMs"] for result in results) / len(results),
        "meanDurationMs": sum(result["durationMs"] for result in results) / len(results),
        "inputTokens": input_tokens,
        "cachedInputTokens": cached_tokens,
        "outputTokens": output_tokens,
        "reasoningTokens": sum(usage["reasoningTokens"] for usage in usages),
        "cost": format(cost, "f"),
        "completeUsageRuns": sum(usage["complete"] is True for usage in usages),
        "inputTokensReportedRuns": input_reported,
        "cachedInputTokensReportedRuns": cached_reported,
        "outputTokensReportedRuns": output_reported,
        "reasoningTokensReportedRuns": sum(usage["reasoningTokensReported"] is True for usage in usages),
        "costReportedRuns": cost_reported,
        "toolCalls": tool_calls,
        "modelCalls": model_calls,
        "modelCallsReportedRuns": model_calls_reported,
        "toolCallsByName": tool_calls_by_name,
        "contentFreePhaseAttribution": aggregate_content_free_phase_attribution(results),
        "contentFreeTiming": aggregate_content_free_timing(results),
        "providerPerformance": aggregate_provider_performance(results),
        "failedToolCalls": sum(result["metrics"]["failedToolCalls"] for result in results),
        "unknownOperations": sum(result["metrics"]["unknownOperations"] for result in results),
        "manualInterventions": sum(result["metrics"]["manualInterventions"] for result in results),
        "changedFiles": sum(len(result["candidate"]["paths"]) for result in results),
        "efficiency": efficiency_metrics(runs=runs, solved=solved, input_tokens=input_tokens,
                                         cached_tokens=cached_tokens, output_tokens=output_tokens, cost=cost,
                                         tool_calls=tool_calls, model_calls=model_calls,
                                         wall_clock_ms=wall_clock_ms,
                                         input_reported_runs=input_reported,
                                         cached_reported_runs=cached_reported, output_reported_runs=output_reported,
                                         cost_reported_runs=cost_reported,
                                         model_calls_reported_runs=model_calls_reported),
    }


def aggregate_tool_calls_by_name(results: list[dict[str, Any]]) -> dict[str, int]:
    aggregate: dict[str, int] = {}
    for result in results:
        breakdown = result["metrics"]["toolCallsByName"]
        for name, count in breakdown.items():
            aggregate[name] = aggregate.get(name, 0) + count
    return dict(sorted(aggregate.items()))


def provider_meter_price_identity(cost: dict[str, Any]) -> Pricing | None:
    currency, source, schedule = (cost.get(name) for name in ("currency", "source", "schedule"))
    prices = cost.get("pricesPerMillion")
    if prices is None and currency is None and source is None and schedule is None:
        if cost.get("reported") is True:
            raise PairError("Reported Provider cost requires an explicit rate identity")
        return None
    if (
        any(not isinstance(value, str) or not value for value in (currency, source, schedule))
        or not isinstance(prices, dict)
        or set(prices) != {"uncachedInput", "cacheHit", "output"}
        or any(not isinstance(value, str) or not value for value in prices.values())
    ):
        raise PairError("Provider cost requires currency, source, schedule and all three decimal rates")
    try:
        return Pricing.create(
            prices["uncachedInput"], prices["cacheHit"], prices["output"],
            currency, source, schedule,
        )
    except MeterError as error:
        raise PairError(f"Invalid Provider cost rate identity: {error}") from error


def planned_provider_meter_pricing(meter_plan: dict[str, Any]) -> Pricing | None:
    if "pricing" not in meter_plan:
        raise PairError("Provider comparison requires an explicit frozen pricing plan")
    pricing = meter_plan["pricing"]
    if pricing is None:
        return None
    fields = {
        "uncachedInputPerMillion", "cacheHitPerMillion", "outputPerMillion",
        "currency", "source", "schedule",
    }
    if (
        not isinstance(pricing, dict) or set(pricing) != fields
        or any(not isinstance(value, str) or not value for value in pricing.values())
    ):
        raise PairError("Provider comparison pricing plan has an invalid closed rate identity")
    try:
        return provider_pricing({"pricing": pricing})
    except MeterError as error:
        raise PairError(f"Invalid frozen Provider pricing plan: {error}") from error


def provider_meter_usage_complete(value: dict[str, Any]) -> bool:
    fields = (
        "requests", "responsesWithUsage", "responsesWithFinalUsage",
        "responsesWithoutUsage", "transportFailures",
    )
    if (
        value.get("schemaVersion") != 4
        or any(type(value.get(name)) is not int or value[name] < 0 for name in fields)
        or any(type(value.get(name)) is not bool for name in (
            "requestsSettled", "usageComplete", "cacheSplitReported", "reasoningTokensReported",
        ))
        or not isinstance(value.get("cost"), dict)
        or type(value["cost"].get("reported")) is not bool
    ):
        raise PairError("Provider meter requires explicit schema-v4 final usage evidence")
    observed = value["responsesWithUsage"]
    final = value["responsesWithFinalUsage"]
    settled_count = observed + value["responsesWithoutUsage"] + value["transportFailures"]
    settled = settled_count == value["requests"]
    complete = value["requests"] > 0 and final == value["requests"] and settled
    if (
        final > observed
        or settled_count > value["requests"]
        or value["requestsSettled"] is not settled
        or value["usageComplete"] is not complete
        or (not complete and (
            value["cacheSplitReported"] or value["reasoningTokensReported"]
            or value["cost"]["reported"]
        ))
        or (value["cost"]["reported"] and not value["cacheSplitReported"])
    ):
        raise PairError("Provider meter final usage counts and completeness are inconsistent")
    return complete


def load_provider_meter(path: Path) -> dict[str, Any]:
    value = load_json(path, 1024 * 1024)
    integer_fields = (
        "requests", "responsesWithUsage", "responsesWithoutUsage", "promptTokens",
        "outputTokens", "cacheHitTokens", "cacheMissTokens", "reasoningTokens", "transportFailures",
        "requestBodyBytes",
    )
    if (
        not isinstance(value, dict)
        or value.get("schemaVersion") != 4
        or value.get("kind") != "compileflow.provider-boundary-meter"
        or value.get("contentRetained") is not False
        or not isinstance(value.get("startedAt"), str)
        or not isinstance(value.get("finishedAt"), str)
        or any(type(value.get(name)) is not int or value[name] < 0 for name in integer_fields)
        or type(value.get("cacheSplitReported")) is not bool
        or type(value.get("reasoningTokensReported")) is not bool
        or type(value.get("requestsSettled")) is not bool
        or value["responsesWithUsage"] + value["responsesWithoutUsage"]
        + value["transportFailures"] > value["requests"]
        or not isinstance(value.get("latencyMs"), dict)
        or value.get("transport") != {
            "implementation": "python-stdlib-urllib",
            "upstreamHttpVersion": "http/1.1",
            "connectionReuse": False,
            "absoluteLatencyAdmissible": False,
            "latencyPurpose": "meter-path-diagnostics-only",
        }
        or not isinstance(value.get("cost"), dict)
        or type(value["cost"].get("reported")) is not bool
    ):
        raise PairError(f"malformed Provider-boundary meter evidence: {path}")
    provider_meter_usage_complete(value)
    provider_meter_price_identity(value["cost"])
    shape = value.get("requestShape")
    shape_integer_fields = (
        "analyzedRequests", "unanalyzedRequests", "messages", "toolDefinitions",
        "systemMessageBytes", "userMessageBytes", "assistantMessageBytes",
        "toolResultMessageBytes", "otherMessageBytes", "toolDefinitionBytes",
        "largestMessageBytes",
    )
    if (
        not isinstance(shape, dict)
        or shape.get("measurement") != "normalized-json-item-bytes"
        or shape.get("tokenEstimate") is not False
        or any(type(shape.get(name)) is not int or shape[name] < 0 for name in shape_integer_fields)
        or shape["analyzedRequests"] + shape["unanalyzedRequests"] != value["requests"]
    ):
        raise PairError(f"malformed Provider request-shape evidence: {path}")
    try:
        started = dt.datetime.fromisoformat(value["startedAt"].replace("Z", "+00:00"))
        finished = dt.datetime.fromisoformat(value["finishedAt"].replace("Z", "+00:00"))
    except ValueError as error:
        raise PairError(f"malformed Provider-boundary meter timestamps: {path}") from error
    if started.tzinfo is None or finished.tzinfo is None or finished < started:
        raise PairError(f"malformed Provider-boundary meter timestamps: {path}")
    for name in ("upstreamHeadersP95", "firstByteP95", "completeP95"):
        latency = value["latencyMs"].get(name)
        if latency is not None and (type(latency) is not int or latency < 0):
            raise PairError(f"malformed Provider-boundary latency evidence: {path}")
    first_values = (value.get("firstRequestCacheHitTokens"), value.get("firstRequestCacheMissTokens"))
    if any(item is not None and (type(item) is not int or item < 0) for item in first_values):
        raise PairError(f"malformed first-request cache evidence: {path}")
    cost_value = value["cost"].get("value")
    if value["cost"]["reported"] is True:
        try:
            parsed = decimal.Decimal(cost_value)
        except (decimal.InvalidOperation, TypeError) as error:
            raise PairError(f"malformed Provider-boundary cost evidence: {path}") from error
        if not parsed.is_finite() or parsed < 0:
            raise PairError(f"malformed Provider-boundary cost evidence: {path}")
        source = value["cost"].get("source")
        schedule = value["cost"].get("schedule")
        if (
            not isinstance(source, str)
            or not source.startswith("https://")
            or not isinstance(schedule, str)
            or not schedule
        ):
            raise PairError(f"Provider-boundary cost lacks rate provenance: {path}")
    elif cost_value is not None:
        raise PairError(f"unreported Provider-boundary cost must remain null: {path}")
    return value


def aggregate_provider_meter(values: list[dict[str, Any]]) -> dict[str, Any]:
    if not values:
        raise PairError("cannot aggregate empty Provider-boundary evidence")
    complete_runs = [provider_meter_usage_complete(value) for value in values]
    usage_complete = all(complete_runs)
    cache_complete = usage_complete and all(value["cacheSplitReported"] is True for value in values)
    reasoning_complete = usage_complete and all(value["reasoningTokensReported"] is True for value in values)
    cost_complete = cache_complete and all(value["cost"]["reported"] is True for value in values)
    cost_identities = {provider_meter_price_identity(value["cost"]) for value in values}
    if len(cost_identities) != 1:
        raise PairError("Provider-boundary cost evidence uses inconsistent rate identities")
    price_identity = next(iter(cost_identities))
    cost = (
        decimal_sum([decimal.Decimal(value["cost"]["value"]) for value in values])
        if cost_complete
        else None
    )
    first_cache_complete = all(
        value.get("firstRequestCacheHitTokens") is not None
        and value.get("firstRequestCacheMissTokens") is not None
        for value in values
    )
    shape_fields = (
        "messages", "toolDefinitions", "systemMessageBytes", "userMessageBytes",
        "assistantMessageBytes", "toolResultMessageBytes", "otherMessageBytes",
        "toolDefinitionBytes",
    )
    shape_complete = all(
        value["requestShape"]["analyzedRequests"] == value["requests"]
        and value["requestShape"]["unanalyzedRequests"] == 0
        for value in values
    )
    return {
        "runs": len(values),
        "requests": sum(value["requests"] for value in values),
        "responsesWithUsage": sum(value["responsesWithUsage"] for value in values),
        "responsesWithFinalUsage": sum(value["responsesWithFinalUsage"] for value in values),
        "responsesWithoutUsage": sum(value["responsesWithoutUsage"] for value in values),
        "transportFailures": sum(value["transportFailures"] for value in values),
        "promptTokens": sum(value["promptTokens"] for value in values),
        "outputTokens": sum(value["outputTokens"] for value in values),
        "cacheHitTokens": sum(value["cacheHitTokens"] for value in values),
        "cacheMissTokens": sum(value["cacheMissTokens"] for value in values),
        "reasoningTokens": sum(value["reasoningTokens"] for value in values),
        "requestBodyBytes": sum(value["requestBodyBytes"] for value in values),
        "requestShape": {
            "measurement": "normalized-json-item-bytes",
            "tokenEstimate": False,
            "complete": shape_complete,
            "analyzedRequests": sum(value["requestShape"]["analyzedRequests"] for value in values),
            "unanalyzedRequests": sum(value["requestShape"]["unanalyzedRequests"] for value in values),
            **{
                name: sum(value["requestShape"][name] for value in values)
                for name in shape_fields
            },
            "largestMessageBytes": max(value["requestShape"]["largestMessageBytes"] for value in values),
        },
        "usageCompleteRuns": sum(complete_runs),
        "requestsSettledRuns": sum(value["requestsSettled"] is True for value in values),
        "cacheSplitReportedRuns": sum(value["cacheSplitReported"] is True for value in values),
        "reasoningTokensReportedRuns": sum(value["reasoningTokensReported"] is True for value in values),
        "costReportedRuns": sum(value["cost"]["reported"] is True for value in values),
        "usageComplete": usage_complete,
        "cacheSplitReported": cache_complete,
        "reasoningTokensReported": reasoning_complete,
        "firstRequestCacheSplitReported": first_cache_complete,
        "firstRequestCacheHitTokens": (
            sum(value["firstRequestCacheHitTokens"] for value in values)
            if first_cache_complete else None
        ),
        "firstRequestCacheMissTokens": (
            sum(value["firstRequestCacheMissTokens"] for value in values)
            if first_cache_complete else None
        ),
        "latencyMs": {
            name: max(
                (value["latencyMs"][name] for value in values if value["latencyMs"][name] is not None),
                default=None,
            )
            for name in ("upstreamHeadersP95", "firstByteP95", "completeP95")
        },
        "latencyAdmission": {
            "admissible": False,
            "reason": "meter-transport-does-not-preserve-native-provider-http2-or-connection-pooling",
        },
        "cost": {
            "reported": cost_complete,
            "value": None if cost is None else format(cost, "f"),
            "currency": None if price_identity is None else price_identity.currency,
            "source": None if price_identity is None else price_identity.source,
            "schedule": None if price_identity is None else price_identity.schedule,
            "pricesPerMillion": None if price_identity is None else {
                "uncachedInput": format(price_identity.uncached_input_per_million, "f"),
                "cacheHit": format(price_identity.cache_hit_per_million, "f"),
                "output": format(price_identity.output_per_million, "f"),
            },
        },
    }


def provider_meter_comparison(
    output: Path,
    plan: dict[str, Any],
    comparison: dict[str, Any],
) -> dict[str, Any] | None:
    meter_plan = plan["execution"]["providerBoundaryMeter"]
    if meter_plan.get("enabled") is not True:
        return None
    planned_pricing = planned_provider_meter_pricing(meter_plan)
    by_arm: dict[str, list[dict[str, Any]]] = {"baseline": [], "candidate": []}
    evidence: list[dict[str, Any]] = []
    for task in plan["manifest"]["tasks"]:
        for arm in ("baseline", "candidate"):
            path = output / "provider-meter" / arm / f"{task}.json"
            value = load_provider_meter(path)
            if provider_meter_price_identity(value["cost"]) != planned_pricing:
                raise PairError(f"Provider rate identity does not match the frozen plan: {task}/{arm}")
            by_arm[arm].append(value)
            evidence.append({
                "taskId": task,
                "arm": arm,
                "sha256": sha256_file(path),
            })
    aggregates = {arm: aggregate_provider_meter(values) for arm, values in by_arm.items()}
    baseline = aggregates["baseline"]
    candidate = aggregates["candidate"]
    differences: dict[str, Any] = {
        name: candidate[name] - baseline[name]
        for name in (
            "requests", "transportFailures", "promptTokens", "outputTokens", "cacheHitTokens",
            "cacheMissTokens", "reasoningTokens", "requestBodyBytes",
        )
    }
    differences["requestShape"] = {
        name: candidate["requestShape"][name] - baseline["requestShape"][name]
        for name in (
            "messages", "toolDefinitions", "systemMessageBytes", "userMessageBytes",
            "assistantMessageBytes", "toolResultMessageBytes", "otherMessageBytes",
            "toolDefinitionBytes", "largestMessageBytes",
        )
    }
    if baseline["cost"]["reported"] and candidate["cost"]["reported"]:
        differences["cost"] = format(
            decimal.Decimal(candidate["cost"]["value"])
            - decimal.Decimal(baseline["cost"]["value"]),
            "f",
        )
    else:
        differences["cost"] = None
    self_report: dict[str, Any] = {}
    for arm in ("baseline", "candidate"):
        harness = comparison.get(arm)
        meter = aggregates[arm]
        comparable = (
            isinstance(harness, dict)
            and harness.get("inputTokensReportedRuns") == meter["runs"]
            and harness.get("outputTokensReportedRuns") == meter["runs"]
            and meter["usageComplete"] is True
        )
        cache_comparable = (
            comparable
            and harness.get("cachedInputTokensReportedRuns") == meter["runs"]
            and meter["cacheSplitReported"] is True
        )
        self_report[arm] = {
            "comparable": comparable,
            "cacheComparable": cache_comparable,
            "inputTokensHarnessMinusMeter": (
                harness["inputTokens"] - meter["promptTokens"] if comparable else None
            ),
            "outputTokensHarnessMinusMeter": (
                harness["outputTokens"] - meter["outputTokens"] if comparable else None
            ),
            "cachedInputTokensHarnessMinusMeter": (
                harness["cachedInputTokens"] - meter["cacheHitTokens"]
                if cache_comparable else None
            ),
        }
    first_arm_counts = {
        arm: sum(order[0] == arm for order in plan["execution"]["armOrderByTask"].values())
        for arm in ("baseline", "candidate")
    }
    order_balanced = (
        len(plan["manifest"]["tasks"]) >= 2
        and abs(first_arm_counts["baseline"] - first_arm_counts["candidate"]) <= 1
    )
    token_admissible = all(
        self_report[arm]["comparable"] is True
        and self_report[arm]["inputTokensHarnessMinusMeter"] == 0
        and self_report[arm]["outputTokensHarnessMinusMeter"] == 0
        for arm in ("baseline", "candidate")
    )
    cache_admissible = (
        token_admissible
        and order_balanced
        and baseline["cacheSplitReported"] is True
        and candidate["cacheSplitReported"] is True
        and baseline["firstRequestCacheSplitReported"] is True
        and candidate["firstRequestCacheSplitReported"] is True
        and all(
            self_report[arm]["cacheComparable"] is True
            and self_report[arm]["cachedInputTokensHarnessMinusMeter"] == 0
            for arm in ("baseline", "candidate")
        )
    )
    cost_admissible = (
        cache_admissible
        and baseline["cost"]["reported"] is True
        and candidate["cost"]["reported"] is True
    )
    return {
        "schemaVersion": 1,
        "kind": "compileflow.provider-boundary-comparison",
        "baseline": baseline,
        "candidate": candidate,
        "candidateMinusBaseline": differences,
        "selfReportDivergence": self_report,
        "executionOrderByTask": plan["execution"]["armOrderByTask"],
        "executionOrderBalanced": order_balanced,
        "firstArmCounts": first_arm_counts,
        "admission": {
            "tokenEvidence": token_admissible,
            "cacheEvidence": cache_admissible,
            "costEvidence": cost_admissible,
        },
        "evidence": evidence,
        "contentRetained": False,
    }


def run_polybench_pair(arguments: argparse.Namespace) -> int:
    output = Path(arguments.output).resolve()
    materialized = Path(arguments.materialized).resolve()
    if output.exists():
        raise PairError(f"output already exists; refusing overwrite: {output}")
    try:
        output.relative_to(materialized)
        raise PairError("paired output must remain outside the materialized corpus")
    except ValueError:
        pass
    provisional_plan = polybench_plan(arguments)
    offline_admission = verified_offline_admission(arguments, provisional_plan)
    output.mkdir(parents=True)
    if not arguments.skip_product_build:
        run_process([
            "mvn", "-B", "-ntp", "-q", "-pl", ":longo-product-host",
            "-am", "-DskipTests", "-Dspotless.check.skip=true", "install",
        ], output / "product-build.stdout", environment=build_environment())
    bundle_first_party_adapters(arguments, output)
    # The exact paid plan must point at the self-contained artifacts that are
    # actually executed. Rebuild it only after bundling; otherwise the plan
    # silently binds the source entry points and the bundle is dead evidence.
    plan = polybench_plan(arguments)
    if (plan["manifest"] != provisional_plan["manifest"]
            or plan["modelProfile"] != provisional_plan["modelProfile"]
            or plan["execution"] != provisional_plan["execution"]):
        raise PairError("bundling changed non-adapter PolyBench plan identity")
    plan["execution"]["offlineAdmission"] = offline_admission
    require_exact_adapter_identities(plan)
    verify_product_protocol_before_credential(output)
    # Credential admission deliberately happens after offline reverification,
    # the Product build, exact adapter bundling, and a real Java-to-TypeScript
    # terminal-event parse. None of those operations can cause a paid Provider
    # request.
    require_model_environment(arguments)
    public_plan = {key: value for key, value in plan.items() if key != "_adapterArgv"}
    (output / "plan.json").write_bytes(canonical(public_plan) + b"\n")
    with provider_budget_run(arguments, plan, output) as budget:
        for task in plan["manifest"]["tasks"]:
            for arm in plan["execution"]["armOrderByTask"][task]:
                trial_output = output / arm / task
                trial_output.parent.mkdir(parents=True, exist_ok=True)
                meter_path = output / "provider-meter" / arm / f"{task}.json"
                with provider_meter_run(arguments, meter_path, budget=budget, task=task, arm=arm) as environment:
                    run_process(
                        polybench_trial_command(arguments, plan, task, arm, trial_output),
                        output / f"{arm}-{task}.stdout.json",
                        environment=arm_model_environment(arguments, plan, arm, environment),
                    )
                trial_path = trial_output / "trial.json"
                observed, _ = validate_polybench_trial(
                    trial_path, plan, arguments, arm, task,
                    accept_rejected_model=True,
                )
                admission_status = provider_admission_http_status(
                    trial_output / "trajectory.jsonl"
                )
                if admission_status is not None:
                    rejection = write_provider_admission_rejection(
                        output, plan, task, arm, observed, admission_status,
                    )
                    print(json.dumps(rejection, ensure_ascii=False, indent=2))
                    return 2
                if getattr(arguments, "candidate_first_fail_fast", False) and arm == "candidate":
                    if observed["verifiedTaskSuccess"] is not True:
                        rejection = write_candidate_screening_rejection(
                            output, plan, task, observed,
                        )
                        print(json.dumps(rejection, ensure_ascii=False, indent=2))
                        return 2
    baseline_results: list[dict[str, Any]] = []
    candidate_results: list[dict[str, Any]] = []
    pairs: list[dict[str, Any]] = []
    for task in plan["manifest"]["tasks"]:
        baseline_path = output / "baseline" / task / "trial.json"
        candidate_path = output / "candidate" / task / "trial.json"
        baseline, baseline_fingerprint = validate_polybench_trial(
            baseline_path, plan, arguments, "baseline", task,
        )
        candidate, candidate_fingerprint = validate_polybench_trial(
            candidate_path, plan, arguments, "candidate", task,
        )
        if baseline_fingerprint != candidate_fingerprint:
            raise PairError(f"baseline/candidate mechanical environment differs for {task}")
        baseline_results.append(baseline)
        candidate_results.append(candidate)
        pairs.append({
            "comparisonFingerprint": baseline_fingerprint,
            "taskId": task,
            "baselineHarness": baseline["harness"],
            "candidateHarness": candidate["harness"],
            "baselineSuccess": baseline["verifiedTaskSuccess"],
            "candidateSuccess": candidate["verifiedTaskSuccess"],
            "baselineProductCompleted": baseline["productCompleted"],
            "candidateProductCompleted": candidate["productCompleted"],
            "baselineBehaviorResolved": baseline["behaviorResolved"],
            "candidateBehaviorResolved": candidate["behaviorResolved"],
            "baselineTrialSha256": sha256_file(baseline_path),
            "candidateTrialSha256": sha256_file(candidate_path),
            **({} if "runLimitsReceipt" not in baseline and "runLimitsReceipt" not in candidate else {
                "runLimitsComparison": compare_run_limits(baseline, candidate),
            }),
        })
    baseline_aggregate = aggregate_polybench(baseline_results)
    candidate_aggregate = aggregate_polybench(candidate_results)
    comparison = {
        "schemaVersion": 1,
        "generatedAt": utc_now(),
        "pairedRuns": len(pairs),
        "baseline": baseline_aggregate,
        "candidate": candidate_aggregate,
        "candidateMinusBaseline": {
            key: candidate_aggregate[key] - baseline_aggregate[key]
            for key, value in baseline_aggregate.items()
            if isinstance(value, (int, float)) and type(value) is not bool
        },
        "pairs": pairs,
        "verificationEnvelope": "polybench-fresh-container-v1",
    }
    comparison["candidateMinusBaseline"]["cost"] = format(
        decimal.Decimal(candidate_aggregate["cost"])
        - decimal.Decimal(baseline_aggregate["cost"]),
        "f",
    )
    meter_comparison = provider_meter_comparison(output, plan, comparison)
    if meter_comparison is not None:
        comparison["providerBoundary"] = meter_comparison
    comparison_path = output / "comparison.json"
    comparison_path.write_bytes(canonical(comparison) + b"\n")
    summary = {
        "schemaVersion": 1,
        "kind": "compileflow.deepseek-pair-result",
        "generatedAt": utc_now(),
        "providerRequestBudget": provider_budget_evidence(output),
        "purpose": "development",
        "planSha256": sha256_file(output / "plan.json"),
        "comparisonSha256": sha256_file(comparison_path),
        "plan": public_plan,
        "comparison": comparison,
    }
    (output / "pair-result.json").write_bytes(canonical(summary) + b"\n")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


def run_polybench_screen(arguments: argparse.Namespace) -> int:
    output = Path(arguments.output).resolve()
    materialized = Path(arguments.materialized).resolve()
    if output.exists():
        raise PairError(f"output already exists; refusing overwrite: {output}")
    try:
        output.relative_to(materialized)
        raise PairError("screen output must remain outside the materialized corpus")
    except ValueError:
        pass
    provisional_plan = polybench_screen_plan(arguments)
    offline_admission = verified_offline_admission(arguments, provisional_plan)
    output.mkdir(parents=True)
    if not arguments.skip_product_build:
        run_process([
            "mvn", "-B", "-ntp", "-q", "-pl", ":longo-product-host",
            "-am", "-DskipTests", "-Dspotless.check.skip=true", "install",
        ], output / "product-build.stdout", environment=build_environment())
    bundle_first_party_adapters(arguments, output)
    plan = polybench_screen_plan(arguments)
    if (plan["manifest"] != provisional_plan["manifest"]
            or plan["modelProfile"] != provisional_plan["modelProfile"]
            or plan["execution"] != provisional_plan["execution"]):
        raise PairError("bundling changed non-adapter Product screen identity")
    plan["execution"]["offlineAdmission"] = offline_admission
    require_exact_adapter_identities(plan)
    verify_product_protocol_before_credential(output)
    require_model_environment(arguments)
    public_plan = {key: value for key, value in plan.items() if key != "_adapterArgv"}
    plan_path = output / "plan.json"
    plan_path.write_bytes(canonical(public_plan) + b"\n")
    task = plan["manifest"]["tasks"][0]
    trial_output = output / "candidate" / task
    trial_output.parent.mkdir(parents=True, exist_ok=True)
    meter_path = output / "provider-meter" / "candidate" / f"{task}.json"
    with provider_budget_run(arguments, plan, output) as budget:
        with provider_meter_run(arguments, meter_path, budget=budget, task=task, arm="candidate") as environment:
            run_process(
                polybench_trial_command(arguments, plan, task, "candidate", trial_output),
                output / f"candidate-{task}.stdout.json",
                environment=environment,
            )
    trial_path = trial_output / "trial.json"
    trial, comparison_fingerprint = validate_polybench_trial(
        trial_path, plan, arguments, "candidate", task,
    )
    phase = aggregate_content_free_phase_attribution([trial])
    if phase is None:
        raise PairError("Product screen lacks content-free response phase attribution")
    meter = load_provider_meter(meter_path) if provider_meter_enabled(arguments) else None
    summary = {
        "schemaVersion": 1,
        "kind": "compileflow.deepseek-product-screen-result",
        "generatedAt": utc_now(),
        "providerRequestBudget": provider_budget_evidence(output),
        "purpose": "development",
        "taskId": task,
        "planSha256": sha256_file(plan_path),
        "candidateTrialSha256": sha256_file(trial_path),
        "candidateTrajectorySha256": sha256_file(trial_output / "trajectory.jsonl"),
        "comparisonFingerprint": comparison_fingerprint,
        "modelProfile": plan["modelProfile"],
        "verifiedTaskSuccess": trial["verifiedTaskSuccess"],
        "behaviorResolved": trial["behaviorResolved"],
        "productCompleted": trial["productCompleted"],
        "metrics": trial["metrics"],
        "contentFreePhaseAttribution": phase,
        "providerBoundary": (
            None if meter is None else {
                "sha256": sha256_file(meter_path),
                "contentRetained": False,
                "requests": meter["requests"],
                "promptTokens": meter["promptTokens"],
                "outputTokens": meter["outputTokens"],
                "cacheHitTokens": meter["cacheHitTokens"],
                "cacheMissTokens": meter["cacheMissTokens"],
                "reasoningTokens": meter["reasoningTokens"],
                "requestsSettled": meter["requestsSettled"],
            }
        ),
        "admission": {
            "singleProductArm": True,
            "pairedComparison": False,
            "promotionEligible": False,
            "formalHeldOutEvidence": False,
            "rerunForSelectionAllowed": False,
        },
    }
    result_path = output / "screen-result.json"
    result_path.write_bytes(canonical(summary) + b"\n")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0 if trial["verifiedTaskSuccess"] is True else 2


def run_pair(arguments: argparse.Namespace) -> int:
    output = Path(arguments.output).resolve()
    if output.exists():
        raise PairError(f"output already exists; refusing overwrite: {output}")
    provisional_plan = pair_plan(arguments)
    preflight_development_admission(arguments, provisional_plan)
    output.mkdir(parents=True)
    if not arguments.skip_product_build:
        run_process([
            "mvn", "-B", "-ntp", "-q", "-pl", ":longo-product-host",
            "-am", "-DskipTests", "-Dspotless.check.skip=true", "install",
        ], output / "product-build.stdout", environment=build_environment())
    bundle_first_party_adapters(arguments, output)
    plan = pair_plan(arguments)
    if (plan["manifest"] != provisional_plan["manifest"]
            or plan["modelProfile"] != provisional_plan["modelProfile"]
            or plan["execution"] != provisional_plan["execution"]
            or plan["pairKind"] != provisional_plan["pairKind"]):
        raise PairError("bundling changed non-adapter pair plan identity")
    development_admission = development_admission_plan_facts(arguments, plan)
    if development_admission is not None:
        plan["execution"]["developmentAdmission"] = development_admission
    require_exact_adapter_identities(plan)
    verify_product_protocol_before_credential(output)
    require_model_environment(arguments)
    public_plan = {key: value for key, value in plan.items() if key != "_adapterArgv"}
    (output / "plan.json").write_bytes(canonical(public_plan) + b"\n")
    with provider_budget_run(arguments, plan, output) as budget:
        for task in plan["manifest"]["tasks"]:
            for arm in plan["execution"]["armOrderByTask"][task]:
                run_output = output / arm / task
                run_output.parent.mkdir(parents=True, exist_ok=True)
                meter_path = output / "provider-meter" / arm / f"{task}.json"
                with provider_meter_run(arguments, meter_path, budget=budget, task=task, arm=arm) as environment:
                    run_process(
                        bench_run_command(arguments, plan, task, arm, run_output),
                        output / f"{arm}-{task}.stdout.json",
                        allow_unresolved=True,
                        environment=arm_model_environment(arguments, plan, arm, environment),
                    )
                if getattr(arguments, "candidate_first_fail_fast", False) and arm == "candidate":
                    candidate_result = load_json(run_output / "result.json")
                    observed = trajectory_profile(run_output / "trajectory.jsonl")
                    expected = {
                        "provider": "deepseek",
                        "model": arguments.model,
                        "reasoningEffort": planned_reasoning_effort(plan, "candidate"),
                    }
                    if observed != expected:
                        raise PairError(f"candidate/{task} executed a different model profile")
                    if candidate_result.get("verifiedTaskSuccess") is not True:
                        rejection = {
                            "schemaVersion": 1,
                            "kind": "compileflow.deepseek-candidate-screening-rejection",
                            "generatedAt": utc_now(),
                            "purpose": arguments.purpose,
                            "planSha256": sha256_file(output / "plan.json"),
                            "taskId": task,
                            "firstArm": "candidate",
                            "candidateResultSha256": sha256_file(run_output / "result.json"),
                            "candidateTrajectorySha256": sha256_file(run_output / "trajectory.jsonl"),
                            "verifiedTaskSuccess": False,
                            "pairCompleted": False,
                            "rerunAllowedForSelection": False,
                            "reason": "Candidate failed strict verification; baseline was not run to avoid non-informative Provider spend.",
                        }
                        (output / "screening-rejection.json").write_bytes(canonical(rejection) + b"\n")
                        print(json.dumps(rejection, ensure_ascii=False, indent=2))
                        return 2
    for task in plan["manifest"]["tasks"]:
        for arm in ("baseline", "candidate"):
            observed = trajectory_profile(output / arm / task / "trajectory.jsonl")
            expected_profile = {
                "provider": "deepseek",
                "model": arguments.model,
                "reasoningEffort": planned_reasoning_effort(plan, arm),
            }
            if observed != expected_profile:
                raise PairError(f"{arm}/{task} executed a different model profile")
    comparison_path = output / "comparison.json"
    run_process([
        sys.executable, str(BENCH), "compare",
        "--baseline", str(output / "baseline"),
        "--candidate", str(output / "candidate"),
        "--output", str(comparison_path),
    ], output / "comparison.stdout.json")
    comparison = load_json(comparison_path)
    meter_comparison = provider_meter_comparison(output, plan, comparison)
    if meter_comparison is not None:
        comparison["providerBoundary"] = meter_comparison
        comparison_path.write_bytes(canonical(comparison) + b"\n")
    summary = {
        "schemaVersion": 1,
        "kind": "compileflow.deepseek-pair-result",
        "generatedAt": utc_now(),
        "providerRequestBudget": provider_budget_evidence(output),
        "purpose": arguments.purpose,
        "planSha256": sha256_file(output / "plan.json"),
        "comparisonSha256": sha256_file(comparison_path),
        "plan": public_plan,
        "comparison": comparison,
    }
    (output / "pair-result.json").write_bytes(canonical(summary) + b"\n")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


def unverified_run_budget() -> dict[str, str]:
    """Describe the current evaluator boundary without trusting a result's self-assertion.

    Adapter identities, model output limits and OCI limits do not prove that both
    executors applied equivalent enforcement and complete accounting scope.
    New Product trajectories retain actual invocation limits and bind them to
    executor artifacts, but those facts alone do not prove reservation policy,
    auxiliary call scope, or complete cost. An added JSON flag cannot qualify them.
    """
    return {
        "status": "UNVERIFIED",
        "scope": "same-model-mechanical-envelope",
        "reasonCode": "cumulative-run-budget-unverified",
        "reason": "Equivalent cumulative enforcement, auxiliary-call scope and complete cost are not proven for both executors.",
        "invocationEvidenceScheme": "retained-run-limits-executor-binding-v1",
    }


def with_run_budget_admission(quality: dict[str, Any]) -> dict[str, Any]:
    """Preserve observed quality conditions while withholding unsupported promotion."""
    return {
        **quality,
        "observedQualityPassed": quality["passed"],
        "budgetComparability": unverified_run_budget(),
        "passed": False,
    }


def pair_quality(
    result: dict[str, Any],
    expected_purpose: str,
    expected_pair_kind: str = "minimal-product",
) -> dict[str, Any]:
    if (result.get("schemaVersion") != 1
            or result.get("kind") != "compileflow.deepseek-pair-result"
            or result.get("purpose") != expected_purpose):
        raise PairError(f"expected one {expected_purpose} DeepSeek pair result")
    plan = result.get("plan")
    if (not isinstance(plan, dict)
            or plan.get("schemaVersion") != 1
            or plan.get("kind") != "compileflow.deepseek-pair-plan"):
        raise PairError("pair result is missing its exact public plan")
    if plan.get("pairKind", "minimal-product") != expected_pair_kind:
        raise PairError(f"expected {expected_pair_kind} pair evidence")
    manifest = plan.get("manifest")
    if not isinstance(manifest, dict) or manifest.get("purpose") != expected_purpose:
        raise PairError("pair result plan purpose does not match its result purpose")
    if result.get("planSha256") != sha256_evidence(plan):
        raise PairError("pair result plan digest does not match its embedded plan")
    comparison = result.get("comparison")
    if not isinstance(comparison, dict):
        raise PairError("pair result is missing its comparison")
    if result.get("comparisonSha256") != sha256_evidence(comparison):
        raise PairError("pair result comparison digest does not match its embedded comparison")
    baseline = comparison.get("baseline")
    candidate = comparison.get("candidate")
    pairs = comparison.get("pairs")
    if not isinstance(baseline, dict) or not isinstance(candidate, dict) or not isinstance(pairs, list):
        raise PairError("pair comparison is malformed")
    runs = comparison.get("pairedRuns")
    if not isinstance(runs, int) or runs < 1 or runs != len(pairs):
        raise PairError("pair comparison run count is invalid")
    if baseline.get("runs") != runs or candidate.get("runs") != runs:
        raise PairError("pair aggregate run counts do not match paired runs")
    tasks = manifest.get("tasks")
    if (not isinstance(tasks, list) or len(tasks) != runs
            or any(not isinstance(task, str) for task in tasks)):
        raise PairError("pair result manifest task set is invalid")
    recovery = plan.get("recovery")
    if recovery is not None:
        source_tasks = recovery.get("sourcePlannedTasks") if isinstance(recovery, dict) else None
        # A recovered subset preserves observations, but cannot erase failed or
        # incomplete planned tasks from the quality or paid-admission decision.
        if (
            not isinstance(source_tasks, list)
            or any(not isinstance(task, str) for task in source_tasks)
            or len(source_tasks) != len(tasks)
            or set(source_tasks) != set(tasks)
            or recovery.get("scheme") != "complete-accepted-raw-trial-subset-v1"
            or recovery.get("selectedTasks") != tasks
            or recovery.get("rejectedOrIncompleteTasksNotReclassified") != []
        ):
            raise PairError("recovered evidence must retain the complete frozen task cohort")
    baseline_arm = plan.get("arms", {}).get("baseline") if isinstance(plan.get("arms"), dict) else None
    candidate_arm = plan.get("arms", {}).get("candidate") if isinstance(plan.get("arms"), dict) else None
    if not isinstance(baseline_arm, dict) or not isinstance(candidate_arm, dict):
        raise PairError("pair result plan is missing an experiment arm")
    observed_tasks: list[str] = []
    for item in pairs:
        if (not isinstance(item, dict)
                or type(item.get("baselineSuccess")) is not bool
                or type(item.get("candidateSuccess")) is not bool
                or not isinstance(item.get("taskId"), str)
                or not isinstance(item.get("comparisonFingerprint"), str)
                or re.fullmatch(r"[a-f0-9]{64}", item["comparisonFingerprint"]) is None):
            raise PairError("pair comparison contains malformed task evidence")
        observed_tasks.append(item["taskId"])
        for side, arm in (("baselineHarness", baseline_arm), ("candidateHarness", candidate_arm)):
            harness = item.get(side)
            expected_harness = {
                "id": arm.get("harness"),
                "revision": arm.get("revision"),
                "variant": arm.get("variant"),
                **({} if arm.get("experiment") is None else {"experiment": arm["experiment"]}),
            }
            if harness != expected_harness:
                raise PairError(f"pair comparison {side} does not match its declared arm")
    if len(set(observed_tasks)) != runs or set(observed_tasks) != set(tasks):
        raise PairError("pair comparison task identities do not match the plan")
    regressions = sum(
        item.get("baselineSuccess") is True and item.get("candidateSuccess") is not True
        for item in pairs if isinstance(item, dict)
    )
    wins = sum(
        item.get("baselineSuccess") is not True and item.get("candidateSuccess") is True
        for item in pairs if isinstance(item, dict)
    )
    baseline_input_complete = baseline.get("inputTokensReportedRuns") == runs
    baseline_output_complete = baseline.get("outputTokensReportedRuns") == runs
    candidate_input_complete = candidate.get("inputTokensReportedRuns") == runs
    candidate_output_complete = candidate.get("outputTokensReportedRuns") == runs
    baseline_cost_reported = baseline.get("costReportedRuns")
    candidate_cost_reported = candidate.get("costReportedRuns")
    cost_complete = baseline_cost_reported == runs and candidate_cost_reported == runs
    cost_unreported = baseline_cost_reported == 0 and candidate_cost_reported == 0
    baseline_solved = sum(item.get("baselineSuccess") is True for item in pairs if isinstance(item, dict))
    candidate_solved = sum(item.get("candidateSuccess") is True for item in pairs if isinstance(item, dict))
    input_efficiency = efficiency_non_regression(
        baseline, candidate, "inputTokensPerSolved", baseline_solved, candidate_solved,
    )
    total_token_efficiency = efficiency_non_regression(
        baseline, candidate, "totalTokensPerSolved", baseline_solved, candidate_solved,
    )
    tool_efficiency = efficiency_non_regression(
        baseline, candidate, "toolCallsPerSolved", baseline_solved, candidate_solved,
    )
    model_calls_complete = all(
        type(aggregate.get("modelCallsReportedRuns", runs)) is int
        and aggregate.get("modelCallsReportedRuns", runs) == runs
        for aggregate in (baseline, candidate)
    )
    model_call_efficiency = model_calls_complete and efficiency_non_regression(
        baseline, candidate, "modelCallsPerSolved", baseline_solved, candidate_solved,
    )
    wall_clock_efficiency = efficiency_non_regression(
        baseline, candidate, "wallClockMsPerSolved", baseline_solved, candidate_solved,
    )
    cost_efficiency = (
        efficiency_non_regression(
            baseline, candidate, "costPerSolved", baseline_solved, candidate_solved,
        )
        if cost_complete else None
    )
    return with_run_budget_admission({
        "runs": runs,
        "baselineSuccessRate": baseline.get("verifiedSuccessRate"),
        "candidateSuccessRate": candidate.get("verifiedSuccessRate"),
        "wins": wins,
        "regressions": regressions,
        "baselineInputUsageComplete": baseline_input_complete,
        "baselineOutputUsageComplete": baseline_output_complete,
        "candidateInputUsageComplete": candidate_input_complete,
        "candidateOutputUsageComplete": candidate_output_complete,
        "costUsageComplete": cost_complete,
        "costUsageUnreportedForBothArms": cost_unreported,
        "inputTokensPerSolvedNonRegression": input_efficiency,
        "totalTokensPerSolvedNonRegression": total_token_efficiency,
        "toolCallsPerSolvedNonRegression": tool_efficiency,
        "modelCallsReportedForBothArms": model_calls_complete,
        "modelCallsPerSolvedNonRegression": model_call_efficiency,
        "wallClockMsPerSolvedNonRegression": wall_clock_efficiency,
        "costPerSolvedNonRegression": cost_efficiency,
        "unknownOperations": candidate.get("unknownOperations"),
        "manualInterventions": candidate.get("manualInterventions"),
        "passed": (
            isinstance(candidate.get("verifiedSuccessRate"), (int, float))
            and isinstance(baseline.get("verifiedSuccessRate"), (int, float))
            and candidate["verifiedSuccessRate"] > baseline["verifiedSuccessRate"]
            and wins > 0 and regressions == 0
            and baseline_input_complete and baseline_output_complete
            and candidate_input_complete and candidate_output_complete
            and input_efficiency and total_token_efficiency and tool_efficiency and model_call_efficiency
            and wall_clock_efficiency
            and (cost_unreported or cost_efficiency is True)
            and candidate.get("unknownOperations") == 0
            and candidate.get("manualInterventions") == 0
        ),
    })


def frozen_candidate_signature(plan: Any) -> dict[str, Any]:
    """Returns the model/Harness identity that must be frozen before held-out use."""
    if not isinstance(plan, dict):
        raise PairError("pair evidence is missing its frozen public plan")
    arms = plan.get("arms")
    if not isinstance(arms, dict):
        raise PairError("pair plan is missing its frozen Harness arms")
    result: dict[str, Any] = {
        "pairKind": plan.get("pairKind", "minimal-product"),
        "modelProfile": plan.get("modelProfile"),
        "execution": {
            key: plan.get("execution", {}).get(key)
            for key in ("executionProfile", "networkPolicy", "toolchainFingerprint", "resources")
        },
        "arms": {},
    }
    for name in ("baseline", "candidate"):
        arm = arms.get(name)
        if not isinstance(arm, dict):
            raise PairError(f"pair plan is missing its frozen {name} arm")
        result["arms"][name] = {
            key: arm.get(key)
            for key in (
                "harness", "revision", "variant", "adapterExecutableSha256",
                "adapterBundleSha256", "experiment",
            )
            if key in arm
        }
    return result


def development_admission_plan_facts(
    arguments: argparse.Namespace,
    held_out_plan: dict[str, Any],
) -> dict[str, Any] | None:
    """Blocks paid held-out execution until the frozen candidate passes development."""
    evidence_value = getattr(arguments, "development_evidence", None)
    purpose = held_out_plan.get("manifest", {}).get("purpose")
    if purpose == "development":
        if evidence_value is not None:
            raise PairError("--development-evidence is only valid for held-out execution")
        return None
    if purpose != "held-out":
        raise PairError("paid pair plan has an unsupported purpose")
    if not isinstance(evidence_value, str) or not evidence_value:
        raise PairError(
            "paid held-out runs require --development-evidence before credential admission",
        )
    minimum = getattr(arguments, "minimum_development_tasks", 5)
    if type(minimum) is not int or not 1 <= minimum <= 10_000:
        raise PairError("--minimum-development-tasks must be in [1, 10000]")
    path = Path(evidence_value).resolve()
    if not path.is_file() or path.is_symlink():
        raise PairError("development evidence must be an available regular file")
    development = load_json(path)
    plan = development.get("plan") if isinstance(development, dict) else None
    if not isinstance(plan, dict):
        raise PairError("development evidence is missing its exact public plan")
    pair_kind = held_out_plan.get("pairKind", "minimal-product")
    quality = (
        product_ablation_quality(development, "development")
        if pair_kind == "product-ablation"
        else pair_quality(development, "development")
    )
    if frozen_candidate_signature(plan) != frozen_candidate_signature(held_out_plan):
        raise PairError("held-out execution differs from the frozen development candidate")
    if quality["runs"] < minimum or quality["passed"] is not True:
        raise PairError(
            "development quality gate failed; cumulative Run budget comparability is unverified; "
            "refusing paid held-out execution",
        )
    result = {
        "evidence": "compileflow-development-before-held-out-v1",
        "developmentResultSha256": sha256_file(path),
        "minimumTasks": minimum,
        "observedTasks": quality["runs"],
        "qualityGatePassed": True,
        "frozenCandidateSha256": sha256_json(frozen_candidate_signature(plan)),
    }
    if getattr(arguments, "held_out_attestation", None):
        result["heldOutIntake"] = private_held_out_intake_facts(arguments, held_out_plan)
    return result


def preflight_development_admission(
    arguments: argparse.Namespace,
    held_out_plan: dict[str, Any],
) -> None:
    """Rejects absent/failed development evidence before any local build or secret read.

    Exact frozen-adapter identity is intentionally checked later against the
    post-bundle paid plan by ``development_admission_plan_facts``.
    """
    purpose = held_out_plan.get("manifest", {}).get("purpose")
    evidence_value = getattr(arguments, "development_evidence", None)
    if purpose == "development":
        if evidence_value is not None:
            raise PairError("--development-evidence is only valid for held-out execution")
        return
    if purpose != "held-out":
        raise PairError("paid pair plan has an unsupported purpose")
    if not isinstance(evidence_value, str) or not evidence_value:
        raise PairError(
            "paid held-out runs require --development-evidence before credential admission",
        )
    minimum = getattr(arguments, "minimum_development_tasks", 5)
    if type(minimum) is not int or not 1 <= minimum <= 10_000:
        raise PairError("--minimum-development-tasks must be in [1, 10000]")
    path = Path(evidence_value).resolve()
    if not path.is_file() or path.is_symlink():
        raise PairError("development evidence must be an available regular file")
    development = load_json(path)
    pair_kind = held_out_plan.get("pairKind", "minimal-product")
    quality = (
        product_ablation_quality(development, "development")
        if pair_kind == "product-ablation"
        else pair_quality(development, "development")
    )
    if quality["runs"] < minimum or quality["passed"] is not True:
        raise PairError(
            "development quality gate failed; cumulative Run budget comparability is unverified; "
            "refusing paid held-out execution",
        )
    private_held_out_intake_facts(arguments, held_out_plan)


def efficiency_non_regression(
    baseline: dict[str, Any], candidate: dict[str, Any], metric: str,
    baseline_solved: int, candidate_solved: int,
) -> bool:
    """Requires one complete per-solved metric without inventing a zero-solve ratio."""
    baseline_efficiency = baseline.get("efficiency")
    candidate_efficiency = candidate.get("efficiency")
    if not isinstance(baseline_efficiency, dict) or not isinstance(candidate_efficiency, dict):
        return False
    baseline_value = baseline_efficiency.get(metric)
    candidate_value = candidate_efficiency.get(metric)
    if baseline_solved == 0:
        return baseline_value is None and candidate_solved > 0 and valid_efficiency_value(candidate_value)
    if not valid_efficiency_value(baseline_value) or not valid_efficiency_value(candidate_value):
        return False
    return decimal.Decimal(candidate_value) <= decimal.Decimal(baseline_value)


def valid_efficiency_value(value: Any) -> bool:
    if not isinstance(value, str):
        return False
    try:
        parsed = decimal.Decimal(value)
    except decimal.InvalidOperation:
        return False
    return parsed.is_finite() and parsed >= 0


def experiment_signature(plan: dict[str, Any]) -> dict[str, str]:
    if not isinstance(plan, dict):
        raise PairError("Product ablation admission is missing its plan")
    if plan.get("pairKind") != "product-ablation":
        raise PairError("Product ablation admission requires product-ablation pair evidence")
    arms = plan.get("arms")
    baseline = arms.get("baseline", {}).get("experiment") if isinstance(arms, dict) else None
    candidate = arms.get("candidate", {}).get("experiment") if isinstance(arms, dict) else None
    if (
        not isinstance(baseline, dict)
        or not isinstance(candidate, dict)
        or set(baseline) != {"id", "variable", "arm"}
        or set(candidate) != {"id", "variable", "arm"}
        or baseline["id"] != candidate["id"]
        or baseline["variable"] != candidate["variable"]
        or baseline["arm"] == candidate["arm"]
    ):
        raise PairError("Product ablation evidence has malformed or identical experiment arms")
    return {
        "id": baseline["id"],
        "variable": baseline["variable"],
        "baselineArm": baseline["arm"],
        "candidateArm": candidate["arm"],
    }


def ablation_quality(result: dict[str, Any], expected_purpose: str) -> dict[str, Any]:
    common = pair_quality(result, expected_purpose, "product-ablation")
    plan = result["plan"]
    signature = experiment_signature(plan)
    comparison = result["comparison"]
    boundary = comparison.get("providerBoundary")
    if (
        not isinstance(boundary, dict)
        or boundary.get("schemaVersion") != 1
        or boundary.get("kind") != "compileflow.provider-boundary-comparison"
        or boundary.get("contentRetained") is not False
        or not isinstance(boundary.get("admission"), dict)
        or not isinstance(boundary.get("baseline"), dict)
        or not isinstance(boundary.get("candidate"), dict)
    ):
        raise PairError("Product ablation result lacks exact Provider-boundary evidence")
    admission = boundary["admission"]
    baseline_meter = boundary["baseline"]
    candidate_meter = boundary["candidate"]
    self_report = boundary.get("selfReportDivergence")
    token_evidence = (
        isinstance(self_report, dict)
        and all(
            isinstance(self_report.get(arm), dict)
            and self_report[arm].get("comparable") is True
            and self_report[arm].get("inputTokensHarnessMinusMeter") == 0
            and self_report[arm].get("outputTokensHarnessMinusMeter") == 0
            for arm in ("baseline", "candidate")
        )
    )
    cache_evidence = (
        token_evidence
        and boundary.get("executionOrderBalanced") is True
        and all(
            meter.get("cacheSplitReported") is True
            and meter.get("firstRequestCacheSplitReported") is True
            for meter in (baseline_meter, candidate_meter)
        )
        and all(
            self_report[arm].get("cacheComparable") is True
            and self_report[arm].get("cachedInputTokensHarnessMinusMeter") == 0
            for arm in ("baseline", "candidate")
        )
    )
    cost_evidence = (
        cache_evidence
        and all(meter.get("cost", {}).get("reported") is True for meter in (baseline_meter, candidate_meter))
    )
    expected_admission = {
        "tokenEvidence": token_evidence,
        "cacheEvidence": cache_evidence,
        "costEvidence": cost_evidence,
    }
    if admission != expected_admission:
        raise PairError("Product ablation Provider-boundary admission is internally inconsistent")
    for aggregate in (comparison["baseline"], comparison["candidate"]):
        if (
            type(aggregate.get("toolCalls")) is not int
            or aggregate["toolCalls"] < 0
            or not isinstance(aggregate.get("cost"), str)
        ):
            raise PairError("Product ablation comparison lacks tool/cost aggregates")
    try:
        baseline_cost = decimal.Decimal(baseline_meter["cost"]["value"])
        candidate_cost = decimal.Decimal(candidate_meter["cost"]["value"])
    except (decimal.InvalidOperation, KeyError, TypeError) as error:
        raise PairError("Product ablation boundary cost is malformed") from error
    if (
        not baseline_cost.is_finite()
        or not candidate_cost.is_finite()
        or baseline_cost < 0
        or candidate_cost < 0
    ):
        raise PairError("Product ablation boundary cost is malformed")
    baseline_rate = tuple(baseline_meter["cost"].get(name) for name in ("currency", "source", "schedule"))
    candidate_rate = tuple(candidate_meter["cost"].get(name) for name in ("currency", "source", "schedule"))
    if baseline_rate != candidate_rate or any(not isinstance(value, str) or not value for value in baseline_rate):
        raise PairError("Product ablation arms use different or incomplete rate identities")
    meter_plan = plan.get("execution", {}).get("providerBoundaryMeter")
    pricing_plan = meter_plan.get("pricing") if isinstance(meter_plan, dict) else None
    expected_rate = (
        pricing_plan.get("currency"), pricing_plan.get("source"), pricing_plan.get("schedule")
    ) if isinstance(pricing_plan, dict) else None
    if not isinstance(meter_plan, dict) or meter_plan.get("enabled") is not True or expected_rate != baseline_rate:
        raise PairError("Product ablation boundary rate identity differs from its plan")
    try:
        rates = (
            decimal.Decimal(pricing_plan["uncachedInputPerMillion"]),
            decimal.Decimal(pricing_plan["cacheHitPerMillion"]),
            decimal.Decimal(pricing_plan["outputPerMillion"]),
        )
    except (decimal.InvalidOperation, KeyError, TypeError) as error:
        raise PairError("Product ablation plan prices are malformed") from error
    if any(not rate.is_finite() or rate < 0 for rate in rates):
        raise PairError("Product ablation plan prices are malformed")
    for meter, observed_cost in (
        (baseline_meter, baseline_cost),
        (candidate_meter, candidate_cost),
    ):
        counts = tuple(meter.get(name) for name in ("cacheMissTokens", "cacheHitTokens", "outputTokens"))
        if any(type(value) is not int or value < 0 for value in counts):
            raise PairError("Product ablation boundary token buckets are malformed")
        expected_cost = sum(
            (decimal.Decimal(value) * rate for value, rate in zip(counts, rates, strict=True)),
            decimal.Decimal(0),
        ) / decimal.Decimal(1_000_000)
        if observed_cost != expected_cost:
            raise PairError("Product ablation boundary cost does not match its token buckets and plan rates")
    quality_non_regression = (
        isinstance(common["baselineSuccessRate"], (int, float))
        and isinstance(common["candidateSuccessRate"], (int, float))
        and common["candidateSuccessRate"] >= common["baselineSuccessRate"]
        and common["regressions"] == 0
    )
    input_improved = (
        type(baseline_meter.get("promptTokens")) is int
        and type(candidate_meter.get("promptTokens")) is int
        and candidate_meter["promptTokens"] < baseline_meter["promptTokens"]
    )
    cost_improved = candidate_cost < baseline_cost
    tool_non_regression = comparison["candidate"]["toolCalls"] <= comparison["baseline"]["toolCalls"]
    model_call_non_regression = common.get("modelCallsPerSolvedNonRegression") is True
    wall_clock_non_regression = common.get("wallClockMsPerSolvedNonRegression") is True
    passed = (
        quality_non_regression
        and admission.get("tokenEvidence") is True
        and admission.get("cacheEvidence") is True
        and admission.get("costEvidence") is True
        and input_improved
        and cost_improved
        and tool_non_regression
        and model_call_non_regression
        and wall_clock_non_regression
        and comparison["candidate"].get("unknownOperations") == 0
        and comparison["candidate"].get("manualInterventions") == 0
    )
    return with_run_budget_admission({
        **common,
        "experiment": signature,
        "qualityNonRegression": quality_non_regression,
        "inputTokensImproved": input_improved,
        "costImproved": cost_improved,
        "toolCallsNonRegression": tool_non_regression,
        "modelCallsPerSolvedNonRegression": model_call_non_regression,
        "wallClockMsPerSolvedNonRegression": wall_clock_non_regression,
        "providerBoundaryAdmission": admission,
        "baselineBoundaryCost": format(baseline_cost, "f"),
        "candidateBoundaryCost": format(candidate_cost, "f"),
        "passed": passed,
    })


def reasoning_effort_quality(result: dict[str, Any], expected_purpose: str) -> dict[str, Any]:
    """Adjudicate a quality-first reasoning profile without pretending it is a cost reducer."""
    common = pair_quality(result, expected_purpose, "product-ablation")
    signature = experiment_signature(result["plan"])
    if signature["variable"] != "reasoning-effort":
        raise PairError("reasoning-effort quality requires a reasoning-effort experiment")
    comparison = result["comparison"]
    baseline = comparison["baseline"]
    candidate = comparison["candidate"]
    numeric_deltas = {
        name: candidate[name] - baseline[name]
        for name in (
            "inputTokens", "cachedInputTokens", "outputTokens", "reasoningTokens",
            "toolCalls", "meanDurationMs",
        )
        if isinstance(baseline.get(name), (int, float))
        and type(baseline.get(name)) is not bool
        and isinstance(candidate.get(name), (int, float))
        and type(candidate.get(name)) is not bool
    }
    cost_complete = (
        baseline.get("costReportedRuns") == common["runs"]
        and candidate.get("costReportedRuns") == common["runs"]
    )
    cost_delta = None
    if cost_complete:
        try:
            cost_delta = format(
                decimal.Decimal(candidate["cost"]) - decimal.Decimal(baseline["cost"]),
                "f",
            )
        except (decimal.InvalidOperation, KeyError, TypeError) as error:
            raise PairError("reasoning-effort cost evidence is malformed") from error
    return {
        **common,
        "experiment": signature,
        "qualityGate": "strict-success-gain-with-quality-cost-and-time-per-solved-non-regression-v2",
        "candidateMinusBaseline": numeric_deltas,
        "costDelta": cost_delta,
        "costKnown": cost_complete,
    }


def read_batch_quality(result: dict[str, Any], expected_purpose: str) -> dict[str, Any]:
    """Admit read scheduling only when its exact causal mechanism was exercised.

    Provider token and cost changes are nondeterministic side effects because the
    read-batch arm changes only Java Tool scheduling. They must not regress, but
    they are not evidence that parallel scheduling helped. The candidate must
    instead show an actual overlapping Tool interval and positive counterfactual
    serial time saved, while the baseline remains observably serial.
    """
    quality = ablation_quality(result, expected_purpose)
    signature = quality["experiment"]
    if signature["variable"] != "read-batch":
        raise PairError("read-batch quality requires a read-batch experiment")
    comparison = result["comparison"]
    runs = quality["runs"]

    def timing(arm: str) -> dict[str, Any]:
        aggregate = comparison.get(arm)
        value = aggregate.get("contentFreeTiming") if isinstance(aggregate, dict) else None
        if (
            not isinstance(value, dict)
            or value.get("scheme") != "monotonic-agent-milestones-v1"
            or value.get("runs") != runs
            or value.get("clockCompleteRuns") != runs
            or value.get("toolTimingCompleteRuns") != runs
            or type(value.get("maxConcurrentToolsObserved")) is not int
            or value["maxConcurrentToolsObserved"] < 0
            or type(value.get("parallelToolBenefitRuns")) is not int
            or not 0 <= value["parallelToolBenefitRuns"] <= runs
            or type(value.get("parallelToolSavedTotalMs")) is not int
            or value["parallelToolSavedTotalMs"] < 0
        ):
            raise PairError(f"read-batch {arm} lacks complete causal Tool timing")
        return value

    baseline_timing = timing("baseline")
    candidate_timing = timing("candidate")
    baseline_serial = (
        baseline_timing["maxConcurrentToolsObserved"] <= 1
        and baseline_timing["parallelToolBenefitRuns"] == 0
        and baseline_timing["parallelToolSavedTotalMs"] == 0
    )
    minimum_benefit_runs = min(2, runs)
    candidate_parallel = (
        candidate_timing["maxConcurrentToolsObserved"] > 1
        and candidate_timing["parallelToolBenefitRuns"] >= minimum_benefit_runs
        and candidate_timing["parallelToolSavedTotalMs"] > 0
    )
    non_regression = all(quality.get(name) is True for name in (
        "qualityNonRegression",
        "inputTokensPerSolvedNonRegression",
        "totalTokensPerSolvedNonRegression",
        "toolCallsPerSolvedNonRegression",
        "modelCallsPerSolvedNonRegression",
        "wallClockMsPerSolvedNonRegression",
    ))
    baseline_solved = sum(
        item.get("baselineSuccess") is True for item in comparison["pairs"]
        if isinstance(item, dict)
    )
    candidate_solved = sum(
        item.get("candidateSuccess") is True for item in comparison["pairs"]
        if isinstance(item, dict)
    )
    try:
        baseline_cost_per_solved = decimal.Decimal(quality["baselineBoundaryCost"]) / baseline_solved
        candidate_cost_per_solved = decimal.Decimal(quality["candidateBoundaryCost"]) / candidate_solved
    except (decimal.InvalidOperation, KeyError, TypeError, ZeroDivisionError) as error:
        raise PairError("read-batch cost-per-solved evidence is malformed") from error
    cost_non_regression = candidate_cost_per_solved <= baseline_cost_per_solved
    provider_evidence = quality.get("providerBoundaryAdmission")
    exact_provider_evidence = isinstance(provider_evidence, dict) and all(
        provider_evidence.get(name) is True
        for name in ("tokenEvidence", "cacheEvidence", "costEvidence")
    )
    passed = (
        baseline_serial
        and candidate_parallel
        and non_regression
        and cost_non_regression
        and exact_provider_evidence
        and comparison["candidate"].get("unknownOperations") == 0
        and comparison["candidate"].get("manualInterventions") == 0
    )
    return with_run_budget_admission({
        **quality,
        "qualityGate": "causal-parallel-tool-saving-with-quality-cost-and-time-non-regression-v1",
        "baselineSerialObserved": baseline_serial,
        "candidateParallelEffectObserved": candidate_parallel,
        "baselineMaxConcurrentTools": baseline_timing["maxConcurrentToolsObserved"],
        "candidateMaxConcurrentTools": candidate_timing["maxConcurrentToolsObserved"],
        "minimumParallelToolBenefitRuns": minimum_benefit_runs,
        "candidateParallelToolBenefitRuns": candidate_timing["parallelToolBenefitRuns"],
        "candidateParallelToolSavedTotalMs": candidate_timing["parallelToolSavedTotalMs"],
        "costPerSolvedNonRegression": cost_non_regression,
        "baselineBoundaryCostPerSolved": format(baseline_cost_per_solved, "f"),
        "candidateBoundaryCostPerSolved": format(candidate_cost_per_solved, "f"),
        "strictTokenOrCostReductionRequired": False,
        "passed": passed,
    })


def product_ablation_quality(result: dict[str, Any], expected_purpose: str) -> dict[str, Any]:
    plan = result.get("plan") if isinstance(result, dict) else None
    signature = experiment_signature(plan)
    if signature["variable"] == "reasoning-effort":
        return reasoning_effort_quality(result, expected_purpose)
    if signature["variable"] == "read-batch":
        return read_batch_quality(result, expected_purpose)
    return ablation_quality(result, expected_purpose)


def check_held_out_independence(development, held_out, quality):
    def identities(report):
        rows = report["comparison"]["pairs"]
        tasks = {row["taskId"] for row in rows}
        ids: set[str] = set()
        complete = True
        for row in rows:
            for arm in ("baseline", "candidate"):
                observed = {identity for identity in (row.get(arm + "TrialSha256"), row.get(arm + "TrajectorySha256"))
                            if isinstance(identity, str) and re.fullmatch("[0-9a-f]{64}", identity)}
                if not observed or ids.intersection(observed):
                    complete = False
                ids.update(observed)
        return tasks, ids, complete

    dev_tasks, dev_ids, dev_complete = identities(development)
    held_tasks, held_ids, held_complete = identities(held_out)
    if dev_tasks & held_tasks or dev_ids & held_ids:
        status = "OVERLAP"
    elif not dev_complete or not held_complete:
        status = "UNVERIFIED"
    else:
        status = "DISJOINT"
    quality["independence"] = status
    if status != "DISJOINT":
        quality["observedQualityPassed"] = False
        quality["passed"] = False


def adjudicate_ablation(arguments: argparse.Namespace) -> int:
    development = load_json(Path(arguments.development).resolve())
    held_out = load_json(Path(arguments.held_out).resolve())
    development_plan = development.get("plan") if isinstance(development, dict) else None
    held_out_plan = held_out.get("plan") if isinstance(held_out, dict) else None
    development_profile = development_plan.get("modelProfile") if isinstance(development_plan, dict) else None
    held_out_profile = held_out_plan.get("modelProfile") if isinstance(held_out_plan, dict) else None
    if development_profile != held_out_profile:
        raise PairError("development and held-out model profiles differ")
    if frozen_candidate_signature(development_plan) != frozen_candidate_signature(held_out_plan):
        raise PairError("development and held-out frozen candidates differ")
    if experiment_signature(development_plan) != experiment_signature(held_out_plan):
        raise PairError("development and held-out experiment arms differ")
    development_quality = product_ablation_quality(development, "development")
    held_out_quality = product_ablation_quality(held_out, "held-out")
    check_held_out_independence(development, held_out, held_out_quality)
    admitted = (
        development_quality["runs"] >= arguments.minimum_development_tasks
        and held_out_quality["runs"] >= arguments.minimum_held_out_tasks
        and development_quality["passed"]
        and held_out_quality["passed"]
    )
    experiment_variable = development_quality["experiment"]["variable"]
    rule = (
        "same-model Product candidate causally overlaps eligible read-only Tool execution and saves "
        "counterfactual serial Tool time with no verified task, per-solved token, cost, Tool-call, "
        "model-call, wall-clock, UNKNOWN or manual-intervention regression"
        if experiment_variable == "read-batch"
        else "same-model Product candidate strictly improves verified success with no task regression "
        "and no per-solved token, tool-call, model-call or wall-clock regression; per-solved cost must "
        "not regress when both arms report it, and UNKNOWN operations and manual interventions remain zero"
        if experiment_variable == "reasoning-effort"
        else "same-model Product candidate lowers Provider-boundary prompt tokens and cost with "
        "no verified task, tool-call, UNKNOWN or manual-intervention regression"
    )
    verdict = {
        "schemaVersion": 1,
        "kind": "compileflow.product-ablation-admission",
        "generatedAt": utc_now(),
        "admitted": admitted,
        "rule": rule,
        "modelProfile": development_profile,
        "experiment": development_quality["experiment"],
        "minimumTasks": {
            "development": arguments.minimum_development_tasks,
            "heldOut": arguments.minimum_held_out_tasks,
        },
        "development": development_quality,
        "heldOut": held_out_quality,
    }
    output = report_output_path(arguments.output, "admission output")
    write_report_output(output, canonical(verdict) + b"\n")
    print(json.dumps(verdict, ensure_ascii=False, indent=2))
    return 0 if admitted else 1


def adjudicate(arguments: argparse.Namespace) -> int:
    development = load_json(Path(arguments.development).resolve())
    held_out = load_json(Path(arguments.held_out).resolve())
    development_plan = development.get("plan") if isinstance(development, dict) else None
    held_out_plan = held_out.get("plan") if isinstance(held_out, dict) else None
    development_profile = development_plan.get("modelProfile") if isinstance(development_plan, dict) else None
    held_out_profile = held_out_plan.get("modelProfile") if isinstance(held_out_plan, dict) else None
    if development_profile != held_out_profile:
        raise PairError("development and held-out model profiles differ")
    if frozen_candidate_signature(development_plan) != frozen_candidate_signature(held_out_plan):
        raise PairError("development and held-out frozen candidates differ")
    development_quality = pair_quality(development, "development")
    held_out_quality = pair_quality(held_out, "held-out")
    check_held_out_independence(development, held_out, held_out_quality)
    admitted = (
        development_quality["runs"] >= arguments.minimum_development_tasks
        and held_out_quality["runs"] >= arguments.minimum_held_out_tasks
        and development_quality["passed"]
        and held_out_quality["passed"]
    )
    verdict = {
        "schemaVersion": 1,
        "kind": "compileflow.harness-default-admission",
        "generatedAt": utc_now(),
        "admitted": admitted,
        "rule": (
            "same-model candidate strictly improves verified success with no task regression and no "
            "per-solved input-token, total-token or tool-call regression on development and held-out"
        ),
        "modelProfile": development_profile,
        "minimumTasks": {
            "development": arguments.minimum_development_tasks,
            "heldOut": arguments.minimum_held_out_tasks,
        },
        "development": development_quality,
        "heldOut": held_out_quality,
    }
    output = report_output_path(arguments.output, "admission output")
    write_report_output(output, canonical(verdict) + b"\n")
    print(json.dumps(verdict, ensure_ascii=False, indent=2))
    return 0 if admitted else 1


def add_pair_arguments(parser: argparse.ArgumentParser, output: bool) -> None:
    parser.add_argument("--manifest", required=True)
    parser.add_argument("--purpose", choices=PURPOSES, required=True)
    parser.add_argument("--task", action="append", default=[])
    if output:
        parser.add_argument("--output", required=True)
        add_credential_argument(parser)
        parser.add_argument(
            "--held-out-attestation",
            help=(
                "external closed-schema attestation binding an independently sourced, unseen and "
                "sealed private held-out corpus; required for held-out execution"
            ),
        )
    parser.add_argument("--model", choices=MODELS, default="deepseek-flash")
    parser.add_argument("--reasoning-effort", choices=("high", "max"), default="high")
    parser.add_argument("--max-output-tokens", type=int, default=DEFAULT_MAX_OUTPUT_TOKENS)
    parser.add_argument("--provider-fingerprint", required=True)
    parser.add_argument("--seed", type=int, default=0)
    parser.add_argument("--execution-profile", default="harnessbench-workspace-auto-approve")
    parser.add_argument("--network-policy", default="provider-host-only")
    parser.add_argument("--toolchain-fingerprint", required=True)
    parser.add_argument("--baseline-revision", required=True)
    parser.add_argument("--candidate-revision", required=True)
    parser.add_argument("--baseline-adapter-argv")
    parser.add_argument("--candidate-adapter-argv")
    add_experiment_arguments(parser)


def add_polybench_arguments(
    parser: argparse.ArgumentParser, output: bool, paired: bool = True,
) -> None:
    parser.add_argument("--materialized", required=True)
    parser.add_argument("--task", action="append", default=[])
    if output:
        parser.add_argument("--runtime", required=True)
        parser.add_argument("--output", required=True)
        add_credential_argument(parser)
        parser.add_argument(
            "--offline-evidence",
            required=True,
            action="append",
            type=Path,
            help="raw offline-envelope.json evidence; repeat once per selected task",
        )
        parser.add_argument("--skip-product-build", action="store_true")
        parser.add_argument("--pull", action="store_true")
        parser.add_argument(
            "--hydrated-maven-cache",
            action="append",
            default=[],
            metavar="TASK=PATH",
            help="frozen hydration artifact directory; repeat once per bound task",
        )
        parser.add_argument("--wall-clock-seconds", type=int, default=1800)
        parser.add_argument("--test-timeout-seconds", type=int, default=1800)
        parser.add_argument("--engine-timeout", type=int, default=300)
    parser.add_argument("--model", choices=MODELS, default="deepseek-flash")
    parser.add_argument("--reasoning-effort", choices=("high", "max"), default="high")
    parser.add_argument("--max-output-tokens", type=int, default=DEFAULT_MAX_OUTPUT_TOKENS)
    parser.add_argument("--provider-fingerprint", required=True)
    parser.add_argument("--seed", type=int, default=0)
    parser.add_argument("--execution-profile", default="polybench-unattended")
    parser.add_argument("--cpus", default="4", help="same OCI CPU limit for both arms")
    parser.add_argument("--memory", default="12g", help="same OCI memory limit for both arms")
    parser.add_argument("--pids", type=int, default=2048, help="same OCI process limit for both arms")
    parser.add_argument("--network-policy", default="none", choices=("none",))
    parser.add_argument("--toolchain-fingerprint", required=True)
    parser.add_argument(
        "--baseline-revision",
        required=paired,
        default=None if paired else "not-executed-single-product-screen",
    )
    parser.add_argument("--candidate-revision", required=True)
    parser.add_argument("--baseline-adapter-argv")
    parser.add_argument("--candidate-adapter-argv")
    if paired:
        add_experiment_arguments(parser)
    else:
        parser.set_defaults(
            pair_kind="minimal-product",
            experiment_id=None,
            experiment_variable=None,
            baseline_arm=None,
            candidate_arm=None,
        )
        add_provider_meter_arguments(parser)


def add_credential_argument(parser: argparse.ArgumentParser) -> None:
    parser.add_argument(
        "--credential-file",
        help=(
            "absolute owner-private regular file containing one DeepSeek API key line; "
            "mutually exclusive with DEEPSEEK_API_KEY"
        ),
    )
    parser.add_argument(
        "--credential-stdin",
        action="store_true",
        help=(
            "read one bounded DeepSeek API key line from a non-interactive pipe after offline admission; "
            "mutually exclusive with DEEPSEEK_API_KEY and --credential-file"
        ),
    )


def add_experiment_arguments(parser: argparse.ArgumentParser) -> None:
    parser.add_argument(
        "--pair-kind",
        choices=("minimal-product", "product-ablation"),
        default="minimal-product",
    )
    parser.add_argument("--experiment-id")
    parser.add_argument(
        "--experiment-variable",
        choices=(
            "context-projection", "request-shape", "read-batch", "verification-guidance", "reasoning-effort",
        ),
    )
    parser.add_argument("--baseline-arm")
    parser.add_argument("--candidate-arm")
    add_provider_meter_arguments(parser)


def add_provider_meter_arguments(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--provider-meter", action="store_true")
    parser.add_argument("--provider-upstream-base-url")
    parser.add_argument("--provider-max-requests-per-arm", type=int)
    parser.add_argument("--provider-max-requests-total", type=int)
    parser.add_argument("--provider-price-uncached-input-per-million")
    parser.add_argument("--provider-price-cache-hit-per-million")
    parser.add_argument("--provider-price-output-per-million")
    parser.add_argument("--provider-price-currency")
    parser.add_argument("--provider-price-source")
    parser.add_argument("--provider-price-schedule")


def add_candidate_first_fail_fast_argument(parser: argparse.ArgumentParser) -> None:
    parser.add_argument(
        "--candidate-first-fail-fast",
        action="store_true",
        help=(
            "for one-task product ablations whose seeded order starts with candidate, retain a strict "
            "candidate failure and stop before spending Provider tokens on baseline"
        ),
    )


def parse_arguments() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    plan = commands.add_parser("plan", help="validate and print a secret-free paired trial plan")
    add_pair_arguments(plan, output=False)
    run = commands.add_parser("run", help="execute baseline and Product arms and compare them")
    add_pair_arguments(run, output=True)
    run.add_argument("--skip-product-build", action="store_true")
    run.add_argument(
        "--development-evidence",
        help=(
            "for held-out execution, one development pair-result.json that passes the frozen "
            "same-model Harness quality gate before any credential is read"
        ),
    )
    run.add_argument("--minimum-development-tasks", type=int, default=5)
    add_candidate_first_fail_fast_argument(run)
    polybench_plan_parser = commands.add_parser(
        "plan-polybench",
        help="validate and print a secret-free same-OCI PolyBench paired plan",
    )
    add_polybench_arguments(polybench_plan_parser, output=False)
    polybench_run_parser = commands.add_parser(
        "run-polybench",
        help="execute both arms through the same PolyBench OCI and fresh verifier envelope",
    )
    add_polybench_arguments(polybench_run_parser, output=True)
    add_candidate_first_fail_fast_argument(polybench_run_parser)
    polybench_screen_parser = commands.add_parser(
        "screen-polybench",
        help="execute one development-only Product diagnostic without paired evidence",
    )
    add_polybench_arguments(polybench_screen_parser, output=True, paired=False)
    admission = commands.add_parser("adjudicate", help="gate one development and held-out result")
    admission.add_argument("--development", required=True)
    admission.add_argument("--held-out", required=True)
    admission.add_argument("--output", required=True)
    admission.add_argument("--minimum-development-tasks", type=int, default=5)
    admission.add_argument("--minimum-held-out-tasks", type=int, default=5)
    ablation_admission = commands.add_parser(
        "adjudicate-ablation",
        help="gate one same-Product single-variable development and held-out ablation",
    )
    ablation_admission.add_argument("--development", required=True)
    ablation_admission.add_argument("--held-out", required=True)
    ablation_admission.add_argument("--output", required=True)
    ablation_admission.add_argument("--minimum-development-tasks", type=int, default=5)
    ablation_admission.add_argument("--minimum-held-out-tasks", type=int, default=5)
    temporal_ledger = commands.add_parser(
        "audit-temporal-held-out",
        help="aggregate retained public-temporal dogfood without treating it as private promotion evidence",
    )
    temporal_ledger.add_argument("--evidence", action="append", required=True)
    seal_held_out = commands.add_parser(
        "seal-held-out",
        help="offline-seal an independently owned private held-out manifest before execution",
    )
    seal_held_out.add_argument("--manifest", required=True)
    seal_held_out.add_argument("--task", action="append", default=[])
    seal_held_out.add_argument("--issuer", required=True)
    seal_held_out.add_argument("--output", required=True)
    seal_held_out.add_argument("--confirm-independent-source", action="store_true", required=True)
    seal_held_out.add_argument("--confirm-private-source", action="store_true", required=True)
    seal_held_out.add_argument("--confirm-candidate-unseen-before-freeze", action="store_true", required=True)
    seal_held_out.add_argument("--confirm-verifier-sealed-before-execution", action="store_true", required=True)
    reasoning_aggregate = commands.add_parser(
        "aggregate-reasoning-polybench",
        help=(
            "recompute one development or held-out reasoning result from disjoint raw paid "
            "PolyBench pair directories"
        ),
    )
    reasoning_aggregate.add_argument("--pair-result", action="append", required=True)
    reasoning_aggregate.add_argument("--purpose", choices=PURPOSES, required=True)
    reasoning_aggregate.add_argument("--output", required=True)
    reasoning_recover = commands.add_parser(
        "recover-reasoning-polybench",
        help="finalize complete accepted tasks from a rejected or interrupted paid reasoning shard",
    )
    reasoning_recover.add_argument("--run-directory", required=True)
    reasoning_recover.add_argument("--task", action="append", required=True)
    reasoning_recover.add_argument("--purpose", choices=PURPOSES, required=True)
    reasoning_recover.add_argument("--output", required=True)
    return parser.parse_args()


def main() -> int:
    require_supported_python()
    arguments = parse_arguments()
    if hasattr(arguments, "max_output_tokens") and not 1 <= arguments.max_output_tokens <= 384_000:
        raise PairError("--max-output-tokens must be in [1, 384000]")
    if arguments.command == "plan":
        value = pair_plan(arguments)
        value.pop("_adapterArgv", None)
        print(json.dumps(value, ensure_ascii=False, indent=2))
        return 0
    if arguments.command == "run":
        return run_pair(arguments)
    if arguments.command == "plan-polybench":
        value = polybench_plan(arguments)
        value.pop("_adapterArgv", None)
        print(json.dumps(value, ensure_ascii=False, indent=2))
        return 0
    if arguments.command == "run-polybench":
        if (arguments.wall_clock_seconds < 1
                or arguments.test_timeout_seconds < 1
                or arguments.engine_timeout < 1):
            raise PairError("PolyBench time budgets must be positive")
        return run_polybench_pair(arguments)
    if arguments.command == "screen-polybench":
        if (arguments.wall_clock_seconds < 1
                or arguments.test_timeout_seconds < 1
                or arguments.engine_timeout < 1):
            raise PairError("PolyBench time budgets must be positive")
        return run_polybench_screen(arguments)
    if arguments.command == "adjudicate":
        if arguments.minimum_development_tasks < 1 or arguments.minimum_held_out_tasks < 1:
            raise PairError("minimum task counts must be positive")
        return adjudicate(arguments)
    if arguments.command == "adjudicate-ablation":
        if arguments.minimum_development_tasks < 1 or arguments.minimum_held_out_tasks < 1:
            raise PairError("minimum task counts must be positive")
        return adjudicate_ablation(arguments)
    if arguments.command == "audit-temporal-held-out":
        ledger = temporal_held_out_ledger([
            Path(value).resolve() for value in arguments.evidence
        ])
        print(json.dumps(ledger, ensure_ascii=False, indent=2))
        return 0
    if arguments.command == "seal-held-out":
        return seal_private_held_out(arguments)
    if arguments.command == "aggregate-reasoning-polybench":
        return aggregate_reasoning_polybench(arguments)
    if arguments.command == "recover-reasoning-polybench":
        return recover_reasoning_polybench(arguments)
    raise PairError(f"unsupported command: {arguments.command}")


if __name__ == "__main__":
    try:
        sys.exit(main())
    except PairError as error:
        print(f"DeepSeek pair error: {error}", file=sys.stderr)
        sys.exit(2)
