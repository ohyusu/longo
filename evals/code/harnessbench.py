#!/usr/bin/env python3
"""Reproducible, model-neutral HarnessBench runner for Longo Code."""

from __future__ import annotations

import argparse
import io
import datetime as dt
import decimal
import fnmatch
import hashlib
import json
import math
import os
import platform
import re
import shutil
import subprocess
import sys
import threading
import time
import uuid
from pathlib import Path, PurePosixPath
from typing import Any

from efficiency_metrics import (
    DECIMAL_DERIVATION_PRECISION, decimal_difference, decimal_sum, efficiency_metrics,
)
from process_lifecycle import (
    ProcessLifecycleError, await_process_completion, require_process_groups, start_process_readers,
)


MANIFEST_LIMIT = 1024 * 1024
TRAJECTORY_LIMIT = 4 * 1024 * 1024
TRAJECTORY_LINE_LIMIT = 256 * 1024
TRAJECTORY_EVENT_LIMIT = 10_000
KNOWN_TRAJECTORY_TYPES = {
    "run.started",
    "run.limits",
    "model.request",
    "model.response",
    "tool.started",
    "tool.finished",
    "usage",
    "manual.intervention",
    "operation.unknown",
    "run.completed",
    "run.failed",
}
UNSIGNED_DECIMAL = re.compile(r"(?:0|[1-9][0-9]*)(?:\.[0-9]+)?")
COMPARISON_TRACKS = ("same-model", "recommended-config")
CONFIGURATION_PAIRING_FIELDS = ("modelId", "providerFingerprint")
EXPERIMENT_VARIABLES = {
    "edit-dialect",
    "read-representation",
    "search-representation",
    "tool-disclosure",
    "context-projection",
    "compaction",
    "request-shape",
    "read-batch",
    "verification-guidance",
    "finalization",
    "completion",
    "reasoning-effort",
}


class BenchError(RuntimeError):
    pass


def utc_now() -> str:
    return dt.datetime.now(dt.timezone.utc).isoformat().replace("+00:00", "Z")


def canonical_json(value: Any) -> bytes:
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")


def sha256_bytes(value: bytes) -> str:
    return hashlib.sha256(value).hexdigest()


