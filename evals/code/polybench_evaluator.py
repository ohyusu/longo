#!/usr/bin/env python3
"""Evaluate one frozen SWE-PolyBench Java patch in its digest-pinned task image."""

from __future__ import annotations

import argparse
import base64
from collections import Counter
import datetime as dt
import decimal
import hashlib
import json
import os
import re
import stat
import subprocess
import sys
import tempfile
import threading
import time
import uuid
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any

from process_lifecycle import (
    ProcessLifecycleError, await_process_completion, require_process_groups, source_revision,
    start_process_readers,
)
from polybench_hydration_artifact import (
    HydrationArtifactError,
    load_hydrated_maven_cache,
)


JSON_LIMIT = 8 * 1024 * 1024
PATCH_LIMIT = 8 * 1024 * 1024
COMMAND_OUTPUT_LIMIT = 2 * 1024 * 1024
XML_FILE_LIMIT = 4 * 1024 * 1024
XML_TOTAL_LIMIT = 32 * 1024 * 1024
XML_FILE_COUNT_LIMIT = 4096
JAVAC_ERROR = re.compile(
    r"\.java:\d{1,10}:(?:\d{1,10}:)?\s*(?:(?:error|错误|錯誤|エラー)\s*[:：]|compiler\.err\.)",
    re.IGNORECASE,
)
MAVEN_COMPILER_FAILURE = re.compile(
    r"^\s*\[ERROR\]\s+(?:COMPILATION (?:ERROR|FAILURE)\b|"
    r"Failed to execute goal \S*maven-compiler-plugin:\S+.*\bcompilation (?:error|failure)\b)",
    re.IGNORECASE,
)
SUREFIRE_REPORT_FIND = 'find /testbed -path "*/target/surefire-reports/TEST-*.xml"'
SUREFIRE_REPORT_CLEANUP = SUREFIRE_REPORT_FIND + " -delete; "
SUREFIRE_REPORT_DISPLAY = SUREFIRE_REPORT_FIND + ' | while read -r file; do cat "$file"; done'
ANSI_COLOR = re.compile(r"\x1b\[[0-9;]*m")
TASK_ID = re.compile(r"[a-z0-9_.-]+__[a-z0-9_.-]+-[0-9]+")
HEX_40 = re.compile(r"[0-9a-f]{40}")
HEX_64 = re.compile(r"[0-9a-f]{64}")
IMAGE = re.compile(
    r"ghcr\.io/timesler/swe-polybench\.eval\.x86_64\."
    r"[a-z0-9_.-]+@sha256:[0-9a-f]{64}"
)
UPSTREAM_DATASET = "AmazonScience/SWE-PolyBench_Verified"
UPSTREAM_DATASET_URL = (
    "https://huggingface.co/datasets/AmazonScience/"
    "SWE-PolyBench_Verified/resolve/main/test.csv"
)
UPSTREAM_EVALUATOR = "https://github.com/amazon-science/SWE-PolyBench"
UPSTREAM_EVALUATOR_REVISION = "9c836c5d7f3cb991934132b77d29e6941d912a07"
UPSTREAM_REGISTRY_PREFIX = "ghcr.io/timesler/swe-polybench.eval.x86_64."
CPU_LIMIT = re.compile(r"(?:0\.[0-9]+|[1-9][0-9]*(?:\.[0-9]+)?)")
MEMORY_LIMIT = re.compile(r"([1-9][0-9]*)([kKmMgG]?)")
PROVIDER_ENVIRONMENT = re.compile(
    r"(?:^|_)(?:API_?KEY|ACCESS_?TOKEN|AUTH_?TOKEN|SECRET|CREDENTIALS?)(?:$|_)",
    re.IGNORECASE,
)
CONTROL_ENVIRONMENT = {
    "PATH",
    "LANG",
    "LC_ALL",
    "HOME",
    "DOCKER_HOST",
    "DOCKER_CONTEXT",
    "DOCKER_CONFIG",
    "DOCKER_CERT_PATH",
    "DOCKER_TLS_VERIFY",
    "CONTAINER_HOST",
    "CONTAINER_CONNECTION",
    "CONTAINER_SSHKEY",
    "SSH_AUTH_SOCK",
    "XDG_RUNTIME_DIR",
    # Synthetic runtime controls used only by the checked-in conformance gate.
    "LONGO_FAKE_OCI_ROOT",
    "LONGO_FAKE_OCI_MODE",
    "LONGO_FAKE_OCI_BASE_COMMIT",
    "LONGO_FAKE_OCI_WORKSPACE_SOURCE",
}
FROZEN_MAVEN_SETTINGS = b"""<?xml version="1.0" encoding="UTF-8"?>
<settings xmlns="http://maven.apache.org/SETTINGS/1.2.0"
          xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
          xsi:schemaLocation="http://maven.apache.org/SETTINGS/1.2.0 https://maven.apache.org/xsd/settings-1.2.0.xsd">
  <profiles>
    <profile>
      <id>compileflow-frozen-cache</id>
      <repositories>
        <repository>
          <id>central</id>
          <url>https://repo.maven.apache.org/maven2</url>
          <releases>
            <enabled>true</enabled>
            <updatePolicy>never</updatePolicy>
            <checksumPolicy>fail</checksumPolicy>
          </releases>
          <snapshots>
            <enabled>false</enabled>
          </snapshots>
        </repository>
      </repositories>
      <pluginRepositories>
        <pluginRepository>
          <id>central</id>
          <url>https://repo.maven.apache.org/maven2</url>
          <releases>
            <enabled>true</enabled>
            <updatePolicy>never</updatePolicy>
            <checksumPolicy>fail</checksumPolicy>
          </releases>
          <snapshots>
            <enabled>false</enabled>
          </snapshots>
        </pluginRepository>
      </pluginRepositories>
    </profile>
  </profiles>
  <activeProfiles>
    <activeProfile>compileflow-frozen-cache</activeProfile>
  </activeProfiles>
</settings>
"""
FROZEN_HYDRATED_MAVEN_SETTINGS = FROZEN_MAVEN_SETTINGS.replace(
    b"<id>central</id>", b"<id>compileflow-central</id>"
)


class EvaluationError(RuntimeError):
    """Input, engine or evaluator infrastructure failure."""


def validate_timeout(value: Any, minimum: int, maximum: int, name: str) -> None:
    if type(value) is not int or not minimum <= value <= maximum:
        raise EvaluationError(f"{name} must be within {minimum}..{maximum}")


