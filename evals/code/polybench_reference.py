#!/usr/bin/env python3
"""Extract a hash-anchored reference patch without exposing it to the model corpus."""

from __future__ import annotations

import csv
from pathlib import Path
from typing import Any

from polybench_corpus import RECORD_FIELDS, dataset_records, load_lock
from polybench_evaluator import (
    EvaluationError,
    HEX_64,
    load_json,
    sha256_bytes,
)


REFERENCE_LOCK = (
    Path(__file__).with_name("corpus")
    / "polybench-java-development-v1-reference-patches.lock.json"
)
CORPUS_LOCK = (
    Path(__file__).with_name("corpus") / "polybench-java-development-v1.lock.json"
)


def load_reference_lock(path: Path = REFERENCE_LOCK) -> dict[str, Any]:
    value, _ = load_json(path.resolve(strict=True))
    if not isinstance(value, dict) or set(value) != {
        "schemaVersion",
        "lock",
        "source",
        "tasks",
    }:
        raise EvaluationError("reference patch lock has an invalid root schema")
    if (
        value["schemaVersion"] != 1
        or value["lock"] != "compileflow-polybench-reference-patch-digests-v1"
    ):
        raise EvaluationError("reference patch lock identity has drifted")
    source = value["source"]
    if not isinstance(source, dict) or set(source) != {"dataset", "sha256", "bytes"}:
        raise EvaluationError("reference patch lock source schema is invalid")
    if (
        source["dataset"] != "AmazonScience/SWE-PolyBench_Verified"
        or not isinstance(source["sha256"], str)
        or HEX_64.fullmatch(source["sha256"]) is None
        or type(source["bytes"]) is not int
        or source["bytes"] <= 0
    ):
        raise EvaluationError("reference patch lock source identity is invalid")
    tasks = value["tasks"]
    if not isinstance(tasks, list) or not tasks:
        raise EvaluationError("reference patch lock tasks must be non-empty")
    identities: set[str] = set()
    for index, task in enumerate(tasks):
        if not isinstance(task, dict) or set(task) != {"taskId", "sha256", "bytes"}:
            raise EvaluationError(f"reference patch lock task {index} is invalid")
        task_id = task["taskId"]
        if (
            not isinstance(task_id, str)
            or not task_id
            or task_id in identities
            or not isinstance(task["sha256"], str)
            or HEX_64.fullmatch(task["sha256"]) is None
            or type(task["bytes"]) is not int
            or task["bytes"] <= 0
        ):
            raise EvaluationError(f"reference patch lock task {index} is invalid")
        identities.add(task_id)
    if [task["taskId"] for task in tasks] != sorted(identities):
        raise EvaluationError("reference patch lock tasks must be sorted")
    return value


def reference_identity(
    task_id: str, path: Path = REFERENCE_LOCK
) -> dict[str, Any]:
    lock = load_reference_lock(path)
    for task in lock["tasks"]:
        if task["taskId"] == task_id:
            return {
                "taskId": task_id,
                "sha256": task["sha256"],
                "bytes": task["bytes"],
                "source": dict(lock["source"]),
            }
    raise EvaluationError(f"reference patch lock does not contain task: {task_id}")


def extract_reference_patch(
    dataset: Path,
    task_id: str,
    metadata: dict[str, Any],
    contract: dict[str, Any],
) -> tuple[bytes, dict[str, Any]]:
    """Return the reviewed source row's patch after full corpus and digest validation."""
    if dataset.is_symlink():
        raise EvaluationError("reference dataset must not be a symbolic link")
    source = dataset.resolve(strict=True)
    if not source.is_file():
        raise EvaluationError("reference dataset must be a regular file")
    identity = reference_identity(task_id)
    for name in ("dataset", "sha256", "bytes"):
        if metadata["source"].get(name) != identity["source"][name]:
            raise EvaluationError(f"reference dataset {name} differs from corpus metadata")

    corpus_lock = load_lock(CORPUS_LOCK.resolve(strict=True))
    records = dataset_records(corpus_lock, source)
    selected = next((record for record in records if record["id"] == task_id), None)
    if selected is None:
        raise EvaluationError(f"reference dataset does not contain task: {task_id}")
    for field in (name for name in RECORD_FIELDS if name != "problemStatement"):
        if selected[field] != contract[field]:
            raise EvaluationError(f"reference dataset contract drifted: {field}")

    csv.field_size_limit(64 * 1024 * 1024)
    patch: bytes | None = None
    matches = 0
    with source.open(newline="", encoding="utf-8") as stream:
        reader = csv.DictReader(stream)
        if reader.fieldnames is None or "patch" not in reader.fieldnames:
            raise EvaluationError("reference dataset is missing its patch column")
        for row in reader:
            if row.get("instance_id") != task_id:
                continue
            matches += 1
            patch = row["patch"].encode("utf-8")
    if matches != 1 or patch is None or not patch or b"\0" in patch:
        raise EvaluationError("reference dataset must contain one non-empty textual patch")
    if len(patch) != identity["bytes"] or sha256_bytes(patch) != identity["sha256"]:
        raise EvaluationError("reference patch bytes do not match the reviewed digest lock")
    return patch, identity