def unique_object(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise BenchError(f"duplicate JSON key: {key}")
        result[key] = value
    return result


def load_json(path: Path, limit: int = MANIFEST_LIMIT) -> Any:
    data = path.read_bytes()
    if len(data) > limit:
        raise BenchError(f"JSON file exceeds {limit} bytes: {path}")
    try:
        return json.loads(data, object_pairs_hook=unique_object)
    except (json.JSONDecodeError, UnicodeDecodeError) as error:
        raise BenchError(f"invalid strict JSON in {path}: {error}") from error


def require_keys(value: dict[str, Any], required: set[str], allowed: set[str], where: str) -> None:
    missing = sorted(required - value.keys())
    unknown = sorted(value.keys() - allowed)
    if missing:
        raise BenchError(f"{where} is missing keys: {', '.join(missing)}")
    if unknown:
        raise BenchError(f"{where} has unknown keys: {', '.join(unknown)}")


def safe_relative(value: str, where: str) -> PurePosixPath:
    if not isinstance(value, str) or not value or "\\" in value:
        raise BenchError(f"{where} must be a non-empty POSIX relative path")
    path = PurePosixPath(value)
    if path.is_absolute() or any(part in ("", ".", "..") for part in path.parts):
        raise BenchError(f"{where} must not escape its root: {value}")
    return path


def safe_glob(value: str, where: str) -> None:
    if not isinstance(value, str) or not value or "\\" in value or value.startswith("/"):
        raise BenchError(f"{where} must be a non-empty POSIX relative glob")
    if any(part == ".." for part in PurePosixPath(value).parts):
        raise BenchError(f"{where} must not escape its root: {value}")


def resolve_inside(root: Path, relative: str, where: str) -> Path:
    rel = safe_relative(relative, where)
    candidate = (root / Path(*rel.parts)).resolve()
    try:
        candidate.relative_to(root.resolve())
    except ValueError as error:
        raise BenchError(f"{where} escapes its root: {relative}") from error
    return candidate


def tree_snapshot(root: Path) -> tuple[str, dict[str, str], int]:
    if not root.is_dir():
        raise BenchError(f"fixture/workspace is not a directory: {root}")
    digest = hashlib.sha256()
    files: dict[str, str] = {}
    total_bytes = 0
    for path in sorted(root.rglob("*"), key=lambda item: item.relative_to(root).as_posix()):
        relative = path.relative_to(root).as_posix()
        if path.is_symlink():
            kind = b"L"
            data = os.readlink(path).encode("utf-8")
        elif path.is_file():
            kind = b"F"
            data = path.read_bytes()
        elif path.is_dir():
            continue
        else:
            raise BenchError(f"unsupported filesystem entry in snapshot: {relative}")
        relative_bytes = relative.encode("utf-8")
        digest.update(kind)
        digest.update(len(relative_bytes).to_bytes(4, "big"))
        digest.update(relative_bytes)
        digest.update(len(data).to_bytes(8, "big"))
        digest.update(data)
        files[relative] = sha256_bytes(kind + b"\0" + data)
        total_bytes += len(data)
    return digest.hexdigest(), files, total_bytes


def load_manifest(path: Path, *, file_reader=None, snapshot_reader=None) -> tuple[dict[str, Any], Path]:
    if file_reader is None:
        manifest = load_json(path)
    else:
        from input_guard import decode
        manifest = decode(file_reader(path))
    if not isinstance(manifest, dict):
        raise BenchError("manifest must be a JSON object")
    require_keys(
        manifest,
        {"schemaVersion", "corpusId", "purpose", "tasks"},
        {"schemaVersion", "corpusId", "purpose", "tasks"},
        "manifest",
    )
    if manifest["schemaVersion"] != 1:
        raise BenchError("only HarnessBench manifest schemaVersion 1 is supported")
    if not isinstance(manifest["corpusId"], str) or not manifest["corpusId"]:
        raise BenchError("manifest.corpusId must be non-empty")
    if manifest["purpose"] not in {"infrastructure-self-test", "development", "held-out"}:
        raise BenchError("manifest.purpose must be infrastructure-self-test, development or held-out")
    if not isinstance(manifest["tasks"], list) or not manifest["tasks"]:
        raise BenchError("manifest.tasks must be a non-empty array")

    root = path.parent.resolve()
    identifiers: set[str] = set()
    for index, task in enumerate(manifest["tasks"]):
        where = f"manifest.tasks[{index}]"
        if not isinstance(task, dict):
            raise BenchError(f"{where} must be an object")
        require_keys(
            task,
            {
                "id", "taskType", "language", "buildSystem", "repository", "promptFile",
                "budgets", "verification", "contamination",
            },
            {
                "id", "taskType", "language", "buildSystem", "repository", "promptFile",
                "budgets", "verification", "contamination", "tags",
            },
            where,
        )
        task_id = task["id"]
        if not isinstance(task_id, str) or not task_id or task_id in identifiers:
            raise BenchError(f"{where}.id must be non-empty and unique")
        identifiers.add(task_id)
        for field in ("taskType", "language", "buildSystem"):
            if not isinstance(task[field], str) or not task[field]:
                raise BenchError(f"{where}.{field} must be a non-empty string")
        if "tags" in task and (
            not isinstance(task["tags"], list)
            or any(not isinstance(tag, str) or not tag for tag in task["tags"])
            or len(set(task["tags"])) != len(task["tags"])
        ):
            raise BenchError(f"{where}.tags must contain unique non-empty strings")
        repository = task["repository"]
        if not isinstance(repository, dict):
            raise BenchError(f"{where}.repository must be an object")
        require_keys(
            repository,
            {"fixture", "revision", "treeSha256"},
            {"fixture", "revision", "treeSha256", "upstream"},
            f"{where}.repository",
        )
        fixture = resolve_inside(root, repository["fixture"], f"{where}.repository.fixture")
        if not fixture.is_dir():
            raise BenchError(f"fixture does not exist: {fixture}")
        if not isinstance(repository["revision"], str) or not repository["revision"]:
            raise BenchError(f"{where}.repository.revision must be non-empty")
        tree_digest = repository["treeSha256"]
        if not isinstance(tree_digest, str) or len(tree_digest) != 64 or any(
            char not in "0123456789abcdef" for char in tree_digest
        ):
            raise BenchError(f"{where}.repository.treeSha256 must be lowercase SHA-256")
        if "upstream" in repository and (
            not isinstance(repository["upstream"], str) or not repository["upstream"]
        ):
            raise BenchError(f"{where}.repository.upstream must be a non-empty string")
        actual_digest, _, _ = (snapshot_reader or tree_snapshot)(fixture)
        if actual_digest != repository["treeSha256"]:
            raise BenchError(
                f"fixture digest mismatch for {task_id}: expected {repository['treeSha256']}, got {actual_digest}"
            )
        prompt = resolve_inside(root, task["promptFile"], f"{where}.promptFile")
        if not prompt.is_file() or prompt.stat().st_size > 256 * 1024:
            raise BenchError(f"prompt is missing or exceeds 256 KiB: {prompt}")
        try:
            if not (prompt.read_text(encoding="utf-8") if file_reader is None else file_reader(prompt).decode("utf-8")).strip():
                raise BenchError(f"prompt is empty: {prompt}")
        except UnicodeDecodeError as error:
            raise BenchError(f"prompt is not strict UTF-8: {prompt}") from error
        budgets = task["budgets"]
        if not isinstance(budgets, dict):
            raise BenchError(f"{where}.budgets must be an object")
        require_keys(
            budgets,
            {"wallClockSeconds", "maxCapturedOutputBytes", "maxTrajectoryBytes"},
            {"wallClockSeconds", "maxCapturedOutputBytes", "maxTrajectoryBytes"},
            f"{where}.budgets",
        )
        if type(budgets["wallClockSeconds"]) is not int or not 1 <= budgets["wallClockSeconds"] <= 86_400:
            raise BenchError(f"{where}.budgets.wallClockSeconds is outside 1..86400")
        if type(budgets["maxCapturedOutputBytes"]) is not int or not (
            1024 <= budgets["maxCapturedOutputBytes"] <= 16 * 1024 * 1024
        ):
            raise BenchError(f"{where}.budgets.maxCapturedOutputBytes is outside 1 KiB..16 MiB")
        if type(budgets["maxTrajectoryBytes"]) is not int or not (
            1024 <= budgets["maxTrajectoryBytes"] <= TRAJECTORY_LIMIT
        ):
            raise BenchError(f"{where}.budgets.maxTrajectoryBytes is outside 1 KiB..4 MiB")
        validate_verification(task["verification"], where)
        contamination = task["contamination"]
        if not isinstance(contamination, dict):
            raise BenchError(f"{where}.contamination must be an object")
        require_keys(
            contamination,
            {"origin", "trainingRisk", "benchmarkEligible"},
            {"origin", "trainingRisk", "benchmarkEligible", "notes"},
            f"{where}.contamination",
        )
        if contamination["origin"] not in {"synthetic", "upstream", "derived"}:
            raise BenchError(f"{where}.contamination.origin is invalid")
        if not isinstance(contamination["trainingRisk"], str) or not contamination["trainingRisk"]:
            raise BenchError(f"{where}.contamination.trainingRisk must be non-empty")
        if type(contamination["benchmarkEligible"]) is not bool:
            raise BenchError(f"{where}.contamination.benchmarkEligible must be boolean")
        if "notes" in contamination and (
            not isinstance(contamination["notes"], str) or not contamination["notes"]
        ):
            raise BenchError(f"{where}.contamination.notes must be non-empty")
    return manifest, root


def validate_verification(verification: Any, where: str) -> None:
    if not isinstance(verification, dict):
        raise BenchError(f"{where}.verification must be an object")
    require_keys(
        verification,
        {"commands", "requiredChangedPaths", "allowedChangedGlobs", "forbiddenChangedGlobs"},
        {"commands", "requiredChangedPaths", "allowedChangedGlobs", "forbiddenChangedGlobs"},
        f"{where}.verification",
    )
    if not isinstance(verification["commands"], list) or not verification["commands"]:
        raise BenchError(f"{where}.verification.commands must be non-empty")
    for command_index, command in enumerate(verification["commands"]):
        command_where = f"{where}.verification.commands[{command_index}]"
        if not isinstance(command, dict):
            raise BenchError(f"{command_where} must be an object")
        require_keys(command, {"argv", "timeoutSeconds"}, {"argv", "timeoutSeconds", "cwd"}, command_where)
        argv = command["argv"]
        if not isinstance(argv, list) or not argv or any(not isinstance(arg, str) or not arg for arg in argv):
            raise BenchError(f"{command_where}.argv must be a non-empty string array")
        if type(command["timeoutSeconds"]) is not int or not 1 <= command["timeoutSeconds"] <= 3600:
            raise BenchError(f"{command_where}.timeoutSeconds is outside 1..3600")
        if "cwd" in command:
            safe_relative(command["cwd"], f"{command_where}.cwd")
    for field in ("requiredChangedPaths", "allowedChangedGlobs", "forbiddenChangedGlobs"):
        values = verification[field]
        if not isinstance(values, list) or any(not isinstance(value, str) or not value for value in values):
            raise BenchError(f"{where}.verification.{field} must be a string array")
    for value in verification["requiredChangedPaths"]:
        safe_relative(value, f"{where}.verification.requiredChangedPaths")
    for field in ("allowedChangedGlobs", "forbiddenChangedGlobs"):
        for value in verification[field]:
            safe_glob(value, f"{where}.verification.{field}")


def find_task(manifest: dict[str, Any], task_id: str) -> dict[str, Any]:
    for task in manifest["tasks"]:
        if task["id"] == task_id:
            return task
    raise BenchError(f"unknown task id: {task_id}")


class BoundedCapture:
    def __init__(self, limit: int) -> None:
        self.limit = limit
        self.head_limit = limit // 2
        self.tail_limit = limit - self.head_limit
        self.head = bytearray()
        self.tail = bytearray()
        self.total = 0
        self.digest = hashlib.sha256()

    def add(self, chunk: bytes) -> None:
        self.total += len(chunk)
        self.digest.update(chunk)
        remaining = self.head_limit - len(self.head)
        if remaining > 0:
            self.head.extend(chunk[:remaining])
            chunk = chunk[remaining:]
        if chunk:
            self.tail.extend(chunk)
            if len(self.tail) > self.tail_limit:
                del self.tail[:len(self.tail) - self.tail_limit]

    def write(self, path: Path) -> dict[str, Any]:
        truncated = self.total > self.limit
        with path.open("wb") as output:
            output.write(self.head)
            if truncated:
                omitted = self.total - len(self.head) - len(self.tail)
                output.write(f"\n... HARNESSBENCH OMITTED {omitted} BYTES ...\n".encode("ascii"))
            output.write(self.tail)
        return {
            "artifact": path.name,
            "totalBytes": self.total,
            "sha256": self.digest.hexdigest(),
            "truncated": truncated,
        }


def run_process(
    argv: list[str], cwd: Path, environment: dict[str, str], timeout_seconds: int,
    capture_limit: int, output_dir: Path, label: str,
) -> dict[str, Any]:
    stdout_capture = BoundedCapture(capture_limit)
    stderr_capture = BoundedCapture(capture_limit)
    try:
        require_process_groups()
    except ProcessLifecycleError as error:
        raise BenchError(str(error)) from error
    started = time.monotonic()
    try:
        process = subprocess.Popen(
            argv,
            cwd=cwd,
            env=environment,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            start_new_session=True,
        )
    except OSError as error:
        return {
            "argv": argv,
            "cwd": str(cwd),
            "exitCode": None,
            "timedOut": False,
            "startError": f"{type(error).__name__}: {error}",
            "durationMs": (time.monotonic() - started) * 1000,
        }

    drain_errors: list[OSError] = []

    def drain(stream: Any, capture: BoundedCapture) -> None:
        try:
            while True:
                chunk = stream.read(16 * 1024)
                if not chunk:
                    return
                capture.add(chunk)
        except OSError as error:
            drain_errors.append(error)
        finally:
            stream.close()

    stdout_thread = threading.Thread(target=drain, args=(process.stdout, stdout_capture), daemon=True)
    stderr_thread = threading.Thread(target=drain, args=(process.stderr, stderr_capture), daemon=True)
    start_process_readers(process, (stdout_thread, stderr_thread))
    try:
        exit_code, timed_out = await_process_completion(
            process, (stdout_thread, stderr_thread), timeout_seconds,
        )
    except ProcessLifecycleError as error:
        raise BenchError(str(error)) from error
    if drain_errors:
        raise BenchError("evaluation output capture failed") from drain_errors[0]
    return {
        "argv": argv,
        "cwd": str(cwd),
        "exitCode": exit_code,
        "timedOut": timed_out,
        "startError": None,
        "durationMs": (time.monotonic() - started) * 1000,
        "stdout": stdout_capture.write(output_dir / f"{label}.stdout.log"),
        "stderr": stderr_capture.write(output_dir / f"{label}.stderr.log"),
    }


def minimal_environment(output_dir: Path, allowed_names: list[str]) -> dict[str, str]:
    environment: dict[str, str] = {}
    for name in ("PATH", "JAVA_HOME", "LANG", "LC_ALL", "SYSTEMROOT", "WINDIR", "COMSPEC", "PATHEXT"):
        if name in os.environ:
            environment[name] = os.environ[name]
    for name in allowed_names:
        if name not in os.environ:
            raise BenchError(f"allowed environment variable is not set: {name}")
        environment[name] = os.environ[name]
    home = output_dir / "home"
    temporary = output_dir / "tmp"
    home.mkdir()
    temporary.mkdir()
    environment["HOME"] = str(home)
    environment["TMPDIR"] = str(temporary)
    environment["PYTHONDONTWRITEBYTECODE"] = "1"
    return environment


def expand_argv(argv: list[str], values: dict[str, str]) -> list[str]:
    expanded: list[str] = []
    values = dict(values, python=str(Path(sys.executable).resolve()))
    for argument in argv:
        try:
            value = argument.format_map(values)
        except KeyError as error:
            raise BenchError(f"unknown adapter/verification argv placeholder: {error.args[0]}") from error
        if not value:
            raise BenchError("expanded argv contains an empty argument")
        expanded.append(value)
    return expanded



def validate_run_limits(value: Any) -> dict[str, str]:
    """Validate exact invocation facts, without inferring enforcement or accounting parity."""
    bounds = {
        "maxProviderTurns": (1, 4096), "maxToolCalls": (0, 65536),
        "maxInputTokens": (0, 2**63 - 1), "maxOutputTokens": (0, 2**63 - 1),
        "maxOutputCharacters": (1, 67108864), "maxInputMessages": (1, 65536),
        "maxInputCharacters": (1, 268435456),
    }
    keys = set(bounds) | {"maxDuration", "maxCost", "usageEvidencePolicy"}
    if not isinstance(value, dict) or set(value) != keys:
        raise BenchError("Run limits have an invalid closed contract")
    for key, (minimum, maximum) in bounds.items():
        item = value[key]
        if (not isinstance(item, str) or re.fullmatch(r"(?:0|[1-9][0-9]{0,18})", item) is None
                or not minimum <= int(item) <= maximum):
            raise BenchError(f"Run limits have invalid {key}")
    duration = value["maxDuration"]
    match = re.fullmatch(r"PT(?:(\d{1,3})H)?(?:(\d{1,3})M)?(?:(\d{1,6})(?:\.(\d{1,9}))?S)?",
                         duration) if isinstance(duration, str) else None
    nanos = ((int(match[1] or 0) * 3600 + int(match[2] or 0) * 60 + int(match[3] or 0))
             * 1_000_000_000 + int((match[4] or "").ljust(9, "0"))) if match else 0
    hours, remainder = divmod(nanos, 3_600_000_000_000)
    minutes, remainder = divmod(remainder, 60_000_000_000)
    seconds, fraction = divmod(remainder, 1_000_000_000)
    fraction_text = f"{fraction:09d}".rstrip("0")
    canonical_duration = "PT" + (f"{hours}H" if hours else "") + (f"{minutes}M" if minutes else "")
    if seconds or fraction or not (hours or minutes):
        canonical_duration += str(seconds) + ("." + fraction_text if fraction else "") + "S"
    if not 0 < nanos <= 604_800_000_000_000 or canonical_duration != duration:
        raise BenchError("Run limits have invalid maxDuration")
    cost = value["maxCost"]
    if not isinstance(cost, str) or re.fullmatch(r"(?:0|[1-9][0-9]{0,55})(?:\.[0-9]{1,18})?", cost) is None:
        raise BenchError("Run limits have invalid maxCost")
    significant = cost.replace(".", "").lstrip("0") or "0"
    removable_zeros = 0 if "." in cost else min(18, len(significant) - len(significant.rstrip("0")))
    if max(1, len(significant) - removable_zeros) > 38:
        raise BenchError("Run limits have invalid maxCost precision")
    if (not isinstance(value["usageEvidencePolicy"], str)
            or value["usageEvidencePolicy"] not in {"BEST_EFFORT", "REQUIRE_TOKEN_COUNTS", "REQUIRE_COMPLETE"}):
        raise BenchError("Run limits have invalid usageEvidencePolicy")
    return dict(sorted(value.items()))


def run_limits_evidence(events: list[dict[str, Any]]) -> dict[str, Any]:
    """Read original admission and terminal facts; missing evidence never acquires authority."""
    starts = [event for event in events if event.get("type") == "run.limits"]
    terminal = events[-1] if events else {}
    end = terminal.get("runLimits")
    if not starts:
        if end is not None:
            raise BenchError("terminal Run limits lack original admission evidence")
        return {"scheme": "cfa-original-run-limits-v1", "status": "MISSING"}
    if len(starts) != 1:
        raise BenchError("trajectory repeats original Run limits")
    start = starts[0]
    limits = validate_run_limits(start.get("runLimits"))
    runtime_id = start.get("runtimeRunId")
    if (not isinstance(runtime_id, str) or not 1 <= len(runtime_id) <= 160
            or type(start.get("runtimeSequence")) is not int or start["runtimeSequence"] < 1):
        raise BenchError("Run limits lack an exact original Runtime identity")
    for event in events[:events.index(start)]:
        if event.get("type") in {"model.request", "model.response", "tool.started", "tool.finished"}:
            raise BenchError("Run limits were published after execution started")
    evidence = {
        "scheme": "cfa-original-run-limits-v1", "status": "OBSERVED",
        "runtimeRunId": runtime_id, "runtimeStartSequence": start["runtimeSequence"], "limits": limits,
    }
    if end is None and terminal.get("reasonCode") == "adapter.failed":
        return {**evidence, "status": "INCOMPLETE"}
    if terminal.get("runtimeRunId") != runtime_id or validate_run_limits(end) != limits:
        raise BenchError("terminal Run limits disagree with original admission")
    return evidence


def validate_trajectory(path: Path, run_id: str, limit: int, *, data: bytes | None = None) -> tuple[dict[str, Any], list[dict[str, Any]]]:
    if data is None and not path.is_file():
        return {"valid": False, "reason": "missing", "eventCount": 0}, []
    size = path.stat().st_size if data is None else len(data)
    if size > limit:
        return {"valid": False, "reason": "oversize", "bytes": size, "eventCount": 0}, []
    events: list[dict[str, Any]] = []
    previous_elapsed_ms = -1
    try:
        with (path.open("rb") if data is None else io.BytesIO(data)) as source:
            for index, line in enumerate(source, start=1):
                if len(line) > TRAJECTORY_LINE_LIMIT:
                    raise BenchError(f"trajectory line {index} exceeds {TRAJECTORY_LINE_LIMIT} bytes")
                if index > TRAJECTORY_EVENT_LIMIT:
                    raise BenchError(f"trajectory exceeds {TRAJECTORY_EVENT_LIMIT} events")
                event = json.loads(line, object_pairs_hook=unique_object)
                if not isinstance(event, dict):
                    raise BenchError(f"trajectory line {index} is not an object")
                if event.get("schemaVersion") != 1 or type(event.get("sequence")) is not int or event.get("sequence") != index:
                    raise BenchError(f"trajectory line {index} has invalid schemaVersion/sequence")
                if event.get("runId") != run_id or event.get("type") not in KNOWN_TRAJECTORY_TYPES:
                    raise BenchError(f"trajectory line {index} has invalid runId/type")
                if events and events[-1]["type"] in {"run.completed", "run.failed"}:
                    raise BenchError(f"trajectory line {index} follows a terminal event")
                if index > 1 and event["type"] == "run.started":
                    raise BenchError(f"trajectory line {index} repeats run.started")
                if not isinstance(event.get("timestamp"), str) or not event["timestamp"]:
                    raise BenchError(f"trajectory line {index} has invalid timestamp")
                if "elapsedMs" in event:
                    elapsed_ms = event["elapsedMs"]
                    if type(elapsed_ms) is not int or not 0 <= elapsed_ms <= 604_800_000:
                        raise BenchError(f"trajectory line {index} has invalid elapsedMs")
                    if elapsed_ms < previous_elapsed_ms:
                        raise BenchError(f"trajectory line {index} has a non-monotonic elapsedMs")
                    previous_elapsed_ms = elapsed_ms
                if event["type"] == "usage":
                    for field in ("inputTokens", "cachedInputTokens", "outputTokens", "reasoningTokens"):
                        if type(event.get(field)) is not int or event[field] < 0:
                            raise BenchError(f"trajectory line {index} has invalid {field}")
                    if (
                        not isinstance(event.get("cost"), str)
                        or len(event["cost"]) > 1_024
                        or UNSIGNED_DECIMAL.fullmatch(event["cost"]) is None
                    ):
                        raise BenchError(f"trajectory line {index} has invalid cost")
                    for field in (
                        "inputTokensReported", "cachedInputTokensReported",
                        "outputTokensReported", "reasoningTokensReported", "costReported",
                    ):
                        if type(event.get(field)) is not bool:
                            raise BenchError(f"trajectory line {index} has invalid {field}")
                if event["type"] == "model.response":
                    for field in ("inputTokens", "outputTokens"):
                        if type(event.get(field)) is not int or event[field] < 0:
                            raise BenchError(f"trajectory line {index} has invalid {field}")
                    for field in ("inputTokensReported", "outputTokensReported"):
                        if type(event.get(field)) is not bool:
                            raise BenchError(f"trajectory line {index} has invalid {field}")
                    first_output = event.get("firstModelOutputElapsedMs")
                    if first_output is not None and (
                        type(first_output) is not int
                        or first_output < 0
                        or first_output > event.get("elapsedMs", first_output)
                    ):
                        raise BenchError(
                            f"trajectory line {index} has invalid firstModelOutputElapsedMs"
                        )
                    manifest = event.get("contextManifest")
                    if manifest is not None:
                        validate_context_manifest(manifest, index)
                if event["type"] == "tool.started" and (
                    not isinstance(event.get("tool"), str)
                    or not event["tool"]
                    or len(event["tool"]) > 128
                ):
                    raise BenchError(f"trajectory line {index} has invalid tool identity")
                if event["type"] == "tool.started":
                    input_fields = {
                        "inputKind", "inputCharacters", "inputFingerprint",
                    }
                    present_input_fields = input_fields.intersection(event)
                    if present_input_fields and present_input_fields != input_fields:
                        raise BenchError(
                            f"trajectory line {index} has incomplete Tool input identity"
                        )
                    if present_input_fields and (
                        event["inputKind"] not in {"JSON", "FREE_FORM"}
                        or type(event["inputCharacters"]) is not int
                        or not 0 <= event["inputCharacters"] <= 16_777_216
                        or not isinstance(event["inputFingerprint"], str)
                        or re.fullmatch(r"[a-f0-9]{64}", event["inputFingerprint"]) is None
                    ):
                        raise BenchError(
                            f"trajectory line {index} has invalid Tool input identity"
                        )
                if event["type"] in {"tool.started", "tool.finished"} and "toolCallId" in event and (
                    not isinstance(event["toolCallId"], str)
                    or not event["toolCallId"]
                    or len(event["toolCallId"]) > 160
                ):
                    raise BenchError(f"trajectory line {index} has invalid toolCallId")
                if event["type"] == "tool.finished" and (
                    not isinstance(event.get("tool"), str)
                    or not event["tool"]
                    or len(event["tool"]) > 128
                ):
                    raise BenchError(f"trajectory line {index} has invalid tool identity")
                if event["type"] == "tool.finished" and event.get("outcome") not in {
                    "SUCCEEDED", "KNOWN_FAILURE", "UNKNOWN", "CANCELLED"
                }:
                    raise BenchError(f"trajectory line {index} has invalid tool outcome")
                if event["type"] in {"run.completed", "run.failed"} and type(
                    event.get("usageComplete")
                ) is not bool:
                    raise BenchError(f"trajectory line {index} has invalid usageComplete")
                if "providerHttpStatus" in event and (
                    event["type"] != "run.failed"
                    or type(event["providerHttpStatus"]) is not int
                    or not 100 <= event["providerHttpStatus"] <= 599
                ):
                    raise BenchError(
                        f"trajectory line {index} has invalid providerHttpStatus"
                    )
                if event["type"] in {"run.completed", "run.failed"} \
                        and "runtimeTerminalElapsedMs" in event:
                    terminal_elapsed = event["runtimeTerminalElapsedMs"]
                    if (type(terminal_elapsed) is not int
                            or not 0 <= terminal_elapsed <= event.get("elapsedMs", terminal_elapsed)):
                        raise BenchError(
                            f"trajectory line {index} has invalid runtimeTerminalElapsedMs"
                        )
                if event["type"] in {"run.completed", "run.failed"} \
                        and "authoritativeVerification" in event:
                    validate_authoritative_verification(
                        event["authoritativeVerification"], index,
                    )
                if event["type"] in {"run.completed", "run.failed"} \
                        and "providerPerformance" in event:
                    validate_provider_performance(
                        event["providerPerformance"], f"trajectory line {index}",
                    )
                if event["type"] in {"run.completed", "run.failed"}:
                    logical_model_calls(event)
                events.append(event)
    except (OSError, json.JSONDecodeError, UnicodeDecodeError, BenchError) as error:
        return {"valid": False, "reason": str(error), "bytes": size, "eventCount": len(events)}, events
    if not events or events[0]["type"] != "run.started" or events[-1]["type"] not in {"run.completed", "run.failed"}:
        return {"valid": False, "reason": "trajectory is not terminally framed", "bytes": size,
                "eventCount": len(events)}, events
    try:
        run_limits_evidence(events)
    except BenchError as error:
        return {"valid": False, "reason": str(error), "bytes": size, "eventCount": len(events)}, events
    usage_events = [event for event in events if event["type"] == "usage"]
    fully_reported = bool(usage_events) and all(
        event[field] is True
        for event in usage_events
        for field in (
            "inputTokensReported", "cachedInputTokensReported",
            "outputTokensReported", "reasoningTokensReported", "costReported",
        )
    )
    if events[-1]["usageComplete"] is not fully_reported:
        return {
            "valid": False,
            "reason": "terminal usageComplete disagrees with usage report flags",
            "bytes": size,
            "eventCount": len(events),
        }, events
    return {"valid": True, "reason": None, "bytes": size, "sha256": sha256_bytes(path.read_bytes() if data is None else data),
            "eventCount": len(events)}, events


def logical_model_calls(terminal: dict[str, Any]) -> tuple[int | None, bool | None]:
    """Read optional original-Run call evidence without turning missing facts into zero."""
    fields = {"logicalModelCalls", "logicalModelCallsReported"}.intersection(terminal)
    if not fields:
        return None, None
    reported = terminal.get("logicalModelCallsReported")
    count = terminal.get("logicalModelCalls")
    if type(reported) is not bool:
        raise BenchError("logicalModelCallsReported must be a boolean")
    if reported:
        if type(count) is not int or not 0 <= count <= 9_007_199_254_740_991:
            raise BenchError("reported logicalModelCalls must be an exact non-negative integer")
    elif "logicalModelCalls" in terminal:
        raise BenchError("unreported logicalModelCalls must be absent")
    return count, reported


def validate_context_manifest(value: Any, line: int) -> None:
    if not isinstance(value, dict):
        raise BenchError(f"trajectory line {line} has invalid contextManifest")
    require_keys(
        value,
        {"digest", "sources", "messages", "contextMessages", "projectionTaggedMessages", "toolDefinitions"},
        {"digest", "sources", "messages", "contextMessages", "projectionTaggedMessages", "toolDefinitions"},
        f"trajectory line {line} contextManifest",
    )
    if not isinstance(value["digest"], str) or re.fullmatch(r"[a-f0-9]{64}", value["digest"]) is None:
        raise BenchError(f"trajectory line {line} has invalid contextManifest.digest")
    sources = value["sources"]
    if (
        not isinstance(sources, list)
        or len(sources) > 128
        or any(not isinstance(source, str) or not source or len(source) > 256 for source in sources)
        or sources != sorted(set(sources))
    ):
        raise BenchError(f"trajectory line {line} has invalid contextManifest.sources")
    for field in ("messages", "contextMessages", "projectionTaggedMessages", "toolDefinitions"):
        if type(value[field]) is not int or value[field] < 0:
            raise BenchError(f"trajectory line {line} has invalid contextManifest.{field}")
    if value["contextMessages"] > value["messages"] or value["projectionTaggedMessages"] > value["messages"]:
        raise BenchError(f"trajectory line {line} has inconsistent contextManifest counts")


def validate_authoritative_verification(value: Any, line: int) -> None:
    if not isinstance(value, dict):
        raise BenchError(f"trajectory line {line} has invalid authoritativeVerification")
    require_keys(
        value,
        {"admitted", "relation", "scopeComplete", "evidenceComplete", "attemptToolCallIds",
         "admittedToolCallId"},
        {"admitted", "relation", "scopeComplete", "evidenceComplete", "attemptToolCallIds",
         "admittedToolCallId"},
        f"trajectory line {line} authoritativeVerification",
    )
    if any(type(value[field]) is not bool for field in (
        "admitted", "scopeComplete", "evidenceComplete",
    )) or value["relation"] not in {"NONE", "CURRENT", "STALE", "UNKNOWN"}:
        raise BenchError(f"trajectory line {line} has malformed authoritativeVerification")
    attempts = value["attemptToolCallIds"]
    if (
        not isinstance(attempts, list)
        or len(attempts) > 1_024
        or any(not isinstance(item, str) or not item or len(item) > 160 for item in attempts)
        or len(set(attempts)) != len(attempts)
    ):
        raise BenchError(f"trajectory line {line} has invalid verification attempt calls")
    call_id = value["admittedToolCallId"]
    if call_id is not None and (
        not isinstance(call_id, str) or not call_id or len(call_id) > 160
    ):
        raise BenchError(f"trajectory line {line} has invalid admitted verification call")
    exact_admission = (
        value["admitted"] and value["relation"] == "CURRENT"
        and value["scopeComplete"] and value["evidenceComplete"]
    )
    if (call_id is not None) != exact_admission:
        raise BenchError(f"trajectory line {line} has inconsistent admitted verification call")
    if call_id is not None and call_id not in attempts:
        raise BenchError(f"trajectory line {line} admitted verification is not a retained attempt")


def validate_provider_performance(value: Any, context: str) -> None:
    if not isinstance(value, dict):
        raise BenchError(f"{context} has invalid providerPerformance")
    keys = {
        "reported", "retryAttempts", "retryScheduledAttempts", "retryBackoffMs", "retryFailureCodes",
        "firstEventP95Ms", "completionP95Ms",
    }
    require_keys(value, keys, keys, f"{context} providerPerformance")
    if type(value["reported"]) is not bool:
        raise BenchError(f"{context} has invalid Provider performance availability")
    codes = value["retryFailureCodes"]
    if (
        not isinstance(codes, list)
        or len(codes) > 32
        or any(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,127}", code) is None
               for code in codes if isinstance(code, str))
        or any(not isinstance(code, str) for code in codes)
        or codes != sorted(set(codes))
    ):
        raise BenchError(f"{context} has invalid Provider retry failure codes")
    if value["reported"] is not True:
        if (
            value["retryAttempts"] is not None
            or value["retryScheduledAttempts"] is not None
            or value["retryBackoffMs"] is not None
            or codes
            or value["firstEventP95Ms"] is not None
            or value["completionP95Ms"] is not None
        ):
            raise BenchError(f"{context} retains unavailable Provider performance facts")
        return
    for field in ("retryAttempts", "retryScheduledAttempts", "retryBackoffMs"):
        if type(value[field]) is not int or value[field] < 0:
            raise BenchError(f"{context} has invalid Provider {field}")
    for field in ("firstEventP95Ms", "completionP95Ms"):
        if value[field] is not None and (type(value[field]) is not int or value[field] < 0):
            raise BenchError(f"{context} has invalid Provider {field}")
    if (
        value["retryAttempts"] > value["retryScheduledAttempts"]
        or len(codes) > value["retryScheduledAttempts"]
        or (value["retryScheduledAttempts"] == 0)
        != (value["retryBackoffMs"] == 0 and len(codes) == 0)
    ):
        raise BenchError(f"{context} has inconsistent Provider retry evidence")