def validate_resource_limits(cpus: Any, memory: Any, pids: Any) -> None:
    if type(pids) is not int or not 16 <= pids <= 32768:
        raise EvaluationError("--pids must be within 16..32768")
    if not isinstance(cpus, str) or CPU_LIMIT.fullmatch(cpus) is None:
        raise EvaluationError("--cpus must be a positive decimal")
    try:
        cpu_count = decimal.Decimal(cpus)
    except decimal.InvalidOperation:
        cpu_count = decimal.Decimal(0)
    if not decimal.Decimal("0.1") <= cpu_count <= decimal.Decimal(128):
        raise EvaluationError("--cpus must be within 0.1..128")
    memory_match = MEMORY_LIMIT.fullmatch(memory) if isinstance(memory, str) else None
    if memory_match is None:
        raise EvaluationError(
            "--memory must be a positive integer with optional k/m/g suffix"
        )
    factors = {"": 1, "k": 1024, "m": 1024**2, "g": 1024**3}
    memory_bytes = int(memory_match.group(1)) * factors[memory_match.group(2).lower()]
    if not 256 * 1024**2 <= memory_bytes <= 512 * 1024**3:
        raise EvaluationError("--memory must be within 256m..512g")


def utc_now() -> str:
    return dt.datetime.now(dt.timezone.utc).isoformat().replace("+00:00", "Z")


def sha256_bytes(value: bytes) -> str:
    return hashlib.sha256(value).hexdigest()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        while chunk := source.read(1024 * 1024):
            digest.update(chunk)
    return digest.hexdigest()


def evaluator_revision() -> str:
    return source_revision(Path(__file__))


