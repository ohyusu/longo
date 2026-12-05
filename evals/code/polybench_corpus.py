#!/usr/bin/env python3
"""Validate and materialize a frozen, gold-patch-free JVM development corpus."""

from __future__ import annotations

import argparse
import ast
import csv
import hashlib
import json
import os
import re
import shutil
import sys
import tempfile
from collections import Counter
from pathlib import Path
from typing import Any


LOCK_LIMIT = 1024 * 1024
DATASET_LIMIT = 64 * 1024 * 1024
HEX_40 = re.compile(r"[0-9a-f]{40}")
SHA_256 = re.compile(r"[0-9a-f]{64}")
TASK_ID = re.compile(r"[a-z0-9_.-]+__[a-z0-9_.-]+-[0-9]+")
REPOSITORY = re.compile(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
REQUIRED_COLUMNS = {
    "repo",
    "pull_number",
    "instance_id",
    "base_commit",
    "patch",
    "test_patch",
    "problem_statement",
    "created_at",
    "language",
    "Dockerfile",
    "P2P",
    "F2P",
    "test_command",
    "task_category",
}
RECORD_FIELDS = (
    "id",
    "repository",
    "baseCommit",
    "pullNumber",
    "createdAt",
    "category",
    "problemStatement",
    "testPatch",
    "dockerfile",
    "testCommand",
    "failToPass",
    "passToPass",
)


class CorpusError(RuntimeError):
    pass


def unique_object(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise CorpusError(f"duplicate JSON key: {key}")
        result[key] = value
    return result


def strict_json(path: Path) -> Any:
    data = path.read_bytes()
    if len(data) > LOCK_LIMIT:
        raise CorpusError(f"lock exceeds {LOCK_LIMIT} bytes: {path}")
    try:
        return json.loads(data, object_pairs_hook=unique_object)
    except (json.JSONDecodeError, UnicodeDecodeError) as error:
        raise CorpusError(f"invalid strict JSON in {path}: {error}") from error


def require_keys(value: dict[str, Any], expected: set[str], where: str) -> None:
    missing = sorted(expected - value.keys())
    unknown = sorted(value.keys() - expected)
    if missing:
        raise CorpusError(f"{where} is missing keys: {', '.join(missing)}")
    if unknown:
        raise CorpusError(f"{where} has unknown keys: {', '.join(unknown)}")


def require_text(value: Any, where: str) -> str:
    if not isinstance(value, str) or not value or "\0" in value:
        raise CorpusError(f"{where} must be non-empty text")
    return value


def require_sha(value: Any, where: str) -> str:
    text = require_text(value, where)
    if SHA_256.fullmatch(text) is None:
        raise CorpusError(f"{where} must be a lowercase SHA-256")
    return text


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def canonical_json(value: Any) -> bytes:
    return json.dumps(
        value, ensure_ascii=False, sort_keys=True, separators=(",", ":")
    ).encode("utf-8")


def load_lock(path: Path) -> dict[str, Any]:
    value = strict_json(path)
    if not isinstance(value, dict):
        raise CorpusError("corpus lock must be an object")
    require_keys(
        value,
        {
            "schemaVersion",
            "corpusId",
            "purpose",
            "source",
            "evaluator",
            "selection",
            "contamination",
            "tasks",
        },
        "lock",
    )
    if value["schemaVersion"] != 1:
        raise CorpusError("only corpus lock schemaVersion 1 is supported")
    require_text(value["corpusId"], "lock.corpusId")
    if value["purpose"] != "development":
        raise CorpusError("the checked-in public corpus must be development-only")

    source = value["source"]
    if not isinstance(source, dict):
        raise CorpusError("lock.source must be an object")
    require_keys(
        source,
        {"dataset", "url", "sha256", "bytes", "license"},
        "lock.source",
    )
    require_text(source["dataset"], "lock.source.dataset")
    url = require_text(source["url"], "lock.source.url")
    if not url.startswith("https://huggingface.co/datasets/"):
        raise CorpusError("lock.source.url must use the reviewed HTTPS dataset host")
    require_sha(source["sha256"], "lock.source.sha256")
    if type(source["bytes"]) is not int or not 1 <= source["bytes"] <= DATASET_LIMIT:
        raise CorpusError("lock.source.bytes is outside the safe dataset bound")
    if source["license"] != "MIT":
        raise CorpusError("the reviewed source dataset license must remain MIT")

    evaluator = value["evaluator"]
    if not isinstance(evaluator, dict):
        raise CorpusError("lock.evaluator must be an object")
    require_keys(
        evaluator,
        {"repository", "revision", "registryPrefix", "imageTag", "architecture"},
        "lock.evaluator",
    )
    if evaluator["repository"] != "https://github.com/amazon-science/SWE-PolyBench":
        raise CorpusError("lock.evaluator.repository has drifted")
    if HEX_40.fullmatch(require_text(evaluator["revision"], "lock.evaluator.revision")) is None:
        raise CorpusError("lock.evaluator.revision must be a 40-character commit")
    if evaluator["registryPrefix"] != "ghcr.io/timesler/swe-polybench.eval.x86_64.":
        raise CorpusError("lock.evaluator.registryPrefix has drifted")
    require_text(evaluator["imageTag"], "lock.evaluator.imageTag")
    if evaluator["architecture"] != "linux/amd64":
        raise CorpusError("lock.evaluator.architecture must remain explicit")

    selection = value["selection"]
    if not isinstance(selection, dict):
        raise CorpusError("lock.selection must be an object")
    require_keys(
        selection,
        {"taskCount", "repositoryCount", "categories", "selectedRecordsSha256"},
        "lock.selection",
    )
    if selection["taskCount"] != 30 or selection["repositoryCount"] < 3:
        raise CorpusError("development lock must contain exactly 30 tasks from 3+ repositories")
    require_sha(selection["selectedRecordsSha256"], "lock.selection.selectedRecordsSha256")
    if not isinstance(selection["categories"], dict) or not selection["categories"]:
        raise CorpusError("lock.selection.categories must be a non-empty object")
    if any(
        category not in {"Bug Fix", "Feature", "Refactoring"}
        or type(count) is not int
        or count < 1
        for category, count in selection["categories"].items()
    ):
        raise CorpusError("lock.selection.categories is invalid")
    if sum(selection["categories"].values()) != selection["taskCount"]:
        raise CorpusError("lock.selection category count does not equal taskCount")

    contamination = value["contamination"]
    if not isinstance(contamination, dict):
        raise CorpusError("lock.contamination must be an object")
    require_keys(
        contamination,
        {"origin", "trainingRisk", "benchmarkEligible", "notes"},
        "lock.contamination",
    )
    if contamination["origin"] != "upstream-public-benchmark":
        raise CorpusError("lock.contamination.origin has drifted")
    require_text(contamination["trainingRisk"], "lock.contamination.trainingRisk")
    require_text(contamination["notes"], "lock.contamination.notes")
    if contamination["benchmarkEligible"] is not False:
        raise CorpusError("public development tasks must not be labelled held-out eligible")

    tasks = value["tasks"]
    if not isinstance(tasks, list) or len(tasks) != selection["taskCount"]:
        raise CorpusError("lock.tasks must contain exactly taskCount entries")
    identifiers: set[str] = set()
    repositories: set[str] = set()
    categories: Counter[str] = Counter()
    for index, task in enumerate(tasks):
        where = f"lock.tasks[{index}]"
        if not isinstance(task, dict):
            raise CorpusError(f"{where} must be an object")
        require_keys(
            task,
            {"id", "repository", "baseCommit", "category", "imageDigest"},
            where,
        )
        task_id = require_text(task["id"], f"{where}.id")
        if TASK_ID.fullmatch(task_id) is None or task_id in identifiers:
            raise CorpusError(f"{where}.id must be unique and canonical")
        identifiers.add(task_id)
        repository = require_text(task["repository"], f"{where}.repository")
        if REPOSITORY.fullmatch(repository) is None:
            raise CorpusError(f"{where}.repository is invalid")
        repositories.add(repository)
        if HEX_40.fullmatch(require_text(task["baseCommit"], f"{where}.baseCommit")) is None:
            raise CorpusError(f"{where}.baseCommit must be a 40-character commit")
        category = task["category"]
        if category not in {"Bug Fix", "Feature", "Refactoring"}:
            raise CorpusError(f"{where}.category is invalid")
        categories[category] += 1
        image_digest = require_text(task["imageDigest"], f"{where}.imageDigest")
        if not image_digest.startswith("sha256:") or SHA_256.fullmatch(image_digest[7:]) is None:
            raise CorpusError(f"{where}.imageDigest must be a sha256 registry digest")
    if len(repositories) != selection["repositoryCount"]:
        raise CorpusError("lock repository count does not match selection")
    if dict(sorted(categories.items())) != dict(sorted(selection["categories"].items())):
        raise CorpusError("lock category distribution does not match selection")
    return value


def parse_test_list(value: str, where: str) -> list[str]:
    try:
        parsed = ast.literal_eval(value)
    except (SyntaxError, ValueError) as error:
        raise CorpusError(f"{where} is not a literal string list") from error
    if not isinstance(parsed, list) or any(not isinstance(item, str) or not item for item in parsed):
        raise CorpusError(f"{where} must contain non-empty test names")
    return parsed


def pull_number(value: str, where: str) -> int:
    try:
        number = float(value)
    except ValueError as error:
        raise CorpusError(f"{where} is not numeric") from error
    if not number.is_integer() or number < 1:
        raise CorpusError(f"{where} must be a positive integer")
    return int(number)


def dataset_records(lock: dict[str, Any], dataset: Path) -> list[dict[str, Any]]:
    data = dataset.read_bytes()
    source = lock["source"]
    if len(data) != source["bytes"]:
        raise CorpusError(
            f"dataset byte size mismatch: expected {source['bytes']}, got {len(data)}"
        )
    actual_digest = sha256_bytes(data)
    if actual_digest != source["sha256"]:
        raise CorpusError(
            f"dataset digest mismatch: expected {source['sha256']}, got {actual_digest}"
        )

    locked_tasks = {task["id"]: task for task in lock["tasks"]}
    selected: dict[str, dict[str, Any]] = {}
    seen: set[str] = set()
    csv.field_size_limit(DATASET_LIMIT)
    with dataset.open(newline="", encoding="utf-8") as stream:
        reader = csv.DictReader(stream)
        if reader.fieldnames is None or not REQUIRED_COLUMNS.issubset(reader.fieldnames):
            raise CorpusError("dataset is missing required columns")
        for row_index, row in enumerate(reader, 2):
            task_id = row.get("instance_id", "")
            if not task_id:
                raise CorpusError(f"dataset row {row_index} has no instance_id")
            if task_id in seen:
                raise CorpusError(f"dataset has duplicate instance_id: {task_id}")
            seen.add(task_id)
            if task_id not in locked_tasks:
                continue
            if row.get("language", "").lower() != "java":
                raise CorpusError(f"selected task is not Java: {task_id}")
            selected[task_id] = {
                "id": task_id,
                "repository": row["repo"],
                "baseCommit": row["base_commit"],
                "pullNumber": pull_number(row["pull_number"], f"{task_id}.pull_number"),
                "createdAt": row["created_at"],
                "category": row["task_category"],
                "problemStatement": row["problem_statement"],
                "testPatch": row["test_patch"],
                "dockerfile": row["Dockerfile"],
                "testCommand": row["test_command"],
                "failToPass": parse_test_list(row["F2P"], f"{task_id}.F2P"),
                "passToPass": parse_test_list(row["P2P"], f"{task_id}.P2P"),
            }
    missing = sorted(locked_tasks.keys() - selected.keys())
    if missing:
        raise CorpusError(f"dataset is missing selected tasks: {', '.join(missing)}")

    records = [selected[task_id] for task_id in sorted(selected)]
    for record in records:
        locked = locked_tasks[record["id"]]
        for field in ("repository", "baseCommit", "category"):
            if record[field] != locked[field]:
                raise CorpusError(
                    f"selected task {record['id']} field {field} has drifted"
                )
        if not record["problemStatement"].strip():
            raise CorpusError(f"selected task has an empty problem statement: {record['id']}")
        if not record["testPatch"].strip() or not record["dockerfile"].strip():
            raise CorpusError(f"selected task lacks verifier material: {record['id']}")
        if not record["testCommand"].strip() or not record["failToPass"]:
            raise CorpusError(f"selected task lacks behavioral verification: {record['id']}")
    actual_records_digest = sha256_bytes(canonical_json(records))
    expected_records_digest = lock["selection"]["selectedRecordsSha256"]
    if actual_records_digest != expected_records_digest:
        raise CorpusError(
            "selected record digest mismatch: "
            f"expected {expected_records_digest}, got {actual_records_digest}"
        )
    return records


def materialize(lock: dict[str, Any], records: list[dict[str, Any]], output: Path) -> None:
    if output.exists():
        raise CorpusError(f"output already exists; refusing to overwrite: {output}")
    parent = output.parent.resolve()
    if not parent.is_dir():
        raise CorpusError(f"output parent does not exist: {parent}")
    temporary = Path(tempfile.mkdtemp(prefix=f".{output.name}.", dir=parent))
    try:
        prompts = temporary / "prompts"
        verifier = temporary / "verifier"
        prompts.mkdir()
        verifier.mkdir()
        locked_tasks = {task["id"]: task for task in lock["tasks"]}
        for record in records:
            task_id = record["id"]
            (prompts / f"{task_id}.md").write_text(
                record["problemStatement"], encoding="utf-8"
            )
            verifier_record = {field: record[field] for field in RECORD_FIELDS if field != "problemStatement"}
            verifier_record["image"] = (
                lock["evaluator"]["registryPrefix"]
                + task_id
                + "@"
                + locked_tasks[task_id]["imageDigest"]
            )
            (verifier / f"{task_id}.json").write_text(
                json.dumps(verifier_record, ensure_ascii=False, indent=2) + "\n",
                encoding="utf-8",
            )
        metadata = {
            "schemaVersion": 1,
            "corpusId": lock["corpusId"],
            "purpose": lock["purpose"],
            "source": lock["source"],
            "evaluator": lock["evaluator"],
            "selection": lock["selection"],
            "contamination": lock["contamination"],
            "goldPatchIncluded": False,
        }
        (temporary / "metadata.json").write_text(
            json.dumps(metadata, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        os.replace(temporary, output)
    except BaseException:
        shutil.rmtree(temporary, ignore_errors=True)
        raise


def parser() -> argparse.ArgumentParser:
    result = argparse.ArgumentParser(description=__doc__)
    subparsers = result.add_subparsers(dest="command", required=True)
    validate = subparsers.add_parser("validate-lock")
    validate.add_argument("--lock", required=True, type=Path)
    materialize_parser = subparsers.add_parser("materialize")
    materialize_parser.add_argument("--lock", required=True, type=Path)
    materialize_parser.add_argument("--dataset", required=True, type=Path)
    materialize_parser.add_argument("--output", required=True, type=Path)
    return result


def main() -> int:
    arguments = parser().parse_args()
    try:
        lock = load_lock(arguments.lock.resolve())
        if arguments.command == "validate-lock":
            print(
                "External JVM corpus lock verified: "
                f"tasks={len(lock['tasks'])} "
                f"repositories={lock['selection']['repositoryCount']} "
                "model_results=0"
            )
            return 0
        records = dataset_records(lock, arguments.dataset.resolve())
        materialize(lock, records, arguments.output)
        print(
            "External JVM corpus materialized: "
            f"tasks={len(records)} "
            f"repositories={lock['selection']['repositoryCount']} "
            "gold_patch_included=false model_results=0"
        )
        return 0
    except (CorpusError, OSError) as error:
        print(f"polybench-corpus: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