def unknown_operations(events: list[dict[str, Any]]) -> int:
    """Deduplicate two observations only when a shared causal identity is present."""
    seen: set[tuple[str, str]] = set()
    unlinked = 0
    for event in events:
        if not (event.get("type") == "operation.unknown"
                or event.get("type") == "tool.finished" and event.get("outcome") == "UNKNOWN"):
            continue
        for field in ("operationId", "toolCallId"):
            identity = event.get(field)
            if isinstance(identity, str) and identity:
                seen.add((field, identity))
                break
        else:
            unlinked += 1
    return len(seen) + unlinked


def autonomous(metrics: dict[str, Any]) -> bool:
    return all(type(metrics.get(k)) is int and metrics[k] == 0
               for k in ("manualInterventions", "unknownOperations"))


def process_passed(result: Any) -> bool:
    return (isinstance(result, dict) and result.get("skipped", False) is False
            and "startError" in result and result["startError"] is None
            and type(result.get("exitCode")) is int and result["exitCode"] == 0
            and result.get("timedOut") is False and result.get("completionState") != "UNKNOWN")


def invocation_digest(plan, argv, cwd):
    """Bind the original command template to its expansion on the execution host."""
    return sha256_bytes(canonical_json({"plan": plan, "argv": argv, "cwd": str(cwd)}))


def run_verifier(plan, argv, cwd, environment, capture_limit, output_dir, label):
    expected = invocation_digest(plan, argv, cwd)
    observed = run_process(argv, cwd, environment, plan["timeoutSeconds"], capture_limit, output_dir, label)
    observed["invocationSha256"] = expected
    return observed


def verified_task(result: dict[str, Any], events: list[dict[str, Any]]) -> bool:
    """Use the same frozen plan and observed facts at execution and archive admission."""
    try:
        task = result["verification"]["task"]
        planned = task["verification"]["commands"]
        observed = result["verification"]["commands"]
        change = result["change"]
        if "inputGuard" in result:
            from input_guard import guarded_success
            guard = result["inputGuard"]
            if not guarded_success(guard) or guard["passed"] is not True:
                return False
        return (sha256_bytes(canonical_json(task)) == result["comparisonInput"]["taskContractSha256"]
                and isinstance(planned, list) and bool(planned)
                and isinstance(observed, list) and len(observed) == len(planned)
                and all(process_passed(command) and command["invocationSha256"] ==
                        invocation_digest(plan, command["argv"], command["cwd"])
                        for plan, command in zip(planned, observed))
                and result["verification"]["passed"] is True and process_passed(result["adapter"])
                and change["pathPolicy"]["passed"] is True
                and evaluate_path_policy(change["paths"], task["verification"]) == change["pathPolicy"]
                and result["trajectory"]["valid"] is True and result["productCompleted"] is True
                and bool(events) and events[-1]["type"] == "run.completed"
                and autonomous(result["metrics"]) and not unknown_operations(events)
                and all(event.get("type") != "manual.intervention" for event in events))
    except (KeyError, TypeError, ValueError):
        return False


def archive_success(result: dict[str, Any], root: Path) -> bool:
    run_id = result.get("runId")
    if not isinstance(run_id, str) or not run_id:
        return False
    validation, events = validate_trajectory(root / "trajectory.jsonl", run_id, TRAJECTORY_LIMIT)
    return validation["valid"] and validation == result.get("trajectory") and verified_task(result, events)


