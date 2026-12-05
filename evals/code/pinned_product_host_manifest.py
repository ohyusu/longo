#!/usr/bin/env python3
"""Create an owner-private, byte-pinned Java Product Host classpath manifest."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import tempfile
from pathlib import Path


MAIN_CLASS = "io.github.ohyusu.longo.appserver.LongoAppServerMain"
RUNTIME_VERSION = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")


def resolved_regular_file(path: Path, *, executable: bool = False) -> Path:
    if not path.is_absolute() or path.is_symlink():
        raise ValueError("pinned inputs must be absolute non-symlink paths")
    resolved = path.resolve(strict=True)
    file_stat = resolved.stat()
    if not stat.S_ISREG(file_stat.st_mode) or file_stat.st_size <= 0:
        raise ValueError("pinned inputs must be non-empty regular files")
    if executable and not os.access(resolved, os.X_OK):
        raise ValueError("pinned Java runtime must be executable")
    return resolved


def pinned(path: Path, *, executable: bool = False) -> dict[str, str]:
    resolved = resolved_regular_file(path, executable=executable)
    digest = hashlib.sha256()
    with resolved.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return {"path": str(resolved), "sha256": digest.hexdigest()}


def classpath_destination_name(source: Path, index: int, digest: str) -> str:
    safe_name = source.name.encode("utf-8")[:80].decode("utf-8", errors="ignore") or "artifact"
    return f"{index:03d}-{digest}-{safe_name}"


def require_literal_classpath_path(path: Path) -> None:
    if os.pathsep in str(path) or path.name == "*":
        raise ValueError("classpath path cannot be represented literally by Java -cp")


def copy_pinned(source: Path, staging: Path, bundle: Path, index: int) -> dict[str, str]:
    # SHA-256 contributes only hex digits, so this checks the final path before any write.
    require_literal_classpath_path(bundle / classpath_destination_name(source, index, "0" * 64))
    source_flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
    temporary = staging / f".{index:03d}.copying"
    digest = hashlib.sha256()
    source_fd = os.open(source, source_flags)
    destination_fd = -1
    try:
        destination_fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        before = os.fstat(source_fd)
        if not stat.S_ISREG(before.st_mode) or before.st_size <= 0:
            raise ValueError("pinned inputs must be non-empty regular files")
        with os.fdopen(source_fd, "rb", closefd=True) as source_stream:
            source_fd = -1
            with os.fdopen(destination_fd, "wb", closefd=True) as destination_stream:
                destination_fd = -1
                for chunk in iter(lambda: source_stream.read(1024 * 1024), b""):
                    destination_stream.write(chunk)
                    digest.update(chunk)
                destination_stream.flush()
                os.fsync(destination_stream.fileno())
            after = os.fstat(source_stream.fileno())
        stable_fields = ("st_dev", "st_ino", "st_size", "st_mtime_ns", "st_ctime_ns")
        if any(getattr(before, field) != getattr(after, field) for field in stable_fields):
            raise ValueError(f"classpath input changed while it was copied: {source}")
    finally:
        if source_fd >= 0:
            os.close(source_fd)
        if destination_fd >= 0:
            os.close(destination_fd)
    destination_name = classpath_destination_name(source, index, digest.hexdigest())
    destination = staging / destination_name
    temporary.rename(destination)
    destination.chmod(0o400)
    return {"path": str(bundle / destination_name), "sha256": digest.hexdigest()}


def bundled_classpath(paths: list[Path], bundle: Path) -> list[dict[str, str]]:
    if not paths or len(paths) > 512:
        raise ValueError("classpath must contain 1..512 unique files")
    resolved_paths = [resolved_regular_file(path) for path in paths]
    if len(set(resolved_paths)) != len(resolved_paths):
        raise ValueError("classpath must contain 1..512 unique files")
    if not bundle.is_absolute() or bundle.exists() or bundle.is_symlink():
        raise ValueError("bundle directory must be a new absolute path")
    parent = bundle.parent
    if not parent.is_dir() or parent.is_symlink():
        raise ValueError("bundle directory parent must be an existing non-symlink directory")
    for index, source in enumerate(resolved_paths):
        require_literal_classpath_path(bundle / classpath_destination_name(source, index, "0" * 64))

    staging = Path(tempfile.mkdtemp(prefix=f".{bundle.name}.", dir=parent))
    staging.chmod(0o700)
    try:
        entries = [copy_pinned(path, staging, bundle, index) for index, path in enumerate(resolved_paths)]
        directory_fd = os.open(staging, os.O_RDONLY)
        try:
            os.fsync(directory_fd)
        finally:
            os.close(directory_fd)
        subprocess.run(
            [sys.executable, str(Path(__file__).resolve().parents[2] / "scripts/publish-new-directory.py"),
             str(staging), str(bundle)],
            check=True,
        )
        bundle.chmod(0o500)
        parent_fd = os.open(parent, os.O_RDONLY)
        try:
            os.fsync(parent_fd)
        finally:
            os.close(parent_fd)
        return entries
    except BaseException:
        if staging.exists():
            staging.chmod(0o700)
            shutil.rmtree(staging)
        raise


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", required=True, type=Path)
    parser.add_argument("--classpath-file", required=True, type=Path)
    parser.add_argument("--primary-jar", required=True, type=Path)
    parser.add_argument("--bundle-directory", required=True, type=Path)
    parser.add_argument("--runtime-version", required=True)
    parser.add_argument("--output", required=True, type=Path)
    arguments = parser.parse_args()
    if RUNTIME_VERSION.fullmatch(arguments.runtime_version) is None:
        raise ValueError("runtime version must match the Product Host manifest contract")
    if arguments.output.exists() or not arguments.output.parent.is_dir():
        raise ValueError("output must be a new file in an existing directory")
    classpath_text = arguments.classpath_file.read_text(encoding="utf-8").strip()
    classpath_paths = [arguments.primary_jar, *(Path(value) for value in classpath_text.split(os.pathsep) if value)]
    java_entry = pinned(arguments.java.resolve(strict=True), executable=True)
    entries = bundled_classpath(classpath_paths, arguments.bundle_directory)
    manifest = {
        "schemaVersion": 1,
        "java": java_entry,
        "classpath": entries,
        "mainClass": MAIN_CLASS,
        "runtimeVersion": arguments.runtime_version,
    }
    with arguments.output.open("x", encoding="utf-8") as stream:
        json.dump(manifest, stream, ensure_ascii=False, indent=2)
        stream.write("\n")
    arguments.output.chmod(0o600)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