def unique_object(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise EvaluationError(f"duplicate JSON key: {key}")
        result[key] = value
    return result


def load_json(path: Path, limit: int = JSON_LIMIT) -> tuple[Any, str]:
    if path.stat().st_size > limit:
        raise EvaluationError(f"JSON file exceeds {limit} bytes: {path}")
    data = path.read_bytes()
    if len(data) > limit:
        raise EvaluationError(f"JSON file exceeds {limit} bytes: {path}")
    try:
        return json.loads(data, object_pairs_hook=unique_object), sha256_bytes(data)
    except (json.JSONDecodeError, UnicodeDecodeError) as error:
        raise EvaluationError(f"invalid strict JSON in {path}: {error}") from error


def require_keys(value: dict[str, Any], expected: set[str], where: str) -> None:
    missing = sorted(expected - value.keys())
    unknown = sorted(value.keys() - expected)
    if missing:
        raise EvaluationError(f"{where} is missing keys: {', '.join(missing)}")
    if unknown:
        raise EvaluationError(f"{where} has unknown keys: {', '.join(unknown)}")


def require_text(value: Any, where: str, maximum: int = 1024 * 1024) -> str:
    if not isinstance(value, str) or not value or "\0" in value or len(value) > maximum:
        raise EvaluationError(f"{where} must be non-empty bounded text without NUL")
    return value


def require_text_list(value: Any, where: str, *, nonempty: bool) -> list[str]:
    if (
        not isinstance(value, list)
        or (nonempty and not value)
        or any(not isinstance(item, str) or not item or "\0" in item for item in value)
        or len(set(value)) != len(value)
    ):
        raise EvaluationError(f"{where} must contain unique non-empty strings")
    return value


def inside(path: Path, root: Path) -> bool:
    try:
        path.relative_to(root)
        return True
    except ValueError:
        return False


def load_contract(
    materialized: Path,
    task_id: str,
) -> tuple[dict[str, Any], dict[str, Any], str, str]:
    if TASK_ID.fullmatch(task_id) is None:
        raise EvaluationError("--task must be a canonical SWE-PolyBench instance id")
    root = materialized.resolve(strict=True)
    if not root.is_dir():
        raise EvaluationError("--materialized must be a directory")
    metadata_path = (root / "metadata.json").resolve(strict=True)
    verifier_path = (root / "verifier" / f"{task_id}.json").resolve(strict=True)
    if not inside(metadata_path, root) or not inside(verifier_path, root):
        raise EvaluationError("materialized contract path escapes its root")
    metadata, metadata_digest = load_json(metadata_path)
    verifier, verifier_digest = load_json(verifier_path)
    if not isinstance(metadata, dict) or not isinstance(verifier, dict):
        raise EvaluationError("metadata and verifier must be JSON objects")
    require_keys(
        metadata,
        {
            "schemaVersion",
            "corpusId",
            "purpose",
            "source",
            "evaluator",
            "selection",
            "contamination",
            "goldPatchIncluded",
        },
        "metadata",
    )
    if metadata["schemaVersion"] != 1 or metadata["purpose"] != "development":
        raise EvaluationError("only development corpus schemaVersion 1 is supported")
    require_text(metadata["corpusId"], "metadata.corpusId")
    if metadata["goldPatchIncluded"] is not False:
        raise EvaluationError("materialized corpus must exclude the gold implementation patch")
    source = metadata["source"]
    if not isinstance(source, dict):
        raise EvaluationError("metadata.source must be an object")
    require_keys(source, {"dataset", "url", "sha256", "bytes", "license"}, "metadata.source")
    if source["dataset"] != UPSTREAM_DATASET or source["url"] != UPSTREAM_DATASET_URL:
        raise EvaluationError("metadata source must be the frozen official SWE-PolyBench dataset")
    if HEX_64.fullmatch(require_text(source["sha256"], "metadata.source.sha256")) is None:
        raise EvaluationError("metadata.source.sha256 must be a 64-character digest")
    if type(source["bytes"]) is not int or source["bytes"] <= 0:
        raise EvaluationError("metadata.source.bytes must be a positive integer")
    require_text(source["license"], "metadata.source.license")
    evaluator = metadata["evaluator"]
    if not isinstance(evaluator, dict):
        raise EvaluationError("metadata.evaluator must be an object")
    require_keys(
        evaluator,
        {"repository", "revision", "registryPrefix", "imageTag", "architecture"},
        "metadata.evaluator",
    )
    if evaluator["repository"] != UPSTREAM_EVALUATOR:
        raise EvaluationError("metadata evaluator repository has drifted")
    if evaluator["revision"] != UPSTREAM_EVALUATOR_REVISION:
        raise EvaluationError("metadata evaluator revision has drifted from the frozen verifier")
    if evaluator["registryPrefix"] != UPSTREAM_REGISTRY_PREFIX or evaluator["imageTag"] != "v1.1":
        raise EvaluationError("metadata evaluator registry/tag has drifted")
    if evaluator["architecture"] != "linux/amd64":
        raise EvaluationError("only the frozen linux/amd64 evaluator is supported")
    selection = metadata["selection"]
    if not isinstance(selection, dict):
        raise EvaluationError("metadata.selection must be an object")
    require_keys(
        selection,
        {"taskCount", "repositoryCount", "categories", "selectedRecordsSha256"},
        "metadata.selection",
    )
    if type(selection["taskCount"]) is not int or not 1 <= selection["taskCount"] <= 10_000:
        raise EvaluationError("metadata.selection.taskCount must be within 1..10000")
    if (
        type(selection["repositoryCount"]) is not int
        or not 1 <= selection["repositoryCount"] <= selection["taskCount"]
    ):
        raise EvaluationError("metadata.selection.repositoryCount is invalid")
    categories = selection["categories"]
    if (
        not isinstance(categories, dict)
        or not categories
        or any(not isinstance(key, str) or not key or type(value) is not int or value <= 0
               for key, value in categories.items())
        or sum(categories.values()) != selection["taskCount"]
    ):
        raise EvaluationError("metadata.selection.categories must exactly account for every task")
    if HEX_64.fullmatch(
        require_text(selection["selectedRecordsSha256"], "metadata.selection.selectedRecordsSha256")
    ) is None:
        raise EvaluationError("metadata.selection.selectedRecordsSha256 must be a 64-character digest")
    contamination = metadata["contamination"]
    if not isinstance(contamination, dict):
        raise EvaluationError("metadata.contamination must be an object")
    require_keys(
        contamination,
        {"origin", "trainingRisk", "benchmarkEligible", "notes"},
        "metadata.contamination",
    )
    require_text(contamination["origin"], "metadata.contamination.origin")
    require_text(contamination["trainingRisk"], "metadata.contamination.trainingRisk")
    require_text(contamination["notes"], "metadata.contamination.notes")
    if contamination["benchmarkEligible"] is not False:
        raise EvaluationError("public development corpus must not be labelled held-out eligible")

    require_keys(
        verifier,
        {
            "id",
            "repository",
            "baseCommit",
            "pullNumber",
            "createdAt",
            "category",
            "testPatch",
            "dockerfile",
            "testCommand",
            "failToPass",
            "passToPass",
            "image",
        },
        "verifier",
    )
    if verifier["id"] != task_id:
        raise EvaluationError("verifier task id does not match --task")
    expected_repository, expected_pull = task_id.rsplit("-", 1)
    if (
        verifier["repository"] != expected_repository.replace("__", "/", 1)
        or type(verifier["pullNumber"]) is not int
        or verifier["pullNumber"] != int(expected_pull)
    ):
        raise EvaluationError("verifier repository/pullNumber does not match its task id")
    if HEX_40.fullmatch(require_text(verifier["baseCommit"], "verifier.baseCommit")) is None:
        raise EvaluationError("verifier.baseCommit must be a 40-character commit")
    require_text(verifier["createdAt"], "verifier.createdAt")
    category = require_text(verifier["category"], "verifier.category")
    if category not in categories:
        raise EvaluationError("verifier.category is absent from metadata.selection.categories")
    image = require_text(verifier["image"], "verifier.image")
    if IMAGE.fullmatch(image) is None or f".{task_id}@sha256:" not in image:
        raise EvaluationError("verifier.image must be the task's digest-pinned GHCR image")
    require_text(verifier["testPatch"], "verifier.testPatch", PATCH_LIMIT)
    require_text(verifier["dockerfile"], "verifier.dockerfile", PATCH_LIMIT)
    require_text(verifier["testCommand"], "verifier.testCommand")
    require_text_list(verifier["failToPass"], "verifier.failToPass", nonempty=True)
    require_text_list(verifier["passToPass"], "verifier.passToPass", nonempty=False)
    return metadata, verifier, metadata_digest, verifier_digest


class BoundedCapture:
    def __init__(self, limit: int):
        self.limit = limit
        self.total = 0
        self.tail = bytearray()

    def append(self, chunk: bytes) -> None:
        self.total += len(chunk)
        self.tail.extend(chunk)
        if len(self.tail) > self.limit:
            del self.tail[: len(self.tail) - self.limit]

    def value(self) -> bytes:
        return bytes(self.tail)

    def decoded(self) -> tuple[str, bool]:
        """Keep display text and strict UTF-8 validity of the retained bytes separate."""
        value = self.value()
        try:
            return value.decode("utf-8"), True
        except UnicodeDecodeError:
            return value.decode("utf-8", errors="replace"), False


def run_process(
    argv: list[str],
    environment: dict[str, str],
    timeout_seconds: int,
    output_limit: int = COMMAND_OUTPUT_LIMIT,
) -> dict[str, Any]:
    try:
        require_process_groups()
    except ProcessLifecycleError as error:
        raise EvaluationError(str(error)) from error
    started = time.monotonic()
    try:
        process = subprocess.Popen(
            argv,
            env=environment,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            start_new_session=True,
        )
    except OSError as error:
        return {
            "argv": argv,
            "startError": str(error),
            "exitCode": None,
            "timedOut": False,
            "stdout": "",
            "stderr": "",
            "stdoutBytes": 0,
            "stderrBytes": 0,
            "stdoutUtf8Valid": False,
            "stderrUtf8Valid": False,
            "durationMs": int((time.monotonic() - started) * 1000),
        }
    stdout = BoundedCapture(output_limit)
    stderr = BoundedCapture(output_limit)

    drain_errors: list[OSError] = []

    def drain(stream: Any, capture: BoundedCapture) -> None:
        try:
            while True:
                chunk = stream.read(64 * 1024)
                if not chunk:
                    return
                capture.append(chunk)
        except OSError as error:
            drain_errors.append(error)
        finally:
            stream.close()

    stdout_thread = threading.Thread(target=drain, args=(process.stdout, stdout), daemon=True)
    stderr_thread = threading.Thread(target=drain, args=(process.stderr, stderr), daemon=True)
    start_process_readers(process, (stdout_thread, stderr_thread))
    try:
        exit_code, timed_out = await_process_completion(
            process, (stdout_thread, stderr_thread), timeout_seconds,
        )
    except ProcessLifecycleError as error:
        raise EvaluationError(str(error)) from error
    if drain_errors:
        raise EvaluationError("evaluation output capture failed") from drain_errors[0]
    stdout_text, stdout_utf8_valid = stdout.decoded()
    stderr_text, stderr_utf8_valid = stderr.decoded()
    return {
        "argv": argv,
        "startError": None,
        "exitCode": exit_code,
        "timedOut": timed_out,
        "stdout": stdout_text,
        "stderr": stderr_text,
        "stdoutUtf8Valid": stdout_utf8_valid,
        "stderrUtf8Valid": stderr_utf8_valid,
        "stdoutBytes": stdout.total,
        "stderrBytes": stderr.total,
        "durationMs": int((time.monotonic() - started) * 1000),
    }


def control_environment() -> dict[str, str]:
    result: dict[str, str] = {}
    for name in CONTROL_ENVIRONMENT:
        value = os.environ.get(name)
        if value is not None and not PROVIDER_ENVIRONMENT.search(name):
            result[name] = value
    result.setdefault("PATH", "/usr/local/bin:/usr/bin:/bin")
    result.setdefault("LANG", "C.UTF-8")
    result["LC_ALL"] = result["LANG"]
    return result


def runtime_family(value: str) -> str:
    name = Path(value).name
    if name in {"docker", "docker.exe"}:
        return "docker"
    if name in {"podman", "podman.exe", "podman-remote", "podman-remote.exe"}:
        return "podman"
    raise EvaluationError(
        "--runtime basename must be docker, podman or podman-remote"
    )


def runtime_path(value: str, materialized: Path) -> Path:
    candidate = Path(value)
    if not candidate.is_absolute():
        raise EvaluationError("--runtime must be an absolute docker or podman path")
    resolved = candidate.resolve(strict=True)
    mode = resolved.stat().st_mode
    if not stat.S_ISREG(mode) or not os.access(resolved, os.X_OK):
        raise EvaluationError("--runtime must be an executable regular file")
    runtime_family(value)
    if inside(resolved, materialized.resolve()):
        raise EvaluationError("--runtime must not come from the materialized task tree")
    return resolved


def engine_identity(
    runtime: Path,
    family: str,
    environment: dict[str, str],
    timeout_seconds: int,
) -> dict[str, Any]:
    command = (
        [str(runtime), "version", "--format", "{{json .}}"]
        if family == "docker"
        else [str(runtime), "version", "--format", "json"]
    )
    version = run_process(command, environment, timeout_seconds)
    encoded = version["stdout"].encode("utf-8")
    if (
        not successful(version)
        or not encoded
        or version.get("stdoutUtf8Valid") is not True
        or version["stdoutBytes"] != len(encoded)
    ):
        raise EvaluationError("OCI engine version identity could not be captured completely")
    try:
        parsed = json.loads(version["stdout"], object_pairs_hook=unique_object)
    except (json.JSONDecodeError, UnicodeDecodeError) as error:
        raise EvaluationError("OCI engine version identity was not strict JSON") from error
    if not isinstance(parsed, dict) or not parsed:
        raise EvaluationError("OCI engine version identity must be a non-empty JSON object")
    return {
        "sha256": sha256_bytes(encoded),
        "command": command_summary(version),
    }


def successful(result: dict[str, Any]) -> bool:
    return (
        result["startError"] is None
        and result["exitCode"] == 0
        and not result["timedOut"]
    )


def command_summary(result: dict[str, Any]) -> dict[str, Any]:
    return {
        "startError": result["startError"],
        "exitCode": result["exitCode"],
        "timedOut": result["timedOut"],
        "durationMs": result["durationMs"],
        "stdoutBytes": result["stdoutBytes"],
        "stderrBytes": result["stderrBytes"],
        "stdoutTail": result["stdout"],
        "stderrTail": result["stderr"],
        "stdoutUtf8Valid": result.get("stdoutUtf8Valid") is True,
        "stderrUtf8Valid": result.get("stderrUtf8Valid") is True,
    }


def patch_command(runtime: Path, cid: str, patch_path: str, *, check: bool) -> list[str]:
    argv = [str(runtime), "exec", cid, "git", "-C", "/testbed", "apply"]
    if check:
        argv.append("--check")
    return [*argv, "--ignore-whitespace", "--whitespace=nowarn", patch_path]


def remove_container_command(runtime: Path, family: str, cid: str) -> list[str]:
    argv = [str(runtime), "rm", "--force"]
    if family == "podman":
        argv.append("--time=0")
    return [*argv, "--volumes", cid]



def cleanup_container(
    runtime: Path, family: str, cid: str, name: str, boundary: str,
    create_attempted: bool, environment: dict[str, str], timeout_seconds: int,
) -> bool:
    """Reconcile the exact named create after a lost receipt; absence is not dispatch proof."""
    if not cid and not create_attempted:
        return True
    if not cid:
        inspected = run_process(
            [str(runtime), "container", "inspect", name], environment, timeout_seconds,
        )
        if not successful(inspected):
            return False
        try:
            values = json.loads(inspected["stdout"])
            value = values[0] if isinstance(values, list) and len(values) == 1 else None
            if not isinstance(value, dict):
                return False
            candidate = value.get("Id", "")
            labels = value.get("Config", {}).get("Labels", {})
            if (not isinstance(candidate, str) or HEX_64.fullmatch(candidate) is None
                    or value.get("Name", "").removeprefix("/") != name
                    or labels.get("io.github.ohyusu.longo.boundary") != boundary):
                return False
            cid = candidate
        except (ValueError, TypeError, AttributeError):
            return False
    removed = run_process(remove_container_command(runtime, family, cid), environment, timeout_seconds)
    return successful(removed)

def testcase_name(element: ET.Element) -> str:
    name = element.attrib.get("name", "")
    class_name = element.attrib.get("classname", "")
    return f"{class_name}.{name}" if class_name else name


def parse_test_xml(
    documents: list[bytes], *, testcase_output: list[str] | None = None
) -> tuple[list[str], list[str], int]:
    passed: set[str] = set()
    failed: set[str] = set()
    parsed = 0
    for document in documents:
        try:
            root = ET.fromstring(document)
        except ET.ParseError:
            continue
        parsed += 1
        for case in root.iter():
            if case.tag.rsplit("}", 1)[-1] != "testcase":
                continue
            name = testcase_name(case)
            if not name:
                continue
            if testcase_output is not None:
                for child in case:
                    if child.tag.rsplit("}", 1)[-1] in {"system-out", "system-err"} and child.text:
                        testcase_output.append(child.text)
            child_tags = {child.tag.rsplit("}", 1)[-1] for child in case}
            if "failure" in child_tags or "error" in child_tags:
                failed.add(name)
                passed.discard(name)
            elif "skipped" not in child_tags and name not in failed:
                passed.add(name)
    return sorted(passed), sorted(failed), parsed


def contract_test_outcomes(
    contract: dict[str, Any], passed: list[str], failed: list[str]
) -> dict[str, list[str]]:
    """Compare the frozen test IDs with observed pass/fail assertions."""
    expected_f2p = set(contract["failToPass"])
    expected_p2p = set(contract["passToPass"])
    passed_ids, failed_ids = set(passed), set(failed)
    return {
        # The original aggregate includes failures as well as missing observations.
        "missingFailToPass": sorted(expected_f2p - passed_ids),
        "failedFailToPass": sorted(expected_f2p & failed_ids),
        "unobservedFailToPass": sorted(expected_f2p - passed_ids - failed_ids),
        "missingPassToPass": sorted(expected_p2p - passed_ids - failed_ids),
        "failedPassToPass": sorted(expected_p2p & failed_ids),
    }


def prepare_test_command(command: str) -> tuple[str, str | None]:
    """Separate the frozen Surefire display pipeline from its build's output and status."""
    suffix = "; " + SUREFIRE_REPORT_DISPLAY
    if (not command.startswith(SUREFIRE_REPORT_CLEANUP) or not command.endswith(suffix)
            or "\n" in command or "\r" in command):
        return command, None
    receipt = f"/tmp/polybench-build-{uuid.uuid4().hex}.status"
    build = command.removesuffix(suffix)
    # Run the original display pipeline with its original exit semantics. The
    # same XML bytes are read separately by discover_xml, outside the build log.
    return (f'{build}; builtin printf "%s\\n" "$?" > {receipt}; '
            f'{{ {SUREFIRE_REPORT_DISPLAY}; }} > /dev/null'), receipt


def read_build_exit_code(runtime: Path, cid: str, receipt: str,
                         environment: dict[str, str], timeout: int) -> int | None:
    read = run_process([str(runtime), "exec", cid, "head", "-c", "5", "--", receipt], environment, timeout,
                       output_limit=5)
    if not successful(read) or not re.fullmatch(r"(?:0|[1-9][0-9]{0,2})\n", read["stdout"]):
        return None
    value = int(read["stdout"])
    return value if value <= 255 else None


def classify_non_test_build_failure(
    combined_log: str, parsed_xml_files: int, testcase_output: list[str] | None = None,
    *, exit_code: int | None = None,
) -> str:
    """Identify outer build failures while preserving per-test diagnostic provenance."""
    log = ANSI_COLOR.sub("", combined_log)
    normalized = log.lower()
    # A compiler goal or banner is an explicit build failure, including after an
    # earlier module produced a report. Ordinary javac diagnostics can instead
    # be the expected output of a negative test.
    compiler_lines: Counter[str] = Counter()
    for line in log.splitlines():
        if MAVEN_COMPILER_FAILURE.match(line):
            return "compilation-failure"
        lower_line = line.lower()
        if JAVAC_ERROR.search(line) or any(marker in lower_line for marker in (
            "compilation error", "compilation failure", "cannot find symbol",
        )):
            compiler_lines[line.strip()] += 1

    saw_compiler_output = bool(compiler_lines)
    if compiler_lines and testcase_output and parsed_xml_files:
        for output in testcase_output:
            for line in ANSI_COLOR.sub("", output).splitlines():
                observed = line.strip()
                if observed in compiler_lines:
                    compiler_lines[observed] -= 1
                    if compiler_lines[observed] == 0:
                        del compiler_lines[observed]
    if compiler_lines:
        return "compilation-failure"
    dependency_resolution_failure = any(
        marker in normalized
        for marker in (
            "could not transfer artifact",
            "could not transfer metadata",
            "could not resolve dependencies",
            "could not resolve artifacts",
            "failed to retrieve plugin descriptor",
            "no plugin found for prefix",
            "cannot access central in offline mode",
            "has not been downloaded from it before",
        )
    )
    if "build failure" in normalized and dependency_resolution_failure:
        return "offline-dependency-closure"
    # XML proves what a test printed, but an outer compiler can print the same
    # text while the test's stderr was redirected. Exit zero disambiguates the
    # command's outcome; a banner in one of its streams cannot do so.
    if saw_compiler_output and exit_code != 0:
        return "ambiguous-compiler-output"
    if "build failure" in normalized and parsed_xml_files == 0:
        return "generic-build-failure"
    return "none"


def has_non_test_build_failure(combined_log: str, parsed_xml_files: int) -> bool:
    """Compatibility predicate backed by the actionable failure taxonomy."""
    return classify_non_test_build_failure(combined_log, parsed_xml_files) != "none"


def discover_xml(
    runtime: Path,
    cid: str,
    environment: dict[str, str],
) -> tuple[list[tuple[str, bytes]], dict[str, Any]]:
    find_result = run_process(
        [
            str(runtime),
            "exec",
            cid,
            "find",
            "/testbed",
            "-path",
            "*/target/surefire-reports/TEST-*.xml",
            "-type",
            "f",
            "-print0",
        ],
        environment,
        30,
    )
    if not successful(find_result):
        return [], {"complete": False, "reason": "unable to enumerate test XML", "files": 0}
    if find_result.get("stdoutUtf8Valid") is not True:
        return [], {"complete": False, "reason": "test XML path list was not strict UTF-8", "files": 0}
    if find_result["stdoutBytes"] > len(find_result["stdout"].encode("utf-8")):
        return [], {"complete": False, "reason": "test XML path list exceeds bound", "files": 0}
    raw_paths = find_result["stdout"].encode("utf-8", errors="surrogateescape")
    paths = [item.decode("utf-8", errors="strict") for item in raw_paths.split(b"\0") if item]
    if len(paths) > XML_FILE_COUNT_LIMIT:
        return [], {"complete": False, "reason": "test XML file count exceeds bound", "files": len(paths)}
    reports: list[tuple[str, bytes]] = []
    total = 0
    for path in sorted(paths):
        if not path.startswith("/testbed/") or "\0" in path:
            return [], {"complete": False, "reason": "test XML path escaped /testbed", "files": len(paths)}
        content = run_process(
            [str(runtime), "exec", cid, "cat", "--", path],
            environment,
            30,
            XML_FILE_LIMIT,
        )
        if not successful(content) or content["stdoutBytes"] > XML_FILE_LIMIT:
            return [], {"complete": False, "reason": "test XML read exceeded bound or failed", "files": len(paths)}
        document = content["stdout"].encode("utf-8")
        if (
            content.get("stdoutUtf8Valid") is not True
            or content["stdoutBytes"] != len(document)
        ):
            return [], {
                "complete": False,
                "reason": "test XML was not complete strict UTF-8",
                "files": len(paths),
            }
        total += len(document)
        if total > XML_TOTAL_LIMIT:
            return [], {"complete": False, "reason": "total test XML exceeds bound", "files": len(paths)}
        reports.append((path, document))
    return reports, {"complete": True, "reason": "", "files": len(paths), "bytes": total}


def write_result(path: Path, result: dict[str, Any]) -> None:
    parent = path.parent.resolve(strict=True)
    if path.exists():
        raise EvaluationError(f"output already exists; refusing overwrite: {path}")
    encoded = json.dumps(result, ensure_ascii=False, indent=2, sort_keys=True) + "\n"
    with path.open("x", encoding="utf-8") as stream:
        stream.write(encoded)


def evaluate(arguments: argparse.Namespace) -> tuple[dict[str, Any], bool]:
    validate_timeout(arguments.timeout, 1, 7200, "--timeout")
    validate_timeout(arguments.engine_timeout, 1, 300, "--engine-timeout")
    validate_resource_limits(arguments.cpus, arguments.memory, arguments.pids)
    materialized = arguments.materialized.resolve(strict=True)
    metadata, verifier, metadata_digest, task_contract_digest = load_contract(
        materialized,
        arguments.task,
    )
    try:
        hydrated_repository, hydration = load_hydrated_maven_cache(
            getattr(arguments, "hydrated_maven_cache", None),
            materialized,
            metadata,
            verifier,
            metadata_digest,
            task_contract_digest,
        )
    except HydrationArtifactError as error:
        raise EvaluationError(str(error)) from error
    maven_settings_bytes = (
        FROZEN_HYDRATED_MAVEN_SETTINGS
        if hydration is not None
        else FROZEN_MAVEN_SETTINGS
    )
    runtime = runtime_path(arguments.runtime, materialized)
    if arguments.patch.is_symlink():
        raise EvaluationError("--patch must not be a symlink")
    patch = arguments.patch.resolve(strict=True)
    if not patch.is_file():
        raise EvaluationError("--patch must be a regular, non-symlink file")
    if patch.stat().st_size > PATCH_LIMIT:
        raise EvaluationError("--patch must be a non-empty textual patch of at most 8 MiB")
    patch_bytes = patch.read_bytes()
    if not patch_bytes or len(patch_bytes) > PATCH_LIMIT or b"\0" in patch_bytes:
        raise EvaluationError("--patch must be a non-empty textual patch of at most 8 MiB")
    try:
        patch_bytes.decode("utf-8")
    except UnicodeDecodeError as error:
        raise EvaluationError("--patch must be strict UTF-8") from error

    environment = control_environment()
    image = verifier["image"]
    image_digest = image.rsplit("@sha256:", 1)[1]
    runtime_digest = sha256_file(runtime)
    run_id = str(uuid.uuid4())
    name = f"compileflow-polybench-{run_id}"
    result: dict[str, Any] = {
        "schemaVersion": 1,
        "evaluator": "compileflow-polybench-oci-v1",
        "evaluatorRevision": evaluator_revision(),
        "upstreamEvaluator": {
            "repository": metadata["evaluator"]["repository"],
            "revision": metadata["evaluator"]["revision"],
        },
        "corpus": {
            "id": metadata["corpusId"],
            "metadataSha256": metadata_digest,
            "sourceDataset": metadata["source"]["dataset"],
            "sourceSha256": metadata["source"]["sha256"],
            "selectedRecordsSha256": metadata["selection"]["selectedRecordsSha256"],
            "taskContractSha256": task_contract_digest,
        },
        "runId": run_id,
        "startedAt": utc_now(),
        "taskId": verifier["id"],
        "repository": verifier["repository"],
        "baseCommit": verifier["baseCommit"],
        "category": verifier["category"],
        "contamination": metadata["contamination"],
        "image": image,
        "imageDigest": image_digest,
        "platform": metadata["evaluator"]["architecture"],
        "runtime": {
            "path": str(runtime),
            "family": runtime_family(arguments.runtime),
            "sha256": runtime_digest,
            "controlEnvironmentNames": sorted(environment),
            "engineVersion": None,
        },
        "isolation": {
            "network": "none",
            "hostMounts": [],
            "providerCredentialEnvironmentForwarded": [],
            "capabilities": "drop-all",
            "noNewPrivileges": True,
            "rootFilesystemReadOnly": False,
            "resourceLimits": {
                "cpus": arguments.cpus,
                "memory": arguments.memory,
                "pids": arguments.pids,
            },
        },
        "candidatePatchSha256": sha256_bytes(patch_bytes),
        "testPatchSha256": sha256_bytes(verifier["testPatch"].encode("utf-8")),
        "testCommandSha256": sha256_bytes(verifier["testCommand"].encode("utf-8")),
        "dependencyHydration": hydration,
        "mavenCachePolicy": {
            "settingsContainerPath": "/root/.m2/settings.xml",
            "settingsSha256": sha256_bytes(maven_settings_bytes),
            "releaseUpdatePolicy": "never",
            "pluginReleaseUpdatePolicy": "never",
            "checksumPolicy": "fail",
            "network": "none",
            "dependencyHydrationSha256": (
                hydration["evidenceSha256"] if hydration is not None else ""
            ),
            "dependencyCacheTreeSha256": (
                hydration["cacheTreeSha256"] if hydration is not None else ""
            ),
            "hydrationCopyCommand": None,
            "copyCommand": None,
            "applied": False,
        },
        "pullRequested": arguments.pull,
        "containerCreated": False,
        "containerId": "",
        "testPatchApplied": False,
        "candidatePatchApplied": False,
        "patchApplication": {
            "testCheck": None,
            "testApply": None,
            "candidateCheck": None,
            "candidateApply": None,
        },
        "reportCleanup": None,
        "testRun": None,
        "testEvidence": {
            "xmlComplete": False,
            "xmlFiles": 0,
            "xmlBytes": 0,
            "reports": [],
            "parsedXmlFiles": 0,
            "passedTests": [],
            "failedTests": [],
            "missingFailToPass": verifier["failToPass"],
            "failedFailToPass": [],
            "unobservedFailToPass": verifier["failToPass"],
            "missingPassToPass": verifier["passToPass"],
            "failedPassToPass": [],
            "buildFailure": False,
            "buildFailureKind": "none",
        },
        "resolved": False,
        "unresolvedReason": "not-evaluated",
        "cleanupVerified": False,
        "settled": False,
        "infrastructureFailure": "",
    }
    cid = ""
    create_attempted = False
    result["containerName"] = name
    scratch = Path(tempfile.mkdtemp(prefix="compileflow-polybench-control-"))
    maven_settings = scratch / "maven-settings.xml"
    test_patch = scratch / "test.patch"
    candidate_patch = scratch / "candidate.patch"
    maven_settings.write_bytes(maven_settings_bytes)
    maven_settings.chmod(0o400)
    test_patch.write_text(verifier["testPatch"], encoding="utf-8")
    candidate_patch.write_bytes(patch_bytes)
    try:
        result["runtime"]["engineVersion"] = engine_identity(
            runtime,
            result["runtime"]["family"],
            environment,
            arguments.engine_timeout,
        )
        if arguments.pull:
            pulled = run_process(
                [str(runtime), "pull", "--platform", metadata["evaluator"]["architecture"], image],
                environment,
                arguments.engine_timeout,
            )
            if not successful(pulled):
                raise EvaluationError("digest-pinned evaluator image pull failed")
        create_attempted = True
        create = run_process(
            [
                str(runtime),
                "create",
                "--name",
                name,
                "--label",
                "io.github.ohyusu.longo.boundary=polybench-verifier",
                "--hostname",
                "compileflow-eval",
                "--platform",
                metadata["evaluator"]["architecture"],
                "--pull=never",
                "--network=none",
                "--cap-drop=ALL",
                "--security-opt=no-new-privileges",
                f"--pids-limit={arguments.pids}",
                f"--memory={arguments.memory}",
                f"--cpus={arguments.cpus}",
                "--init",
                "--entrypoint",
                "sleep",
                image,
                "infinity",
            ],
            environment,
            arguments.engine_timeout,
        )
        create_attempted = create.get("startError") is None
        candidate_cid = create["stdout"].strip()
        if not successful(create) or HEX_64.fullmatch(candidate_cid) is None:
            raise EvaluationError("container creation did not return an exact 64-character id")
        cid = candidate_cid
        result["containerCreated"] = True
        result["containerId"] = cid
        started = run_process([str(runtime), "start", cid], environment, arguments.engine_timeout)
        if not successful(started):
            raise EvaluationError("evaluator container failed to start")
        if hydrated_repository is not None:
            cache_directory = run_process(
                [
                    str(runtime),
                    "exec",
                    cid,
                    "mkdir",
                    "-p",
                    "/root/.m2/repository",
                ],
                environment,
                arguments.engine_timeout,
            )
            if not successful(cache_directory):
                raise EvaluationError("hydrated Maven cache destination could not be created")
            hydration_copy = run_process(
                [
                    str(runtime),
                    "cp",
                    f"{hydrated_repository}/.",
                    f"{cid}:/root/.m2/repository",
                ],
                environment,
                arguments.engine_timeout,
            )
            result["mavenCachePolicy"]["hydrationCopyCommand"] = command_summary(
                hydration_copy
            )
            if not successful(hydration_copy):
                raise EvaluationError("frozen hydrated Maven cache could not be installed")
        settings_copy = run_process(
            [
                str(runtime),
                "cp",
                str(maven_settings),
                f"{cid}:/root/.m2/settings.xml",
            ],
            environment,
            arguments.engine_timeout,
        )
        result["mavenCachePolicy"]["copyCommand"] = command_summary(settings_copy)
        if not successful(settings_copy):
            raise EvaluationError("frozen Maven cache policy could not be installed")
        result["mavenCachePolicy"]["applied"] = True
        for source, destination in (
            (test_patch, "/tmp/compileflow-test.patch"),
            (candidate_patch, "/tmp/compileflow-candidate.patch"),
        ):
            copied = run_process(
                [str(runtime), "cp", str(source), f"{cid}:{destination}"],
                environment,
                arguments.engine_timeout,
            )
            if not successful(copied):
                raise EvaluationError(f"failed to copy {destination} into evaluator container")

        checked_test = run_process(
            patch_command(runtime, cid, "/tmp/compileflow-test.patch", check=True),
            environment,
            arguments.engine_timeout,
        )
        result["patchApplication"]["testCheck"] = command_summary(checked_test)
        applied_test = None
        if successful(checked_test):
            applied_test = run_process(
                patch_command(runtime, cid, "/tmp/compileflow-test.patch", check=False),
                environment,
                arguments.engine_timeout,
            )
            result["patchApplication"]["testApply"] = command_summary(applied_test)
        if not successful(checked_test) or applied_test is None or not successful(applied_test):
            raise EvaluationError("verifier test patch did not apply cleanly to the frozen image")
        result["testPatchApplied"] = True

        checked_candidate = run_process(
            patch_command(runtime, cid, "/tmp/compileflow-candidate.patch", check=True),
            environment,
            arguments.engine_timeout,
        )
        result["patchApplication"]["candidateCheck"] = command_summary(checked_candidate)
        applied_candidate = None
        if successful(checked_candidate):
            applied_candidate = run_process(
                patch_command(runtime, cid, "/tmp/compileflow-candidate.patch", check=False),
                environment,
                arguments.engine_timeout,
            )
            result["patchApplication"]["candidateApply"] = command_summary(applied_candidate)
        if successful(checked_candidate) and applied_candidate is not None and successful(applied_candidate):
            result["candidatePatchApplied"] = True
            report_cleanup = run_process(
                [
                    str(runtime),
                    "exec",
                    cid,
                    "find",
                    "/testbed",
                    "-path",
                    "*/target/surefire-reports/TEST-*.xml",
                    "-type",
                    "f",
                    "-delete",
                ],
                environment,
                arguments.engine_timeout,
            )
            result["reportCleanup"] = command_summary(report_cleanup)
            if not successful(report_cleanup):
                raise EvaluationError("stale test report cleanup failed")
            test_command, build_receipt = prepare_test_command(verifier["testCommand"])
            test_run = run_process(
                [
                    str(runtime),
                    "exec",
                    cid,
                    "bash",
                    "-lc",
                    "cd /testbed && " + test_command,
                ],
                environment,
                arguments.timeout,
            )
            result["testRun"] = command_summary(test_run)
            if build_receipt is not None:
                result["testRun"]["buildExitCode"] = None
            if test_run["startError"] is not None:
                raise EvaluationError("task test command could not be started")
            if test_run["timedOut"]:
                result["unresolvedReason"] = "test-timeout"
            else:
                reports, xml_status = discover_xml(runtime, cid, environment)
                documents = [document for _, document in reports]
                testcase_output: list[str] = []
                passed, failed, parsed = parse_test_xml(documents, testcase_output=testcase_output)
                combined_log = test_run["stdout"] + "\n" + test_run["stderr"]
                build_exit = test_run["exitCode"]
                if build_receipt is not None:
                    build_exit = read_build_exit_code(runtime, cid, build_receipt, environment, arguments.engine_timeout)
                    result["testRun"]["buildExitCode"] = build_exit
                build_failure_kind = classify_non_test_build_failure(
                    combined_log, parsed, testcase_output, exit_code=build_exit
                )
                if build_receipt is not None and build_failure_kind in {"none", "ambiguous-compiler-output"}:
                    if build_exit is None:
                        build_failure_kind = "test-build-status-unknown"
                    elif test_run["exitCode"] != 0 and build_failure_kind == "none":
                        build_failure_kind = "test-report-display-failure"
                build_failure = build_failure_kind != "none"
                outcomes = contract_test_outcomes(verifier, passed, failed)
                missing_f2p = outcomes["missingFailToPass"]
                failed_p2p = outcomes["failedPassToPass"]
                missing_p2p = outcomes["missingPassToPass"]
                result["testEvidence"] = {
                    "xmlComplete": xml_status["complete"],
                    "xmlReason": xml_status["reason"],
                    "xmlFiles": xml_status["files"],
                    "xmlBytes": xml_status.get("bytes", 0),
                    "reports": [
                        {
                            "path": path,
                            "bytes": len(document),
                            "sha256": sha256_bytes(document),
                            "base64": base64.b64encode(document).decode("ascii"),
                        }
                        for path, document in reports
                    ],
                    "parsedXmlFiles": parsed,
                    "passedTests": passed,
                    "failedTests": failed,
                    **outcomes,
                    "buildFailure": build_failure,
                    "buildFailureKind": build_failure_kind,
                }
                result["resolved"] = bool(
                    xml_status["complete"]
                    and parsed > 0
                    and parsed == len(reports)
                    and not build_failure
                    and not missing_f2p
                    and not failed_p2p
                    and not missing_p2p
                )
                if result["resolved"]:
                    result["unresolvedReason"] = ""
                elif not xml_status["complete"]:
                    result["unresolvedReason"] = "test-evidence-incomplete"
                elif build_failure:
                    result["unresolvedReason"] = build_failure_kind
                elif parsed == 0 or parsed != len(reports):
                    result["unresolvedReason"] = "test-evidence-unparsed"
                elif missing_f2p:
                    result["unresolvedReason"] = "fail-to-pass-missing"
                elif failed_p2p:
                    result["unresolvedReason"] = "pass-to-pass-failed"
                elif missing_p2p:
                    result["unresolvedReason"] = "pass-to-pass-missing"
                else:
                    result["unresolvedReason"] = "test-not-resolved"
        else:
            result["unresolvedReason"] = "candidate-patch-not-applicable"
    except EvaluationError as error:
        result["infrastructureFailure"] = str(error)
        result["unresolvedReason"] = "infrastructure-failure"
    finally:
        try:
            maven_settings.unlink(missing_ok=True)
            test_patch.unlink(missing_ok=True)
            candidate_patch.unlink(missing_ok=True)
            scratch.rmdir()
        except OSError:
            pass
        result["cleanupVerified"] = cleanup_container(
            runtime, result["runtime"]["family"], cid, name, "polybench-verifier",
            create_attempted, environment, arguments.engine_timeout,
        )
        if not result["cleanupVerified"]:
            result["infrastructureFailure"] = (
                result["infrastructureFailure"] + "; " if result["infrastructureFailure"] else ""
            ) + "container removal was not acknowledged"
            result["unresolvedReason"] = "infrastructure-failure"
        result["settled"] = not result["infrastructureFailure"] and result["cleanupVerified"]
        if not result["settled"]:
            result["resolved"] = False
        result["finishedAt"] = utc_now()
    return result, bool(result["settled"])


def parser() -> argparse.ArgumentParser:
    result = argparse.ArgumentParser(description=__doc__)
    result.add_argument("--materialized", required=True, type=Path)
    result.add_argument("--task", required=True)
    result.add_argument("--patch", required=True, type=Path)
    result.add_argument("--runtime", required=True)
    result.add_argument("--output", required=True, type=Path)
    result.add_argument("--pull", action="store_true")
    result.add_argument("--hydrated-maven-cache", type=Path)
    result.add_argument("--timeout", type=int, default=1800)
    result.add_argument("--engine-timeout", type=int, default=30)
    result.add_argument("--cpus", default="4")
    result.add_argument("--memory", default="12g")
    result.add_argument("--pids", type=int, default=2048)
    return result


def main() -> int:
    arguments = parser().parse_args()
    try:
        output = arguments.output.absolute()
        if not output.parent.is_dir():
            raise EvaluationError("--output parent must already exist")
        if output.exists():
            raise EvaluationError(f"output already exists; refusing overwrite: {output}")
        materialized = arguments.materialized.resolve(strict=True)
        if inside(output.parent.resolve() / output.name, materialized):
            raise EvaluationError("--output must remain outside the materialized corpus")
        evaluation, settled = evaluate(arguments)
        write_result(output, evaluation)
        print(json.dumps(evaluation, ensure_ascii=False, indent=2, sort_keys=True))
        return 0 if settled else 2
    except (EvaluationError, OSError) as error:
        print(f"polybench-evaluator: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