def trajectory_metrics(events: list[dict[str, Any]], *, trajectory_valid: bool = True) -> dict[str, Any]:
    usage = {"inputTokens": 0, "cachedInputTokens": 0, "outputTokens": 0, "reasoningTokens": 0}
    reported = {
        "inputTokensReported": True,
        "cachedInputTokensReported": True,
        "outputTokensReported": True,
        "reasoningTokensReported": True,
        "costReported": True,
    }
    source_complete = (
        trajectory_valid and bool(events) and events[0].get("type") == "run.started"
        and events[-1].get("type") in {"run.completed", "run.failed"}
    )
    usage_events = 0
    costs: list[decimal.Decimal] = []
    usage_complete = False
    for event in events:
        if event.get("type") == "usage":
            usage_events += 1
            for key in usage:
                value = event.get(key, 0)
                if isinstance(value, int) and value >= 0:
                    usage[key] += value
            for key in reported:
                reported[key] = reported[key] and event.get(key) is True
            try:
                costs.append(decimal.Decimal(event.get("cost", "0")))
            except decimal.InvalidOperation as error:
                raise BenchError("validated trajectory cost could not be accumulated") from error
        if event.get("type") in {"run.completed", "run.failed"}:
            usage_complete = event.get("usageComplete") is True
    if usage_events == 0 or not source_complete:
        reported = {key: False for key in reported}
    if not source_complete:
        usage_complete = False
    tool_calls_by_name: dict[str, int] = {}
    for event in events:
        if event.get("type") != "tool.started":
            continue
        tool = event.get("tool")
        if not isinstance(tool, str) or not tool:
            raise BenchError("validated trajectory lost a Tool identity")
        tool_calls_by_name[tool] = tool_calls_by_name.get(tool, 0) + 1
    model_responses = [event for event in events if event.get("type") == "model.response"]
    model_requests = sum(event.get("type") == "model.request" for event in events)
    manifests = [event["contextManifest"] for event in model_responses if "contextManifest" in event]
    manifest_sources = sorted({source for manifest in manifests for source in manifest["sources"]})
    terminal = events[-1] if events else {}
    logical_calls, calls_reported = logical_model_calls(terminal)
    model_calls = logical_calls if calls_reported is True else max(model_requests, len(model_responses))
    model_calls_reported = source_complete and calls_reported is not False
    provider_performance = terminal.get("providerPerformance", {
        "reported": False,
        "retryAttempts": None,
        "retryScheduledAttempts": None,
        "retryBackoffMs": None,
        "retryFailureCodes": [],
        "firstEventP95Ms": None,
        "completionP95Ms": None,
    })
    return {
        # Original-Run totals include auxiliary and failed logical calls, but
        # never count physical retries twice. Other adapters retain their request
        # observations; an explicitly missing total remains an unreported floor.
        "modelCalls": model_calls,
        "modelCallsReported": model_calls_reported,
        "runLimitsEvidence": run_limits_evidence(events) if trajectory_valid else {
            "scheme": "cfa-original-run-limits-v1", "status": "INVALID",
        },
        "toolCalls": sum(tool_calls_by_name.values()),
        "toolCallsByName": dict(sorted(tool_calls_by_name.items())),
        "contentFreeToolInputReuse": content_free_tool_input_reuse(events),
        "failedToolCalls": sum(
            event.get("type") == "tool.finished" and event.get("outcome") == "KNOWN_FAILURE"
            for event in events
        ),
        "unknownOperations": unknown_operations(events),
        "manualInterventions": sum(event.get("type") == "manual.intervention" for event in events),
        "contextManifest": {
            "reportedResponses": len(manifests),
            "modelResponses": len(model_responses),
            "complete": bool(model_responses) and len(manifests) == len(model_responses),
            "distinctDigests": len({manifest["digest"] for manifest in manifests}),
            "sources": manifest_sources,
            "projectionTaggedMessages": sum(manifest["projectionTaggedMessages"] for manifest in manifests),
            "latest": manifests[-1] if manifests else None,
        },
        "contentFreePhaseAttribution": content_free_phase_attribution(events),
        "contentFreeTiming": content_free_timing(events if trajectory_valid else []),
        "providerPerformance": provider_performance,
        "usage": {
            **usage,
            "cost": format(decimal_sum(costs), "f"),
            **reported,
            "complete": usage_complete,
        },
    }


def content_free_tool_input_reuse(events: list[dict[str, Any]]) -> dict[str, Any]:
    """Measure within-run exact input reuse without retaining Tool arguments."""
    starts = [event for event in events if event.get("type") == "tool.started"]
    reported = [event for event in starts if isinstance(event.get("inputFingerprint"), str)]
    seen: set[tuple[str, str]] = set()
    successful: set[tuple[str, str]] = set()
    call_identity: dict[str, tuple[str, str]] = {}
    repeated_by_name: dict[str, int] = {}
    repeated_after_success_by_name: dict[str, int] = {}
    repeated = 0
    repeated_after_success = 0
    reported_calls = 0
    for event in events:
        if event.get("type") == "tool.started":
            tool = event.get("tool")
            fingerprint = event.get("inputFingerprint")
            call_id = event.get("toolCallId")
            if not isinstance(fingerprint, str):
                continue
            if not isinstance(tool, str) or not tool or not isinstance(call_id, str) or not call_id:
                raise BenchError("Tool input reuse evidence lost its causal identity")
            identity = (tool, fingerprint)
            reported_calls += 1
            if identity in seen:
                repeated += 1
                repeated_by_name[tool] = repeated_by_name.get(tool, 0) + 1
            if identity in successful:
                repeated_after_success += 1
                repeated_after_success_by_name[tool] = repeated_after_success_by_name.get(tool, 0) + 1
            seen.add(identity)
            call_identity[call_id] = identity
        elif event.get("type") == "tool.finished" and event.get("outcome") == "SUCCEEDED":
            call_id = event.get("toolCallId")
            identity = call_identity.get(call_id) if isinstance(call_id, str) else None
            if identity is not None:
                successful.add(identity)
    return {
        "scheme": "run-local-tool-input-hmac-sha256-v1",
        "toolCalls": len(starts),
        "reportedToolCalls": reported_calls,
        "complete": len(starts) == len(reported),
        "distinctInputs": len(seen),
        "exactRepeatCalls": repeated,
        "exactRepeatAfterSuccessCalls": repeated_after_success,
        "exactRepeatCallsByName": dict(sorted(repeated_by_name.items())),
        "exactRepeatAfterSuccessCallsByName": dict(sorted(repeated_after_success_by_name.items())),
    }


def content_free_timing(events: list[dict[str, Any]]) -> dict[str, Any]:
    """Derive monotonic, content-free product milestones without claiming token TTFT."""
    empty = {
        "scheme": "monotonic-agent-milestones-v1",
        "clockComplete": False,
        "firstModelOutputMs": None,
        "firstModelResponseMs": None,
        "firstToolStartedMs": None,
        "firstSuccessfulMutationMs": None,
        "admittedVerificationMs": None,
        "runtimeTerminalMs": None,
        "postAdmissionWasteMs": None,
        "toolTimingComplete": False,
        "toolExecutionWallMs": None,
        "parallelToolSavedMs": None,
        "maxConcurrentTools": None,
        "agentNonToolWallMs": None,
    }
    if (not events or events[0].get("type") != "run.started"
            or events[-1].get("type") not in {"run.completed", "run.failed"}
            or any(type(event.get("elapsedMs")) is not int for event in events)):
        return empty
    origin = events[0]["elapsedMs"]

    def relative(event: dict[str, Any], field: str = "elapsedMs") -> int:
        return event[field] - origin

    first_response = next((event for event in events if event["type"] == "model.response"), None)
    first_output = next((
        event for event in events
        if event["type"] == "model.response"
        and type(event.get("firstModelOutputElapsedMs")) is int
    ), None)
    first_mutation = next((
        event for event in events
        if event["type"] == "tool.finished"
        and event.get("outcome") == "SUCCEEDED"
        and event.get("tool") in {"apply_patch", "edit_file", "write_file"}
    ), None)
    terminal = events[-1]
    authoritative = terminal.get("authoritativeVerification")
    admitted_call = (
        authoritative.get("admittedToolCallId")
        if isinstance(authoritative, dict) else None
    )
    admitted = next((
        event for event in events
        if admitted_call is not None
        and event["type"] == "tool.finished"
        and event.get("outcome") == "SUCCEEDED"
        and event.get("toolCallId") == admitted_call
    ), None)
    runtime_terminal = relative(
        terminal,
        "runtimeTerminalElapsedMs" if "runtimeTerminalElapsedMs" in terminal else "elapsedMs",
    )
    first_output_ms = (
        first_output["firstModelOutputElapsedMs"] - origin
        if first_output is not None else None
    )
    admitted_ms = relative(admitted) if admitted is not None else None
    if runtime_terminal < 0:
        raise BenchError("trajectory runtime terminal precedes its monotonic origin")
    if first_output_ms is not None and (
        first_output_ms < 0
        or first_response is None
        or first_output_ms > relative(first_response)
    ):
        raise BenchError("projected model output falls outside its response interval")
    if admitted_ms is not None and admitted_ms > runtime_terminal:
        raise BenchError("admitted verification occurs after the runtime terminal")
    tool_timing = content_free_tool_timing(events, origin, runtime_terminal)
    return {
        **empty,
        "clockComplete": True,
        "firstModelOutputMs": first_output_ms,
        "firstModelResponseMs": relative(first_response) if first_response is not None else None,
        "firstSuccessfulMutationMs": relative(first_mutation) if first_mutation is not None else None,
        "admittedVerificationMs": admitted_ms,
        "runtimeTerminalMs": runtime_terminal,
        "postAdmissionWasteMs": runtime_terminal - admitted_ms if admitted_ms is not None else None,
        **tool_timing,
    }


def content_free_tool_timing(
    events: list[dict[str, Any]], origin: int, runtime_terminal: int,
) -> dict[str, Any]:
    tool_events = [event for event in events if event["type"] in {"tool.started", "tool.finished"}]
    first_started = next((event for event in tool_events if event["type"] == "tool.started"), None)
    unavailable = {
        "firstToolStartedMs": (
            first_started["elapsedMs"] - origin if first_started is not None else None
        ),
        "toolTimingComplete": False,
        "toolExecutionWallMs": None,
        "parallelToolSavedMs": None,
        "maxConcurrentTools": None,
        "agentNonToolWallMs": None,
    }
    if any(not isinstance(event.get("toolCallId"), str) for event in tool_events):
        return unavailable

    active: dict[str, int] = {}
    settled: set[str] = set()
    intervals: list[tuple[int, int]] = []
    maximum_concurrency = 0
    for event in tool_events:
        call_id = event["toolCallId"]
        elapsed = event["elapsedMs"] - origin
        if event["type"] == "tool.started":
            if call_id in active or call_id in settled:
                raise BenchError("tool timing reuses a settled call identity")
            active[call_id] = elapsed
            maximum_concurrency = max(maximum_concurrency, len(active))
            continue
        started = active.pop(call_id, None)
        if started is None or elapsed < started:
            raise BenchError("tool timing has an unmatched or reversed interval")
        settled.add(call_id)
        intervals.append((started, elapsed))
    if active:
        raise BenchError("tool timing has an unterminated interval")
    if intervals and max(end for _, end in intervals) > runtime_terminal:
        raise BenchError("tool timing extends beyond the runtime terminal")

    union = 0
    merged_end = 0
    for started, ended in sorted(intervals):
        if started >= merged_end:
            union += ended - started
            merged_end = ended
        elif ended > merged_end:
            union += ended - merged_end
            merged_end = ended
    serial = sum(ended - started for started, ended in intervals)
    return {
        **unavailable,
        "toolTimingComplete": True,
        "toolExecutionWallMs": union,
        "parallelToolSavedMs": serial - union,
        "maxConcurrentTools": maximum_concurrency,
        "agentNonToolWallMs": runtime_terminal - union,
    }


def agent_duration(metrics: dict[str, Any], fallback_ms: int | float) -> tuple[int | float, str]:
    """Prefer the user-visible Runtime terminal over adapter process bookkeeping."""
    timing = metrics.get("contentFreeTiming")
    if isinstance(timing, dict) and timing.get("clockComplete") is True:
        terminal_ms = timing.get("runtimeTerminalMs")
        if type(terminal_ms) is int and terminal_ms >= 0:
            return terminal_ms, "trajectory-runtime-terminal"
        raise BenchError("complete trajectory timing lacks a valid runtime terminal")
    if type(fallback_ms) not in {int, float} or fallback_ms < 0:
        raise BenchError("adapter process duration is invalid")
    return fallback_ms, "adapter-process-fallback"


def content_free_phase_attribution(events: list[dict[str, Any]]) -> dict[str, Any]:
    """Attribute response usage using only event identity, order, outcome, and counts."""
    phase_names = (
        "beforeSuccessfulMutation",
        "afterSuccessfulMutationBeforeAdmittedVerification",
        "afterAdmittedVerification",
    )
    phases = {
        name: {
            "responses": 0,
            "inputTokens": 0,
            "outputTokens": 0,
            "inputTokensReported": True,
            "outputTokensReported": True,
        }
        for name in phase_names
    }
    phase_index = 0
    first_mutation: int | None = None
    first_mutation_tool: str | None = None
    authoritative_verification = next((
        event["authoritativeVerification"]
        for event in reversed(events)
        if event.get("type") in {"run.completed", "run.failed"}
        and isinstance(event.get("authoritativeVerification"), dict)
    ), None)
    admitted_verification_call = (
        authoritative_verification["admittedToolCallId"]
        if authoritative_verification is not None else None
    )
    verification_attempt_calls = set(
        authoritative_verification["attemptToolCallIds"]
        if authoritative_verification is not None else []
    )
    admitted_verification: int | None = None
    verification_attempt_sequences: list[int] = []
    successful_commands_after_patch_before_admitted = 0
    verification_attempts_after_patch_before_admitted = 0
    for event in events:
        if event.get("type") == "model.response":
            phase = phases[phase_names[phase_index]]
            phase["responses"] += 1
            phase["inputTokens"] += event["inputTokens"]
            phase["outputTokens"] += event["outputTokens"]
            phase["inputTokensReported"] = (
                phase["inputTokensReported"] and event["inputTokensReported"] is True
            )
            phase["outputTokensReported"] = (
                phase["outputTokensReported"] and event["outputTokensReported"] is True
            )
        elif (
            event.get("type") == "tool.finished"
            and event.get("outcome") == "SUCCEEDED"
            and phase_index == 0
            and event.get("tool") in {"apply_patch", "edit_file", "write_file"}
        ):
            first_mutation = event["sequence"]
            first_mutation_tool = event["tool"]
            phase_index = 1
        elif (
            event.get("type") == "tool.finished"
            and event.get("outcome") == "SUCCEEDED"
            and phase_index == 1
            and admitted_verification_call is not None
            and event.get("toolCallId") == admitted_verification_call
        ):
            admitted_verification = event["sequence"]
            phase_index = 2
        if (
            event.get("type") == "tool.finished"
            and event.get("outcome") == "SUCCEEDED"
            and event.get("toolCallId") in verification_attempt_calls
        ):
            verification_attempt_sequences.append(event["sequence"])
        if (
            event.get("type") == "tool.finished"
            and event.get("outcome") == "SUCCEEDED"
            and event.get("tool") == "run_command"
            and first_mutation is not None
            and admitted_verification is None
        ):
            successful_commands_after_patch_before_admitted += 1
            if event.get("toolCallId") in verification_attempt_calls:
                verification_attempts_after_patch_before_admitted += 1
    for phase in phases.values():
        if phase["responses"] == 0:
            phase["inputTokensReported"] = False
            phase["outputTokensReported"] = False
    return {
        "scheme": "successful-mutation-then-admitted-verification-v2",
        "contentRetained": False,
        "firstSuccessfulMutationSequence": first_mutation,
        "firstSuccessfulMutationTool": first_mutation_tool,
        "admittedVerificationAvailable": admitted_verification_call is not None,
        "admittedVerificationToolFinishedSequence": admitted_verification,
        "retainedVerificationAttemptToolFinishedSequences": verification_attempt_sequences,
        "successfulCommandsAfterMutationBeforeAdmittedVerification":
            successful_commands_after_patch_before_admitted,
        "retainedVerificationAttemptsAfterMutationBeforeAdmittedVerification":
            verification_attempts_after_patch_before_admitted,
        "otherSuccessfulCommandsAfterMutationBeforeAdmittedVerification":
            successful_commands_after_patch_before_admitted
            - verification_attempts_after_patch_before_admitted,
        "phases": phases,
    }


