"""Strict, dependency-free validation for frozen PolyBench Maven hydration artifacts."""

from __future__ import annotations

import hashlib
import json
import os
import stat
from pathlib import Path
from typing import Any


HYDRATION_EVIDENCE = "compileflow-polybench-maven-hydration-v1"
HYDRATION_JSON_LIMIT = 4 * 1024 * 1024
CACHE_FILE_LIMIT = 500_000
CACHE_BYTE_LIMIT = 8 * 1024 * 1024 * 1024
HOST_STORAGE_START_MINIMUM = 1024 * 1024 * 1024
HOST_STORAGE_COPY_MARGIN = 512 * 1024 * 1024
EVIDENCE_RESERVE_BYTES = 8 * 1024 * 1024
SNAPSHOT_CHUNK_BYTES = 1024 * 1024


class HydrationArtifactError(ValueError):
    pass


def _sha256_bytes(value: bytes) -> str:
    return hashlib.sha256(value).hexdigest()


def _sha256_file(path: Path) -> str:
    return _sha256_bytes(path.read_bytes())


def _unique_object(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise HydrationArtifactError(f"duplicate JSON key: {key}")
        result[key] = value
    return result


def snapshot_cache(root: Path) -> tuple[str, int, int]:
    digest = hashlib.sha256()
    files = 0
    total = 0
    for path in sorted(root.rglob("*"), key=lambda item: item.relative_to(root).as_posix()):
        relative = path.relative_to(root).as_posix()
        if path.is_symlink():
            raise HydrationArtifactError(
                f"symbolic links are not allowed in hydrated cache: {relative}"
            )
        if path.is_file():
            mode = path.stat(follow_symlinks=False).st_mode
            if not stat.S_ISREG(mode):
                raise HydrationArtifactError(f"unsupported hydrated cache entry: {relative}")
            size = path.stat(follow_symlinks=False).st_size
            if size < 0 or total + size > CACHE_BYTE_LIMIT:
                raise HydrationArtifactError("hydrated cache exceeds the byte bound")
            kind = b"F"
        elif path.is_dir():
            continue
        else:
            raise HydrationArtifactError(f"unsupported hydrated cache entry: {relative}")
        files += 1
        total += size
        if files > CACHE_FILE_LIMIT or total > CACHE_BYTE_LIMIT:
            raise HydrationArtifactError("hydrated cache exceeds the file or byte bound")
        name = relative.encode("utf-8")
        digest.update(kind)
        digest.update(len(name).to_bytes(4, "big"))
        digest.update(name)
        digest.update(size.to_bytes(8, "big"))
        with path.open("rb") as stream:
            while chunk := stream.read(SNAPSHOT_CHUNK_BYTES):
                digest.update(chunk)
    return digest.hexdigest(), files, total


def load_hydrated_maven_cache(
    value: Path | None,
    materialized: Path,
    metadata: dict[str, Any],
    verifier: dict[str, Any],
    metadata_digest: str,
    task_digest: str,
) -> tuple[Path | None, dict[str, Any] | None]:
    if value is None:
        return None, None
    if value.is_symlink():
        raise HydrationArtifactError("--hydrated-maven-cache must not be a symlink")
    root = value.resolve(strict=True)
    if not root.is_dir():
        raise HydrationArtifactError("--hydrated-maven-cache must be a directory")
    if root.is_relative_to(materialized):
        raise HydrationArtifactError("hydrated Maven cache must remain outside the corpus")
    evidence_path = root / "hydration.json"
    if evidence_path.is_symlink() or not evidence_path.is_file():
        raise HydrationArtifactError("hydrated Maven cache lacks regular hydration.json")
    if evidence_path.stat().st_size <= 0 or evidence_path.stat().st_size > HYDRATION_JSON_LIMIT:
        raise HydrationArtifactError("hydration.json exceeds the evidence bound")
    try:
        evidence = json.loads(
            evidence_path.read_text(encoding="utf-8"), object_pairs_hook=_unique_object
        )
    except (UnicodeError, json.JSONDecodeError, ValueError) as error:
        raise HydrationArtifactError(f"hydration.json must be strict JSON: {error}") from error
    if not isinstance(evidence, dict):
        raise HydrationArtifactError("hydration.json must contain an object")
    hydrator = Path(__file__).with_name("polybench_maven_hydration.py")
    expected = {
        "schemaVersion": 1,
        "evidence": HYDRATION_EVIDENCE,
        "hydratorRevision": _sha256_file(hydrator),
        "taskId": verifier["id"],
        "repository": verifier["repository"],
        "baseCommit": verifier["baseCommit"],
        "image": verifier["image"],
        "platform": metadata["evaluator"]["architecture"],
        "testPatchSha256": _sha256_bytes(verifier["testPatch"].encode("utf-8")),
        "testCommandSha256": _sha256_bytes(verifier["testCommand"].encode("utf-8")),
        "cacheReady": True,
        "cleanupVerified": True,
        "settled": True,
        "infrastructureFailure": "",
        "referencePatchUsed": False,
        "modelWorkspaceUsed": False,
        "taskSuccessEvaluated": False,
        "modelResults": 0,
    }
    for name, required in expected.items():
        if evidence.get(name) != required:
            raise HydrationArtifactError(f"hydration evidence {name} drifted")
    corpus = evidence.get("corpus")
    if not isinstance(corpus, dict) or corpus != {
        "id": metadata["corpusId"],
        "metadataSha256": metadata_digest,
        "sourceSha256": metadata["source"]["sha256"],
        "selectedRecordsSha256": metadata["selection"]["selectedRecordsSha256"],
        "taskContractSha256": task_digest,
    }:
        raise HydrationArtifactError("hydration evidence corpus identity drifted")
    network = evidence.get("network")
    if not isinstance(network, dict) or network != {
        "phase": "dependency-hydration",
        "containerNetwork": "default",
        "mavenMirror": "https://repo.maven.apache.org/maven2",
        "hostMounts": [],
        "providerCredentialEnvironmentForwarded": [],
        "referencePatchForwarded": False,
    }:
        raise HydrationArtifactError("hydration evidence network boundary drifted")
    command = evidence.get("hydrationCommand")
    if (
        not isinstance(command, dict)
        or command.get("startError") is not None
        or command.get("timedOut") is not False
        or type(command.get("exitCode")) is not int
        or type(command.get("durationMs")) is not int
        or command["durationMs"] < 0
    ):
        raise HydrationArtifactError("hydration command did not complete within bounds")
    cache = evidence.get("cache")
    if not isinstance(cache, dict) or cache.get("relativePath") != "repository":
        raise HydrationArtifactError("hydration cache record is invalid")
    repository = root / "repository"
    if repository.is_symlink() or not repository.is_dir():
        raise HydrationArtifactError("hydrated Maven repository must be a real directory")
    digest, files, total = snapshot_cache(repository)
    if files <= 0:
        raise HydrationArtifactError("hydrated Maven repository is empty")
    if (
        cache.get("treeSha256") != digest
        or cache.get("files") != files
        or cache.get("bytes") != total
        or cache.get("lastUpdatedFiles") != 0
        or any(path.name.endswith(".lastUpdated") for path in repository.rglob("*"))
    ):
        raise HydrationArtifactError("hydrated Maven repository bytes drifted")
    storage = evidence.get("hostStorage")
    if (
        not isinstance(storage, dict)
        or storage.get("minimumStartFreeBytes") != HOST_STORAGE_START_MINIMUM
        or storage.get("evidenceReserveBytes") != EVIDENCE_RESERVE_BYTES
        or type(storage.get("initialFreeBytes")) is not int
        or storage["initialFreeBytes"] < HOST_STORAGE_START_MINIMUM
        or type(storage.get("preCopyFreeBytes")) is not int
        or type(storage.get("requiredPreCopyFreeBytes")) is not int
        or type(storage.get("cachePreflightBytes")) is not int
        or storage["cachePreflightBytes"] < total
        or storage["requiredPreCopyFreeBytes"]
        != storage["cachePreflightBytes"] + HOST_STORAGE_COPY_MARGIN
        or storage["preCopyFreeBytes"] < storage["requiredPreCopyFreeBytes"]
    ):
        raise HydrationArtifactError("hydration host storage admission drifted")
    return repository, {
        "evidencePath": str(evidence_path),
        "evidenceSha256": _sha256_file(evidence_path),
        "cacheTreeSha256": digest,
        "cacheFiles": files,
        "cacheBytes": total,
        "hydrationCommandExitCode": command["exitCode"],
    }