def changed_paths(before: dict[str, str], after: dict[str, str]) -> list[str]:
    return sorted(path for path in before.keys() | after.keys() if before.get(path) != after.get(path))


def matches_any(path: str, patterns: list[str]) -> bool:
    return any(fnmatch.fnmatchcase(path, pattern) for pattern in patterns)


def evaluate_path_policy(paths: list[str], verification: dict[str, Any]) -> dict[str, Any]:
    required = set(verification["requiredChangedPaths"])
    actual = set(paths)
    missing = sorted(required - actual)
    outside = sorted(path for path in paths if not matches_any(path, verification["allowedChangedGlobs"]))
    forbidden = sorted(path for path in paths if matches_any(path, verification["forbiddenChangedGlobs"]))
    return {
        "passed": not missing and not outside and not forbidden,
        "missingRequired": missing,
        "outsideAllowed": outside,
        "forbidden": forbidden,
    }


def count_line_changes(fixture: Path, workspace: Path, paths: list[str]) -> dict[str, int]:
    added = 0
    deleted = 0
    omitted = 0
    for relative in paths:
        before_path = fixture / relative
        after_path = workspace / relative
        before = before_path.read_bytes() if before_path.is_file() and not before_path.is_symlink() else b""
        after = after_path.read_bytes() if after_path.is_file() and not after_path.is_symlink() else b""
        if len(before) + len(after) > 4 * 1024 * 1024 or b"\0" in before or b"\0" in after:
            omitted += 1
            continue
        before_lines = before.decode("utf-8", errors="replace").splitlines()
        after_lines = after.decode("utf-8", errors="replace").splitlines()
        import difflib
        matcher = difflib.SequenceMatcher(a=before_lines, b=after_lines, autojunk=False)
        for operation, a_start, a_end, b_start, b_end in matcher.get_opcodes():
            if operation in {"delete", "replace"}:
                deleted += a_end - a_start
            if operation in {"insert", "replace"}:
                added += b_end - b_start
    return {"added": added, "deleted": deleted, "omittedFiles": omitted}


def experiment_from_args(args: argparse.Namespace) -> dict[str, str] | None:
    values = (args.experiment_id, args.experiment_variable, args.experiment_arm)
    if all(value is None for value in values):
        return None
    if any(value is None or not value for value in values):
        raise BenchError(
            "--experiment-id, --experiment-variable and --experiment-arm must be supplied together"
        )
    if args.experiment_variable not in EXPERIMENT_VARIABLES:
        raise BenchError(
            "--experiment-variable must be one of: "
            + ", ".join(sorted(EXPERIMENT_VARIABLES))
        )
    for name, value in (
        ("experiment id", args.experiment_id),
        ("experiment arm", args.experiment_arm),
    ):
        if len(value) > 128 or re.fullmatch(r"[a-z0-9][a-z0-9._-]*", value) is None:
            raise BenchError(f"{name} must be a lowercase stable identifier of at most 128 characters")
    return {
        "id": args.experiment_id,
        "variable": args.experiment_variable,
        "arm": args.experiment_arm,
    }


def run_benchmark(args: argparse.Namespace) -> int:
    if getattr(args, "input_guard_lock", None) is not None or getattr(args, "expected_input_guard_sha256", None) is not None:
        from input_guard import run_guarded
        return run_guarded(args, sys.modules[__name__])
    for name in (
        "harness", "harness_revision", "variant", "model", "provider_fingerprint",
        "execution_profile", "network_policy", "toolchain_fingerprint",
    ):
        if not getattr(args, name):
            raise BenchError(f"--{name.replace('_', '-')} must be non-empty")
    experiment = experiment_from_args(args)
    manifest_path = Path(args.manifest).resolve()
    manifest, root = load_manifest(manifest_path)
    task = find_task(manifest, args.task)
    output_dir = Path(args.output).resolve()
    if output_dir.exists():
        raise BenchError(f"output directory already exists; refusing overwrite: {output_dir}")
    output_dir.mkdir(parents=True)
    workspace = output_dir / "workspace"
    scratch = output_dir / "scratch"
    scratch.mkdir()
    fixture = resolve_inside(root, task["repository"]["fixture"], "task.repository.fixture")
    shutil.copytree(fixture, workspace, symlinks=True)
    initial_digest, before_files, initial_bytes = tree_snapshot(workspace)
    if initial_digest != task["repository"]["treeSha256"]:
        raise BenchError("prepared workspace does not match the frozen fixture digest")

    prompt = resolve_inside(root, task["promptFile"], "task.promptFile")
    prompt_digest = sha256_bytes(prompt.read_bytes())
    trajectory = output_dir / "trajectory.jsonl"
    try:
        adapter_argv = json.loads(args.adapter_argv, object_pairs_hook=unique_object)
    except json.JSONDecodeError as error:
        raise BenchError(f"--adapter-argv must be a strict JSON string array: {error}") from error
    if not isinstance(adapter_argv, list) or not adapter_argv or any(
        not isinstance(value, str) or not value for value in adapter_argv
    ):
        raise BenchError("--adapter-argv must be a non-empty JSON string array")

    run_id = str(uuid.uuid4())
    values = {
        "fixture": str(fixture),
        "workspace": str(workspace),
        "scratch": str(scratch),
        "prompt": str(prompt),
        "trajectory": str(trajectory),
        "output": str(output_dir),
    }
    environment = minimal_environment(output_dir, args.allow_env)
    environment.update({
        "HARNESSBENCH_RUN_ID": run_id,
        "HARNESSBENCH_TASK_ID": task["id"],
        "HARNESSBENCH_WORKSPACE": str(workspace),
        "HARNESSBENCH_PROMPT_FILE": str(prompt),
        "HARNESSBENCH_TRAJECTORY_FILE": str(trajectory),
        "HARNESSBENCH_MODEL_ID": args.model,
        "HARNESSBENCH_SEED": str(args.seed),
        "HARNESSBENCH_EXECUTION_PROFILE": args.execution_profile,
        "HARNESSBENCH_NETWORK_POLICY": args.network_policy,
        "HARNESSBENCH_HARNESS_ID": args.harness,
        "HARNESSBENCH_HARNESS_REVISION": args.harness_revision,
        "HARNESSBENCH_VARIANT": args.variant,
    })
    started_at = utc_now()
    started = time.monotonic()
    adapter_result = run_process(
        expand_argv(adapter_argv, values), workspace, environment,
        task["budgets"]["wallClockSeconds"], task["budgets"]["maxCapturedOutputBytes"],
        output_dir, "adapter",
    )

    final_digest, after_files, final_bytes = tree_snapshot(workspace)
    paths = changed_paths(before_files, after_files)
    path_policy = evaluate_path_policy(paths, task["verification"])
    line_changes = count_line_changes(fixture, workspace, paths)
    trajectory_limit = task["budgets"]["maxTrajectoryBytes"]
    submitted_trajectory = None
    if trajectory.is_file() and trajectory.stat().st_size <= trajectory_limit:
        with trajectory.open("rb") as source:
            submitted_trajectory = source.read(trajectory_limit + 1)
    trajectory_validation, events = validate_trajectory(
        trajectory, run_id, trajectory_limit, data=submitted_trajectory
    )

    # Keep verifier-generated build outputs separate from the retained candidate tree.
    verifier_output = output_dir / "verification"
    verifier_output.mkdir()
    verification_workspace = verifier_output / "workspace"
    shutil.copytree(workspace, verification_workspace, symlinks=True)
    verification_trajectory = verifier_output / "trajectory.jsonl"
    if submitted_trajectory is not None and len(submitted_trajectory) <= trajectory_limit:
        with verification_trajectory.open("xb") as copy:
            copy.write(submitted_trajectory)
    verification_values = {**values, "workspace": str(verification_workspace),
                           "trajectory": str(verification_trajectory)}
    verification_environment = {key: value for key, value in environment.items() if key not in args.allow_env}
    verification_environment["HARNESSBENCH_WORKSPACE"] = str(verification_workspace)
    verification_environment["HARNESSBENCH_TRAJECTORY_FILE"] = str(verification_trajectory)
    verification_results = []
    for index, command in enumerate(task["verification"]["commands"], start=1):
        cwd = verification_workspace if "cwd" not in command else resolve_inside(
            verification_workspace, command["cwd"], "verification.cwd"
        )
        verification_results.append(run_verifier(
            command, expand_argv(command["argv"], verification_values), cwd, verification_environment,
            task["budgets"]["maxCapturedOutputBytes"],
            output_dir, f"verification-{index:02d}",
        ))

    metrics = trajectory_metrics(events, trajectory_valid=trajectory_validation["valid"])
    agent_duration_ms, agent_duration_source = agent_duration(
        metrics, adapter_result["durationMs"],
    )
    verification_ok = bool(verification_results) and all(map(process_passed, verification_results))
    comparison_input = {
        "schemaVersion": 1,
        "candidateSnapshotPhase": "post-adapter",
        "corpusId": manifest["corpusId"],
        "taskId": task["id"],
        "taskContractSha256": sha256_bytes(canonical_json(task)),
        "fixtureTreeSha256": initial_digest,
        "promptSha256": prompt_digest,
        "modelId": args.model,
        "providerFingerprint": args.provider_fingerprint,
        "toolchainFingerprint": args.toolchain_fingerprint,
        "seed": args.seed,
        "budgets": task["budgets"],
        "executionProfile": args.execution_profile,
        "networkPolicy": args.network_policy,
        "host": {
            "system": platform.system(),
            "release": platform.release(),
            "machine": platform.machine(),
            "python": platform.python_version(),
        },
    }
    harness = {"id": args.harness, "revision": args.harness_revision, "variant": args.variant}
    if experiment is not None:
        harness["experiment"] = experiment
    result = {
        "schemaVersion": 1,
        "generatedAt": utc_now(),
        "runId": run_id,
        "corpus": {
            "id": manifest["corpusId"],
            "purpose": manifest["purpose"],
            "taskId": task["id"],
            "taskType": task["taskType"],
            "language": task["language"],
            "buildSystem": task["buildSystem"],
            "contamination": task["contamination"],
        },
        "harness": harness,
        "model": {"id": args.model, "providerFingerprint": args.provider_fingerprint, "seed": args.seed},
        "execution": {
            "profile": args.execution_profile,
            "networkPolicy": args.network_policy,
            "toolchainFingerprint": args.toolchain_fingerprint,
            "allowedEnvironmentNames": sorted(args.allow_env),
            "host": comparison_input["host"],
        },
        "comparisonFingerprint": sha256_bytes(canonical_json(comparison_input)),
        "comparisonInput": comparison_input,
        "startedAt": started_at,
        "agentDurationMs": agent_duration_ms,
        "agentDurationSource": agent_duration_source,
        "durationMs": (time.monotonic() - started) * 1000,
        "adapter": adapter_result,
        "verification": {"task": task, "passed": verification_ok, "commands": verification_results},
        "trajectory": trajectory_validation,
        "metrics": metrics,
        "change": {
            "initialTreeSha256": initial_digest,
            "finalTreeSha256": final_digest,
            "initialBytes": initial_bytes,
            "finalBytes": final_bytes,
            "paths": paths,
            "pathPolicy": path_policy,
            "lineChanges": line_changes,
        },
        "productCompleted": bool(events and events[-1].get("type") == "run.completed"),
    }
    verified_success = result["verifiedTaskSuccess"] = verified_task(result, events)
    (output_dir / "result.json").write_bytes(canonical_json(result) + b"\n")
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0 if verified_success else 1


def collect_results(root: Path) -> dict[str, dict[str, Any]]:
    results: dict[str, dict[str, Any]] = {}
    for directory, children, files in os.walk(root):
        children.sort()
        if "result.json" not in files and "result.json" not in children:
            continue
        path = Path(directory) / "result.json"
        result = load_json(path, 16 * 1024 * 1024)
        if (not isinstance(result, dict) or type(result.get("schemaVersion")) is not int
                or result["schemaVersion"] != 1):
            raise BenchError(f"invalid HarnessBench result: {path}")
        fingerprint = result.get("comparisonFingerprint")
        if not isinstance(fingerprint, str) or fingerprint in results:
            raise BenchError(f"missing or duplicate comparison fingerprint in {path}")
        comparison_input = result.get("comparisonInput")
        if not isinstance(comparison_input, dict) or sha256_bytes(canonical_json(comparison_input)) != fingerprint:
            raise BenchError(f"comparison fingerprint does not match comparisonInput in {path}")
        validate_result_metrics(result, str(path))
        if result["verifiedTaskSuccess"] and not archive_success(result, path.parent):
            # Never promote a contradictory or legacy row. Keep its time, usage and denominator.
            result["verifiedTaskSuccess"] = False
            result["successEvidenceUnverified"] = True
        results[fingerprint] = result
        # Project files and verifier reports may also be named result.json.
        children[:] = [name for name in children
                       if name not in {"workspace", "verification", "verification-workspace", "scratch", "home", "tmp"}]
    if not results:
        raise BenchError(f"no result.json files below {root}")
    return results


def validate_result_metrics(result: dict[str, Any], where: str) -> None:
    """Re-admit retained result scalars before cross-run arithmetic or truth tests."""
    for field in ("verifiedTaskSuccess", "productCompleted"):
        if type(result.get(field)) is not bool:
            raise BenchError(f"{where}: {field} must be a boolean")
    if result["verifiedTaskSuccess"] and not result["productCompleted"]:
        raise BenchError(f"{where}: verifiedTaskSuccess requires productCompleted")
    metrics = result.get("metrics")
    usage = metrics.get("usage") if isinstance(metrics, dict) else None
    change = result.get("change")
    line_changes = change.get("lineChanges") if isinstance(change, dict) else None
    for label, container, fields in (
        ("metrics", metrics, (
            "modelCalls", "toolCalls", "failedToolCalls", "unknownOperations", "manualInterventions",
        )),
        ("metrics.usage", usage, (
            "inputTokens", "cachedInputTokens", "outputTokens", "reasoningTokens",
        )),
        ("change.lineChanges", line_changes, ("added", "deleted")),
    ):
        if not isinstance(container, dict):
            raise BenchError(f"{where}: {label} must be an object")
        for field in fields:
            value = container.get(field)
            if type(value) is not int or value < 0:
                raise BenchError(f"{where}: {label}.{field} must be a non-negative integer")
    for field in (
        "inputTokensReported", "cachedInputTokensReported", "outputTokensReported",
        "reasoningTokensReported", "costReported", "complete",
    ):
        if type(usage.get(field)) is not bool:
            raise BenchError(f"{where}: metrics.usage.{field} must be a boolean")
    if "modelCallsReported" in metrics and type(metrics["modelCallsReported"]) is not bool:
        raise BenchError(f"{where}: metrics.modelCallsReported must be a boolean")
    if usage["cachedInputTokens"] > usage["inputTokens"]:
        raise BenchError(f"{where}: cachedInputTokens exceeds inputTokens")
    cost = usage.get("cost")
    # Results sum bounded usage events; a carry or mixed scales can exceed the
    # single-event 1024-character limit. Retain the existing decimal precision
    # envelope plus its decimal point, without admitting unbounded input text.
    if (not isinstance(cost, str) or len(cost) > DECIMAL_DERIVATION_PRECISION + 1
            or UNSIGNED_DECIMAL.fullmatch(cost) is None):
        raise BenchError(f"{where}: metrics.usage.cost must be a bounded unsigned decimal")
    for field in ("agentDurationMs", "durationMs"):
        value = result.get(field)
        if type(value) not in (int, float) or value < 0 or (
            type(value) is float and not math.isfinite(value)
        ):
            raise BenchError(f"{where}: {field} must be finite and non-negative")
    paths = change.get("paths")
    if not isinstance(paths, list) or any(not isinstance(path, str) for path in paths):
        raise BenchError(f"{where}: change.paths must be a string array")


def unverified_completion_outcomes(results: list[dict[str, Any]]) -> dict[str, int]:
    """Separate observed verifier rejection from unavailable verification facts."""
    counts = {"runs": 0, "verificationFailed": 0, "verificationUnknown": 0, "verificationPassed": 0}
    for result in results:
        if not result["productCompleted"] or result["verifiedTaskSuccess"]:
            continue
        counts["runs"] += 1
        verification = result.get("verification")
        commands = verification.get("commands") if isinstance(verification, dict) else None
        complete = (
            isinstance(commands, list) and bool(commands)
            and all(
                isinstance(command, dict)
                and "startError" in command and command["startError"] is None
                and command.get("timedOut") is False
                and type(command.get("exitCode")) is int and 0 <= command["exitCode"] <= 255
                for command in commands
            )
        )
        outcome = "verificationUnknown"
        if complete:
            passed = all(command["exitCode"] == 0 for command in commands)
            if verification.get("passed") is passed:
                outcome = "verificationPassed" if passed else "verificationFailed"
        counts[outcome] += 1
    return counts


def aggregate(results: list[dict[str, Any]]) -> dict[str, Any]:
    count = len(results)
    for index, result in enumerate(results):
        validate_result_metrics(result, f"result {index + 1}")
    usages = [result["metrics"]["usage"] for result in results]
    solved = sum(result["verifiedTaskSuccess"] is True for result in results)
    input_reported = sum(usage["inputTokensReported"] is True for usage in usages)
    cached_reported = sum(usage["cachedInputTokensReported"] is True for usage in usages)
    output_reported = sum(usage["outputTokensReported"] is True for usage in usages)
    cost_reported = sum(usage["costReported"] is True for usage in usages)
    input_tokens = sum(usage["inputTokens"] for usage in usages)
    cached_tokens = sum(usage["cachedInputTokens"] for usage in usages)
    output_tokens = sum(usage["outputTokens"] for usage in usages)
    cost = decimal_sum([decimal.Decimal(usage["cost"]) for usage in usages])
    tool_calls = sum(result["metrics"]["toolCalls"] for result in results)
    model_calls = sum(result["metrics"]["modelCalls"] for result in results)
    model_calls_reported = sum(result["metrics"].get("modelCallsReported", True) is True for result in results)
    tool_calls_by_name = aggregate_tool_calls_by_name(results)
    wall_clock_ms = decimal_sum([
        decimal.Decimal(str(result["agentDurationMs"])) for result in results
    ])
    efficiency = efficiency_metrics(runs=count, solved=solved, input_tokens=input_tokens,
                                    cached_tokens=cached_tokens, output_tokens=output_tokens, cost=cost,
                                    tool_calls=tool_calls, model_calls=model_calls,
                                    wall_clock_ms=wall_clock_ms,
                                    input_reported_runs=input_reported,
                                    cached_reported_runs=cached_reported, output_reported_runs=output_reported,
                                    cost_reported_runs=cost_reported,
                                    model_calls_reported_runs=model_calls_reported)
    return {
        "runs": count,
        "productCompletedRuns": sum(result["productCompleted"] is True for result in results),
        "unverifiedCompletions": unverified_completion_outcomes(results),
        "verifiedSuccesses": solved,
        "successEvidenceUnverified": sum(r.get("successEvidenceUnverified") is True for r in results),
        "verifiedSuccessRate": solved / count,
        "meanAgentDurationMs": sum(result["agentDurationMs"] for result in results) / count,
        "meanDurationMs": sum(result["durationMs"] for result in results) / count,
        "inputTokens": input_tokens,
        "cachedInputTokens": cached_tokens,
        "outputTokens": output_tokens,
        "reasoningTokens": sum(usage["reasoningTokens"] for usage in usages),
        "cost": format(cost, "f"),
        "completeUsageRuns": sum(usage["complete"] is True for usage in usages),
        "inputTokensReportedRuns": input_reported,
        "cachedInputTokensReportedRuns": cached_reported,
        "outputTokensReportedRuns": output_reported,
        "reasoningTokensReportedRuns": sum(
            usage["reasoningTokensReported"] is True for usage in usages
        ),
        "costReportedRuns": cost_reported,
        "toolCalls": tool_calls,
        "modelCalls": model_calls,
        "modelCallsReportedRuns": model_calls_reported,
        "toolCallsByName": tool_calls_by_name,
        "contentFreeToolInputReuse": aggregate_content_free_tool_input_reuse(results),
        "contentFreePhaseAttribution": aggregate_content_free_phase_attribution(results),
        "contentFreeTiming": aggregate_content_free_timing(results),
        "providerPerformance": aggregate_provider_performance(results),
        "failedToolCalls": sum(result["metrics"]["failedToolCalls"] for result in results),
        "unknownOperations": sum(result["metrics"]["unknownOperations"] for result in results),
        "manualInterventions": sum(result["metrics"]["manualInterventions"] for result in results),
        "changedFiles": sum(len(result["change"]["paths"]) for result in results),
        "addedLines": sum(result["change"]["lineChanges"]["added"] for result in results),
        "deletedLines": sum(result["change"]["lineChanges"]["deleted"] for result in results),
        "efficiency": efficiency,
    }


def aggregate_tool_calls_by_name(results: list[dict[str, Any]]) -> dict[str, int]:
    aggregate: dict[str, int] = {}
    for result in results:
        metrics = result.get("metrics")
        breakdown = metrics.get("toolCallsByName") if isinstance(metrics, dict) else None
        if not isinstance(breakdown, dict) or any(
            not isinstance(name, str) or not name or len(name) > 128
            or type(count) is not int or count < 0
            for name, count in breakdown.items()
        ):
            raise BenchError("result has malformed Tool-call attribution")
        if sum(breakdown.values()) != metrics.get("toolCalls"):
            raise BenchError("Tool-call attribution disagrees with the total")
        for name, count in breakdown.items():
            aggregate[name] = aggregate.get(name, 0) + count
    return dict(sorted(aggregate.items()))


def aggregate_content_free_tool_input_reuse(results: list[dict[str, Any]]) -> dict[str, Any]:
    """Aggregate only run-local equality counts; fingerprints never cross run boundaries."""
    aggregate = {
        "scheme": "run-local-tool-input-hmac-sha256-v1",
        "runs": len(results),
        "reportedRuns": 0,
        "completeRuns": 0,
        "toolCalls": 0,
        "reportedToolCalls": 0,
        "distinctInputs": 0,
        "exactRepeatCalls": 0,
        "exactRepeatAfterSuccessCalls": 0,
        "exactRepeatCallsByName": {},
        "exactRepeatAfterSuccessCallsByName": {},
    }
    for result in results:
        metrics = result.get("metrics")
        reuse = metrics.get("contentFreeToolInputReuse") if isinstance(metrics, dict) else None
        if reuse is None:
            continue
        if not isinstance(reuse, dict) or reuse.get("scheme") != aggregate["scheme"]:
            raise BenchError("result has malformed content-free Tool input reuse evidence")
        for field in (
            "toolCalls", "reportedToolCalls", "distinctInputs",
            "exactRepeatCalls", "exactRepeatAfterSuccessCalls",
        ):
            value = reuse.get(field)
            if type(value) is not int or value < 0:
                raise BenchError("content-free Tool input reuse has invalid counts")
        if type(reuse.get("complete")) is not bool or (
            reuse["reportedToolCalls"] > reuse["toolCalls"]
            or reuse["distinctInputs"] > reuse["reportedToolCalls"]
            or reuse["exactRepeatCalls"] > reuse["reportedToolCalls"]
            or reuse["exactRepeatAfterSuccessCalls"] > reuse["exactRepeatCalls"]
            or reuse["complete"] != (reuse["reportedToolCalls"] == reuse["toolCalls"])
        ):
            raise BenchError("content-free Tool input reuse has inconsistent totals")
        aggregate["reportedRuns"] += 1
        aggregate["completeRuns"] += reuse["complete"] is True
        for field in (
            "toolCalls", "reportedToolCalls", "distinctInputs",
            "exactRepeatCalls", "exactRepeatAfterSuccessCalls",
        ):
            aggregate[field] += reuse[field]
        for field in ("exactRepeatCallsByName", "exactRepeatAfterSuccessCallsByName"):
            breakdown = reuse.get(field)
            if not isinstance(breakdown, dict) or any(
                not isinstance(name, str) or not name or len(name) > 128
                or type(count) is not int or count < 0
                for name, count in breakdown.items()
            ):
                raise BenchError("content-free Tool input reuse has malformed Tool attribution")
            target = aggregate[field]
            for name, count in breakdown.items():
                target[name] = target.get(name, 0) + count
    aggregate["exactRepeatCallsByName"] = dict(sorted(aggregate["exactRepeatCallsByName"].items()))
    aggregate["exactRepeatAfterSuccessCallsByName"] = dict(
        sorted(aggregate["exactRepeatAfterSuccessCallsByName"].items())
    )
    return aggregate


def nearest_rank(values: list[int], percentile: int) -> int | None:
    if not values:
        return None
    if type(percentile) is not int or not 1 <= percentile <= 100:
        raise BenchError("timing percentile must be an integer in [1, 100]")
    ordered = sorted(values)
    rank = (percentile * len(ordered) + 99) // 100
    return ordered[rank - 1]


def aggregate_content_free_timing(results: list[dict[str, Any]]) -> dict[str, Any]:
    """Aggregate only available content-free monotonic milestones."""
    fields = (
        "firstModelOutputMs",
        "firstModelResponseMs",
        "firstToolStartedMs",
        "firstSuccessfulMutationMs",
        "admittedVerificationMs",
        "runtimeTerminalMs",
        "postAdmissionWasteMs",
        "toolExecutionWallMs",
        "parallelToolSavedMs",
        "agentNonToolWallMs",
    )
    values_by_field: dict[str, list[int]] = {field: [] for field in fields}
    complete_runs = 0
    tool_complete_runs = 0
    maximum_concurrency = 0
    parallel_tool_benefit_runs = 0
    parallel_tool_saved_total_ms = 0
    for result in results:
        metrics = result.get("metrics")
        timing = metrics.get("contentFreeTiming") if isinstance(metrics, dict) else None
        if timing is None:
            continue
        if (
            not isinstance(timing, dict)
            or timing.get("scheme") != "monotonic-agent-milestones-v1"
            or type(timing.get("clockComplete")) is not bool
        ):
            raise BenchError("result has malformed content-free timing")
        if timing["clockComplete"] is not True:
            if any(timing.get(field) is not None for field in fields):
                raise BenchError("incomplete content-free timing retains milestones")
            continue
        complete_runs += 1
        for field in fields:
            value = timing.get(field)
            if value is not None and (type(value) is not int or value < 0):
                raise BenchError("content-free timing has an invalid milestone")
            if value is not None:
                values_by_field[field].append(value)
        runtime_terminal = timing.get("runtimeTerminalMs")
        first_output = timing.get("firstModelOutputMs")
        first_response = timing.get("firstModelResponseMs")
        first_mutation = timing.get("firstSuccessfulMutationMs")
        admitted = timing.get("admittedVerificationMs")
        post_admission = timing.get("postAdmissionWasteMs")
        if type(runtime_terminal) is not int:
            raise BenchError("complete content-free timing lacks a runtime terminal")
        if any(
            value is not None and value > runtime_terminal
            for value in (first_output, first_response, first_mutation, admitted)
        ):
            raise BenchError("content-free timing milestone follows its runtime terminal")
        if first_output is not None and first_response is not None \
                and first_output > first_response:
            raise BenchError("content-free timing output follows its completed model response")
        if first_response is not None and first_mutation is not None \
                and first_response > first_mutation:
            raise BenchError("content-free timing mutation precedes its first model response")
        if first_mutation is not None and admitted is not None and first_mutation > admitted:
            raise BenchError("content-free timing verification precedes its first mutation")
        if (admitted is None) != (post_admission is None) or (
            admitted is not None and post_admission != runtime_terminal - admitted
        ):
            raise BenchError("content-free timing has inconsistent post-admission waste")
        tool_complete = timing.get("toolTimingComplete", False)
        if type(tool_complete) is not bool:
            raise BenchError("content-free timing has invalid Tool timing completeness")
        tool_values = tuple(timing.get(field) for field in (
            "toolExecutionWallMs", "parallelToolSavedMs", "maxConcurrentTools",
            "agentNonToolWallMs",
        ))
        if not tool_complete:
            if any(value is not None for value in tool_values):
                raise BenchError("incomplete Tool timing retains aggregate facts")
        elif any(type(value) is not int or value < 0 for value in tool_values):
            raise BenchError("complete Tool timing has invalid aggregate facts")
        else:
            tool_wall, parallel_saved, concurrent, non_tool = tool_values
            if tool_wall + non_tool != runtime_terminal or parallel_saved < 0:
                raise BenchError("Tool timing does not partition the runtime terminal")
            tool_complete_runs += 1
            maximum_concurrency = max(maximum_concurrency, concurrent)
            if parallel_saved > 0:
                parallel_tool_benefit_runs += 1
            parallel_tool_saved_total_ms += parallel_saved

    aggregate: dict[str, Any] = {
        "scheme": "monotonic-agent-milestones-v1",
        "runs": len(results),
        "clockCompleteRuns": complete_runs,
        "toolTimingCompleteRuns": tool_complete_runs,
        "maxConcurrentToolsObserved": maximum_concurrency if tool_complete_runs else None,
        "parallelToolBenefitRuns": parallel_tool_benefit_runs if tool_complete_runs else None,
        "parallelToolSavedTotalMs": parallel_tool_saved_total_ms if tool_complete_runs else None,
    }
    for field in fields:
        prefix = field.removesuffix("Ms")
        values = values_by_field[field]
        aggregate[f"{prefix}AvailableRuns"] = len(values)
        aggregate[f"{prefix}P50Ms"] = nearest_rank(values, 50)
        aggregate[f"{prefix}P95Ms"] = nearest_rank(values, 95)
    return aggregate


def aggregate_provider_performance(results: list[dict[str, Any]]) -> dict[str, Any]:
    reported: list[dict[str, Any]] = []
    for result in results:
        metrics = result.get("metrics")
        value = metrics.get("providerPerformance") if isinstance(metrics, dict) else None
        if value is None:
            continue
        validate_provider_performance(value, "result")
        if value["reported"] is True:
            reported.append(value)
    first_event = [value["firstEventP95Ms"] for value in reported
                   if value["firstEventP95Ms"] is not None]
    completion = [value["completionP95Ms"] for value in reported
                  if value["completionP95Ms"] is not None]
    return {
        "runs": len(results),
        "reportedRuns": len(reported),
        "retryFreeRuns": sum(value["retryScheduledAttempts"] == 0 for value in reported),
        "runsWithScheduledRetries": sum(value["retryScheduledAttempts"] > 0 for value in reported),
        "runsWithRetries": sum(value["retryAttempts"] > 0 for value in reported),
        "retryAttempts": sum(value["retryAttempts"] for value in reported),
        "retryScheduledAttempts": sum(value["retryScheduledAttempts"] for value in reported),
        "retryBackoffMs": sum(value["retryBackoffMs"] for value in reported),
        "retryFailureCodes": sorted({code for value in reported
                                     for code in value["retryFailureCodes"]}),
        "firstEventP95ReportedRuns": len(first_event),
        "maximumFirstEventP95Ms": max(first_event, default=None),
        "completionP95ReportedRuns": len(completion),
        "maximumCompletionP95Ms": max(completion, default=None),
    }


def normalize_content_free_phase_attribution(value: dict[str, Any]) -> dict[str, Any]:
    """Upgrade the apply_patch-only v1 attribution without reading retained content."""
    if value.get("scheme") == "successful-mutation-then-admitted-verification-v2":
        return value
    if value.get("scheme") != "successful-apply-patch-then-admitted-verification-v1":
        raise BenchError("result has malformed content-free phase attribution")
    phases = value.get("phases")
    if not isinstance(phases, dict):
        raise BenchError("result has malformed content-free phase attribution")
    patch_sequence = value.get("firstSuccessfulApplyPatchSequence")
    return {
        "scheme": "successful-mutation-then-admitted-verification-v2",
        "contentRetained": value.get("contentRetained"),
        "firstSuccessfulMutationSequence": patch_sequence,
        "firstSuccessfulMutationTool": "apply_patch" if patch_sequence is not None else None,
        "admittedVerificationAvailable": value.get("admittedVerificationAvailable"),
        "admittedVerificationToolFinishedSequence": value.get(
            "admittedVerificationToolFinishedSequence",
        ),
        "retainedVerificationAttemptToolFinishedSequences": value.get(
            "retainedVerificationAttemptToolFinishedSequences",
        ),
        "successfulCommandsAfterMutationBeforeAdmittedVerification": value.get(
            "successfulCommandsAfterPatchBeforeAdmittedVerification",
        ),
        "retainedVerificationAttemptsAfterMutationBeforeAdmittedVerification": value.get(
            "retainedVerificationAttemptsAfterPatchBeforeAdmittedVerification",
        ),
        "otherSuccessfulCommandsAfterMutationBeforeAdmittedVerification": value.get(
            "otherSuccessfulCommandsAfterPatchBeforeAdmittedVerification",
        ),
        "phases": {
            "beforeSuccessfulMutation": phases.get("beforeSuccessfulApplyPatch"),
            "afterSuccessfulMutationBeforeAdmittedVerification": phases.get(
                "afterSuccessfulApplyPatchBeforeAdmittedVerification",
            ),
            "afterAdmittedVerification": phases.get("afterAdmittedVerification"),
        },
    }


def aggregate_content_free_phase_attribution(
    results: list[dict[str, Any]],
) -> dict[str, Any] | None:
    values = [result.get("metrics", {}).get("contentFreePhaseAttribution") for result in results]
    if not values or all(value is None for value in values):
        return None
    if any(not isinstance(value, dict) for value in values):
        raise BenchError("phase attribution is missing from part of the result set")
    values = [normalize_content_free_phase_attribution(value) for value in values]
    phase_names = (
        "beforeSuccessfulMutation",
        "afterSuccessfulMutationBeforeAdmittedVerification",
        "afterAdmittedVerification",
    )
    aggregate_phases = {
        name: {
            "runsWithResponses": 0,
            "responses": 0,
            "inputTokens": 0,
            "outputTokens": 0,
            "inputTokensReportedRuns": 0,
            "outputTokensReportedRuns": 0,
        }
        for name in phase_names
    }
    mutation_boundaries = 0
    verification_available = 0
    verification_boundaries = 0
    retained_verification_attempts = 0
    commands_before_admitted_verification = 0
    verification_attempts_before_admitted = 0
    other_commands_before_admitted = 0
    for value in values:
        assert isinstance(value, dict)
        if value.get("scheme") != "successful-mutation-then-admitted-verification-v2" \
                or value.get("contentRetained") is not False:
            raise BenchError("result has malformed content-free phase attribution")
        mutation_sequence = value.get("firstSuccessfulMutationSequence")
        mutation_tool = value.get("firstSuccessfulMutationTool")
        available = value.get("admittedVerificationAvailable")
        verification_sequence = value.get("admittedVerificationToolFinishedSequence")
        if mutation_sequence is not None and (
            type(mutation_sequence) is not int or mutation_sequence <= 0
        ):
            raise BenchError("phase attribution has an invalid mutation boundary")
        if (mutation_sequence is None) != (mutation_tool is None) or (
            mutation_tool is not None
            and mutation_tool not in {"apply_patch", "edit_file", "write_file"}
        ):
            raise BenchError("phase attribution has an invalid mutation Tool")
        if type(available) is not bool:
            raise BenchError("phase attribution has invalid verification availability")
        if verification_sequence is not None and (
            type(verification_sequence) is not int or verification_sequence <= 0
        ):
            raise BenchError("phase attribution has an invalid verification boundary")
        if verification_sequence is not None and (
            not available or mutation_sequence is None or verification_sequence <= mutation_sequence
        ):
            raise BenchError("phase attribution verification boundary does not follow its mutation boundary")
        attempt_sequences = value.get("retainedVerificationAttemptToolFinishedSequences")
        successful_commands = value.get(
            "successfulCommandsAfterMutationBeforeAdmittedVerification",
        )
        verification_attempts = value.get(
            "retainedVerificationAttemptsAfterMutationBeforeAdmittedVerification",
        )
        other_commands = value.get(
            "otherSuccessfulCommandsAfterMutationBeforeAdmittedVerification",
        )
        if (
            not isinstance(attempt_sequences, list)
            or any(type(sequence) is not int or sequence <= 0 for sequence in attempt_sequences)
            or attempt_sequences != sorted(set(attempt_sequences))
            or any(type(count) is not int or count < 0 for count in (
                successful_commands, verification_attempts, other_commands,
            ))
            or verification_attempts + other_commands != successful_commands
            or verification_attempts > len(attempt_sequences)
            or (verification_sequence is not None and verification_sequence not in attempt_sequences)
        ):
            raise BenchError("phase attribution has malformed verification-detour facts")
        mutation_boundaries += mutation_sequence is not None
        verification_available += available
        verification_boundaries += verification_sequence is not None
        retained_verification_attempts += len(attempt_sequences)
        commands_before_admitted_verification += successful_commands
        verification_attempts_before_admitted += verification_attempts
        other_commands_before_admitted += other_commands
        phases = value.get("phases")
        if not isinstance(phases, dict) or set(phases) != set(phase_names):
            raise BenchError("phase attribution has an invalid phase set")
        for name in phase_names:
            phase = phases[name]
            if (
                not isinstance(phase, dict)
                or any(type(phase.get(field)) is not int or phase[field] < 0
                       for field in ("responses", "inputTokens", "outputTokens"))
                or any(type(phase.get(field)) is not bool
                       for field in ("inputTokensReported", "outputTokensReported"))
                or (phase["responses"] == 0 and (
                    phase["inputTokens"] != 0 or phase["outputTokens"] != 0
                    or phase["inputTokensReported"] is not False
                    or phase["outputTokensReported"] is not False
                ))
            ):
                raise BenchError("phase attribution has malformed response usage")
            target = aggregate_phases[name]
            target["runsWithResponses"] += phase["responses"] > 0
            target["responses"] += phase["responses"]
            target["inputTokens"] += phase["inputTokens"]
            target["outputTokens"] += phase["outputTokens"]
            target["inputTokensReportedRuns"] += phase["inputTokensReported"] is True
            target["outputTokensReportedRuns"] += phase["outputTokensReported"] is True
    return {
        "scheme": "successful-mutation-then-admitted-verification-v2",
        "contentRetained": False,
        "runs": len(values),
        "runsWithSuccessfulMutationBoundary": mutation_boundaries,
        "runsWithAdmittedVerificationAvailable": verification_available,
        "runsWithAdmittedVerificationBoundary": verification_boundaries,
        "retainedVerificationAttempts": retained_verification_attempts,
        "successfulCommandsAfterMutationBeforeAdmittedVerification":
            commands_before_admitted_verification,
        "retainedVerificationAttemptsAfterMutationBeforeAdmittedVerification":
            verification_attempts_before_admitted,
        "otherSuccessfulCommandsAfterMutationBeforeAdmittedVerification":
            other_commands_before_admitted,
        "phases": aggregate_phases,
    }


def verification_detour_screen(
    results: list[dict[str, Any]], minimum_distinct_tasks: int = 2,
) -> dict[str, Any]:
    """Screen content-free Product evidence before designing another paid ablation."""
    if type(minimum_distinct_tasks) is not int or minimum_distinct_tasks < 2:
        raise BenchError("verification-detour screen requires at least two distinct tasks")
    if not results:
        raise BenchError("verification-detour screen requires at least one result")

    tasks: list[dict[str, Any]] = []
    seen_task_ids: set[str] = set()
    repeated_fact_tasks = 0
    for result in results:
        corpus = result.get("corpus")
        corpus_task_id = corpus.get("taskId") if isinstance(corpus, dict) else None
        top_level_task_id = result.get("taskId")
        if (
            isinstance(corpus_task_id, str)
            and corpus_task_id
            and isinstance(top_level_task_id, str)
            and top_level_task_id
            and corpus_task_id != top_level_task_id
        ):
            raise BenchError("verification-detour result has conflicting task identities")
        task_id = corpus_task_id or top_level_task_id
        if not isinstance(task_id, str) or not task_id:
            raise BenchError("verification-detour result is missing its task identity")
        if task_id in seen_task_ids:
            raise BenchError(f"verification-detour screen received duplicate task: {task_id}")
        seen_task_ids.add(task_id)

        # Reuse the closed attribution validator rather than accepting a looser
        # diagnostic-only schema here.
        aggregate_value = aggregate_content_free_phase_attribution([result])
        if not isinstance(aggregate_value, dict):
            raise BenchError(f"verification-detour attribution is unavailable for {task_id}")
        raw = normalize_content_free_phase_attribution(
            result["metrics"]["contentFreePhaseAttribution"],
        )
        mutation_sequence = raw["firstSuccessfulMutationSequence"]
        verification_sequence = raw["admittedVerificationToolFinishedSequence"]
        other_commands = raw["otherSuccessfulCommandsAfterMutationBeforeAdmittedVerification"]
        repeated_fact = (
            mutation_sequence is not None
            and verification_sequence is not None
            and other_commands > 0
        )
        repeated_fact_tasks += repeated_fact

        phases = raw["phases"]
        input_complete = all(
            phase["responses"] == 0 or phase["inputTokensReported"] is True
            for phase in phases.values()
        )
        total_input = sum(phase["inputTokens"] for phase in phases.values())
        middle_input = phases["afterSuccessfulMutationBeforeAdmittedVerification"]["inputTokens"]
        middle_share = None
        if input_complete and total_input > 0:
            middle_share = format(
                decimal.Decimal(middle_input) / decimal.Decimal(total_input), ".6f",
            )
        tasks.append({
            "taskId": task_id,
            "successfulMutationBoundary": mutation_sequence is not None,
            "firstSuccessfulMutationTool": raw["firstSuccessfulMutationTool"],
            "admittedVerificationBoundary": verification_sequence is not None,
            "retainedVerificationAttemptsBeforeAdmission": raw[
                "retainedVerificationAttemptsAfterMutationBeforeAdmittedVerification"
            ],
            "otherSuccessfulCommandsBeforeAdmission": other_commands,
            "mutationToAdmissionInputShare": middle_share,
            "repeatedDetourFact": repeated_fact,
        })

    repeated = repeated_fact_tasks >= minimum_distinct_tasks
    return {
        "schemaVersion": 1,
        "kind": "compileflow.verification-detour-screen",
        "scheme": "successful-mutation-then-admitted-verification-v2",
        "contentRetained": False,
        "minimumDistinctTasks": minimum_distinct_tasks,
        "distinctTasks": len(tasks),
        "tasksWithOtherSuccessfulCommandsBeforeAdmission": repeated_fact_tasks,
        "crossTaskDetourObserved": repeated,
        "singleVariableCandidateDesignAllowed": repeated,
        "productCapabilityPromotionAllowed": False,
        "paidHeldOutAllowed": False,
        "decision": (
            "Repeated cross-task verification detour observed; inspect local raw traces to freeze one "
            "Product-owned variable before any paid ablation. Content-free evidence alone cannot select "
            "or promote a capability."
            if repeated else
            "Cross-task repetition is not established; retain the current Product surface and do not "
            "spend another Provider run on a scratch or verification-routing candidate."
        ),
        "tasks": tasks,
    }


def write_new_report(path: str, encoded: bytes, label: str) -> None:
    requested = Path(path)
    # Resolve the parent only; the final entry must be claimed without following links.
    output = requested.parent.resolve() / requested.name
    if output.exists() or output.is_symlink():
        raise BenchError(f"{label} output already exists; refusing overwrite: {output}")
    try:
        output.parent.mkdir(parents=True, exist_ok=True)
        with output.open("xb") as report:
            report.write(encoded)
    except OSError as error:
        raise BenchError(f"{label} output could not be created: {output}: {error}") from error


def screen_verification_detour(args: argparse.Namespace) -> int:
    results = collect_results(Path(args.results).resolve())
    report = verification_detour_screen(list(results.values()), args.minimum_distinct_tasks)
    encoded = canonical_json(report) + b"\n"
    if args.output:
        write_new_report(args.output, encoded, "screen")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


def collection_experiment(
    results: dict[str, dict[str, Any]], label: str,
) -> dict[str, str] | None:
    experiments = {
        json.dumps(result.get("harness", {}).get("experiment"), sort_keys=True)
        for result in results.values()
    }
    if len(experiments) != 1:
        raise BenchError(f"{label} results contain more than one experiment arm")
    value = json.loads(next(iter(experiments)))
    if value is None:
        return None
    if (
        not isinstance(value, dict)
        or set(value) != {"id", "variable", "arm"}
        or any(not isinstance(value[key], str) or not value[key] for key in value)
        or value["variable"] not in EXPERIMENT_VARIABLES
    ):
        raise BenchError(f"{label} results contain malformed experiment metadata")
    return value


def index_comparison_track(
    results: dict[str, dict[str, Any]], track: str, label: str,
) -> dict[str, dict[str, Any]]:
    if track not in COMPARISON_TRACKS:
        raise BenchError(f"unsupported comparison track: {track}")
    if track == "same-model":
        return results
    indexed: dict[str, dict[str, Any]] = {}
    for result in results.values():
        pairing_input = dict(result["comparisonInput"])
        for field in CONFIGURATION_PAIRING_FIELDS:
            if not isinstance(pairing_input.get(field), str) or not pairing_input[field].strip():
                raise BenchError(f"{label}: recommended-config requires explicit {field}")
            del pairing_input[field]
        fingerprint = sha256_bytes(canonical_json(pairing_input))
        if fingerprint in indexed:
            raise BenchError(
                f"{label}: multiple configurations for the same task/trial; "
                "retain separate scheduled trials instead of selecting a result"
            )
        indexed[fingerprint] = result
    return indexed


def compare_results(args: argparse.Namespace) -> int:
    track = getattr(args, "track", "same-model")
    baseline = index_comparison_track(
        collect_results(Path(args.baseline).resolve()), track, "baseline",
    )
    candidate = index_comparison_track(
        collect_results(Path(args.candidate).resolve()), track, "candidate",
    )
    missing_candidate = sorted(baseline.keys() - candidate.keys())
    missing_baseline = sorted(candidate.keys() - baseline.keys())
    if missing_candidate or missing_baseline:
        raise BenchError(
            f"unpaired results: missing candidate={len(missing_candidate)}, missing baseline={len(missing_baseline)}"
        )
    baseline_experiment = collection_experiment(baseline, "baseline")
    candidate_experiment = collection_experiment(candidate, "candidate")
    if track == "recommended-config" and (baseline_experiment is not None or candidate_experiment is not None):
        raise BenchError("single-variable experiments require the same-model comparison track")
    if (baseline_experiment is None) != (candidate_experiment is None):
        raise BenchError("baseline and candidate must both declare an experiment or neither may")
    experiment = None
    if baseline_experiment is not None and candidate_experiment is not None:
        if (
            baseline_experiment["id"] != candidate_experiment["id"]
            or baseline_experiment["variable"] != candidate_experiment["variable"]
        ):
            raise BenchError("paired experiment id and variable must match")
        if baseline_experiment["arm"] == candidate_experiment["arm"]:
            raise BenchError("paired experiment arms must be distinct")
        experiment = {
            "id": baseline_experiment["id"],
            "variable": baseline_experiment["variable"],
            "baselineArm": baseline_experiment["arm"],
            "candidateArm": candidate_experiment["arm"],
        }
    fingerprints = sorted(baseline)
    baseline_aggregate = aggregate([baseline[key] for key in fingerprints])
    candidate_aggregate = aggregate([candidate[key] for key in fingerprints])
    numeric_keys = [key for key, value in baseline_aggregate.items() if isinstance(value, (int, float))]
    differences = {
        key: candidate_aggregate[key] - baseline_aggregate[key] for key in numeric_keys
    }
    differences["unverifiedCompletions"] = {
        key: candidate_aggregate["unverifiedCompletions"][key] - value
        for key, value in baseline_aggregate["unverifiedCompletions"].items()
    }
    differences["cost"] = decimal_difference(
        baseline_aggregate["cost"], candidate_aggregate["cost"],
    )
    differences["efficiency"] = {
        key: decimal_difference(baseline_aggregate["efficiency"][key], value)
        for key, value in candidate_aggregate["efficiency"].items()
    }
    report = {
        "schemaVersion": 1,
        "generatedAt": utc_now(),
        "pairedRuns": len(fingerprints),
        "comparisonTrack": track,
        "interpretation": (
            "SYSTEM_CONFIGURATION_COMPARISON" if track == "recommended-config"
            else "SAME_MODEL_HARNESS_COMPARISON"
        ),
        "relaxedPairingFields": list(CONFIGURATION_PAIRING_FIELDS) if track == "recommended-config" else [],
        "causalAttributionAllowed": False,
        "capabilityPromotionAllowed": False,
        "baseline": baseline_aggregate,
        "candidate": candidate_aggregate,
        "candidateMinusBaseline": differences,
        "pairs": [
            {
                "comparisonFingerprint": key,
                "baselineComparisonFingerprint": baseline[key]["comparisonFingerprint"],
                "candidateComparisonFingerprint": candidate[key]["comparisonFingerprint"],
                "baselineTrajectorySha256": baseline[key].get("trajectory", {}).get("sha256"),
                "candidateTrajectorySha256": candidate[key].get("trajectory", {}).get("sha256"),
                "configurationDifferences": {
                    field: {
                        "baseline": baseline[key]["comparisonInput"][field],
                        "candidate": candidate[key]["comparisonInput"][field],
                    }
                    for field in CONFIGURATION_PAIRING_FIELDS
                    if baseline[key]["comparisonInput"].get(field) != candidate[key]["comparisonInput"].get(field)
                },
                "taskId": baseline[key]["corpus"]["taskId"],
                "baselineHarness": baseline[key]["harness"],
                "candidateHarness": candidate[key]["harness"],
                "baselineSuccess": baseline[key]["verifiedTaskSuccess"],
                "candidateSuccess": candidate[key]["verifiedTaskSuccess"],
                "baselineProductCompleted": baseline[key]["productCompleted"],
                "candidateProductCompleted": candidate[key]["productCompleted"],
            }
            for key in fingerprints
        ],
    }
    if experiment is not None:
        report["experiment"] = experiment
    encoded = canonical_json(report) + b"\n"
    if args.output:
        write_new_report(args.output, encoded, "comparison")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


def parse_arguments() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Longo Code HarnessBench v1")
    subparsers = parser.add_subparsers(dest="command", required=True)
    validate = subparsers.add_parser("validate", help="validate a frozen corpus manifest and fixtures")
    validate.add_argument("--manifest", required=True)
    hash_fixture = subparsers.add_parser("hash-fixture", help="print the canonical fixture tree digest")
    hash_fixture.add_argument("--path", required=True)
    run = subparsers.add_parser("run", help="run one task through an exact-argv harness adapter")
    run.add_argument("--manifest", required=True)
    run.add_argument("--task", required=True)
    run.add_argument("--output", required=True)
    run.add_argument("--harness", required=True)
    run.add_argument("--harness-revision", required=True)
    run.add_argument("--variant", required=True)
    run.add_argument("--experiment-id")
    run.add_argument("--experiment-variable")
    run.add_argument("--experiment-arm")
    run.add_argument("--model", required=True)
    run.add_argument("--provider-fingerprint", required=True)
    run.add_argument("--seed", type=int, default=0)
    run.add_argument("--execution-profile", required=True)
    run.add_argument("--network-policy", required=True)
    run.add_argument("--toolchain-fingerprint", required=True)
    run.add_argument("--allow-env", action="append", default=[])
    run.add_argument("--adapter-argv", required=True)
    run.add_argument("--input-guard-lock")
    run.add_argument("--expected-input-guard-sha256")
    compare = subparsers.add_parser("compare", help="compare retained results under an explicit pairing track")
    compare.add_argument("--track", choices=COMPARISON_TRACKS, default="same-model")
    compare.add_argument("--baseline", required=True)
    compare.add_argument("--candidate", required=True)
    compare.add_argument("--output")
    detour = subparsers.add_parser(
        "screen-verification-detour",
        help="require cross-task content-free evidence before designing a paid Product ablation",
    )
    detour.add_argument("--results", required=True)
    detour.add_argument("--minimum-distinct-tasks", type=int, default=2)
    detour.add_argument("--output")
    return parser.parse_args()


def main() -> int:
    args = parse_arguments()
    if args.command == "validate":
        manifest, _ = load_manifest(Path(args.manifest).resolve())
        print(f"HarnessBench manifest verified: corpus={manifest['corpusId']} tasks={len(manifest['tasks'])}")
        return 0
    if args.command == "hash-fixture":
        digest, files, total = tree_snapshot(Path(args.path).resolve())
        print(json.dumps({"treeSha256": digest, "files": len(files), "bytes": total}, sort_keys=True))
        return 0
    if args.command == "run":
        return run_benchmark(args)
    if args.command == "compare":
        return compare_results(args)
    if args.command == "screen-verification-detour":
        return screen_verification_detour(args)
    raise BenchError(f"unsupported command: {args.command}")


if __name__ == "__main__":
    try:
        sys.exit(main())
    except BenchError as error:
        print(f"HarnessBench error: {error}", file=sys.stderr)
        sys.exit(2)
