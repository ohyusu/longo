#!/usr/bin/env python3
"""Bundle publication must never replace a concurrently created foreign target."""

from __future__ import annotations

import hashlib
import json
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import pinned_product_host_manifest as manifest


FIXTURE_BYTES = {
    "java": b"not executed: deterministic Java fixture\n",
    "primary artifact.jar": b"deterministic primary archive bytes\n",
    "dependency artifact.jar": b"deterministic dependency archive bytes\n",
}
FOREIGN_BYTES = b"foreign owner content must remain unchanged\n"


def snapshot(path: Path) -> dict:
    try:
        info = path.lstat()
    except FileNotFoundError:
        return {"exists": False}
    result = {"exists": True, "device": info.st_dev, "inode": info.st_ino, "mode": info.st_mode}
    if stat.S_ISLNK(info.st_mode):
        result["link"] = os.readlink(path)
    elif stat.S_ISDIR(info.st_mode):
        result["children"] = {child.name: snapshot(child) for child in sorted(path.iterdir())}
    else:
        result["sha256"] = hashlib.sha256(path.read_bytes()).hexdigest()
    return result


class PinnedBundlePublicationTest(unittest.TestCase):
    # The evidence driver supplies one private parent for identical paths across phases.
    fixture_parent: Path | None = None

    def setUp(self) -> None:
        self.temporary = None
        if self.fixture_parent is None:
            self.temporary = tempfile.TemporaryDirectory(prefix="pinned bundle publication ")
            self.root = Path(self.temporary.name).resolve()
        else:
            self.root = self.fixture_parent / self._testMethodName
            self.root.mkdir(mode=0o700)
        self.bundle = self.root / "bundle"
        self.output = self.root / "manifest.json"
        self.classpath = self.root / "compile classpath.txt"
        for name, content in FIXTURE_BYTES.items():
            (self.root / name).write_bytes(content)
        (self.root / "java").chmod(0o700)
        self.classpath.write_text(str(self.root / "dependency artifact.jar"), encoding="utf-8")
        self.before_inputs = self.input_hashes()

    def tearDown(self) -> None:
        for path in self.root.iterdir():
            if path.is_dir() and not path.is_symlink():
                path.chmod(0o700)
        if self.temporary is not None:
            self.temporary.cleanup()
        else:
            shutil.rmtree(self.root)

    def input_hashes(self) -> dict[str, str]:
        return {
            name: hashlib.sha256((self.root / name).read_bytes()).hexdigest()
            for name in [*FIXTURE_BYTES, "compile classpath.txt"]
        }

    def invoke(self) -> int:
        argv = [
            str(Path(manifest.__file__)),
            "--java", str(self.root / "java"),
            "--classpath-file", str(self.classpath),
            "--primary-jar", str(self.root / "primary artifact.jar"),
            "--bundle-directory", str(self.bundle),
            "--runtime-version", "publication-fixture",
            "--output", str(self.output),
        ]
        with mock.patch.object(sys, "argv", argv):
            return manifest.main()

    def create_competing_target(self, kind: str) -> Path | None:
        target = None
        if kind in {"empty_directory", "nonempty_directory"}:
            self.bundle.mkdir()
            self.bundle.chmod(0o751)
            if kind == "nonempty_directory":
                (self.bundle / "foreign.txt").write_bytes(FOREIGN_BYTES)
                (self.bundle / "foreign.txt").chmod(0o640)
        elif kind == "file":
            self.bundle.write_bytes(FOREIGN_BYTES)
            self.bundle.chmod(0o640)
        elif kind in {"directory_link", "dangling_link"}:
            target = self.root / "foreign target"
            if kind == "directory_link":
                target.mkdir()
                target.chmod(0o751)
                (target / "foreign.txt").write_bytes(FOREIGN_BYTES)
            self.bundle.symlink_to(target, target_is_directory=True)
        else:
            raise AssertionError(kind)
        return target

    def assert_concurrent_target_preserved(self, kind: str) -> None:
        real_copy = manifest.copy_pinned
        copied = []
        before = None
        link_target = None
        before_link_target = None

        def copy_then_compete(source, staging, bundle, index):
            nonlocal before, link_target, before_link_target
            entry = real_copy(source, staging, bundle, index)
            copied.append(index)
            if index == 1:
                link_target = self.create_competing_target(kind)
                before = snapshot(self.bundle)
                before_link_target = snapshot(link_target) if link_target else None
            return entry

        failure = None
        with mock.patch.object(manifest, "copy_pinned", side_effect=copy_then_compete):
            try:
                self.invoke()
            except (OSError, subprocess.CalledProcessError) as error:
                failure = error
        after = snapshot(self.bundle)
        after_link_target = snapshot(link_target) if link_target else None
        self.observation = {
            "kind": kind, "copied_indices": copied,
            "inputs_before": self.before_inputs, "inputs_after": self.input_hashes(),
            "refused": failure is not None,
            "failure_type": type(failure).__name__ if failure else None,
            "helper_exit": failure.returncode if isinstance(failure, subprocess.CalledProcessError) else None,
            "target_before": before, "target_after": after,
            "link_target_before": before_link_target, "link_target_after": after_link_target,
            "manifest_exists": self.output.exists(),
            "staging_left": sorted(path.name for path in self.root.glob(".bundle.*")),
        }
        self.assertEqual([0, 1], copied)
        self.assertEqual(self.before_inputs, self.input_hashes())
        with self.subTest(check="refused"):
            self.assertIsNotNone(failure)
        with self.subTest(check="foreign_target_preserved"):
            self.assertEqual(before, after)
        with self.subTest(check="link_target_preserved"):
            self.assertEqual(before_link_target, after_link_target)
        with self.subTest(check="no_manifest"):
            self.assertFalse(self.output.exists())
        with self.subTest(check="no_staging"):
            self.assertEqual([], self.observation["staging_left"])

    def test_concurrent_empty_directory(self) -> None:
        self.assert_concurrent_target_preserved("empty_directory")

    def test_concurrent_nonempty_directory(self) -> None:
        self.assert_concurrent_target_preserved("nonempty_directory")

    def test_concurrent_file(self) -> None:
        self.assert_concurrent_target_preserved("file")

    def test_concurrent_directory_link(self) -> None:
        self.assert_concurrent_target_preserved("directory_link")

    def test_concurrent_dangling_link(self) -> None:
        self.assert_concurrent_target_preserved("dangling_link")

    def test_preexisting_target_is_rejected_before_copy(self) -> None:
        self.create_competing_target("empty_directory")
        before = snapshot(self.bundle)
        with mock.patch.object(manifest, "copy_pinned", wraps=manifest.copy_pinned) as copied:
            with self.assertRaisesRegex(ValueError, "new absolute path"):
                self.invoke()
        self.observation = {
            "kind": "preexisting", "copied_count": copied.call_count,
            "inputs_before": self.before_inputs, "inputs_after": self.input_hashes(),
            "target_before": before, "target_after": snapshot(self.bundle),
            "manifest_exists": self.output.exists(),
            "staging_left": sorted(path.name for path in self.root.glob(".bundle.*")),
        }
        copied.assert_not_called()
        self.assertEqual(before, snapshot(self.bundle))
        self.assertEqual(self.before_inputs, self.input_hashes())
        self.assertFalse(self.output.exists())
        self.assertEqual([], self.observation["staging_left"])

    def test_new_bundle_is_published_with_pinned_contents(self) -> None:
        code = self.invoke()
        result = json.loads(self.output.read_text())
        expected = [FIXTURE_BYTES["primary artifact.jar"], FIXTURE_BYTES["dependency artifact.jar"]]
        entries = result["classpath"]
        self.observation = {
            "kind": "new", "exit": code,
            "inputs_before": self.before_inputs, "inputs_after": self.input_hashes(),
            "entry_sha256": [entry["sha256"] for entry in entries],
            "bundle_mode": stat.S_IMODE(self.bundle.stat().st_mode),
            "manifest_mode": stat.S_IMODE(self.output.stat().st_mode),
            "staging_left": sorted(path.name for path in self.root.glob(".bundle.*")),
        }
        self.assertEqual(0, code)
        self.assertEqual(2, len(entries))
        for entry, content in zip(entries, expected, strict=True):
            copied = Path(entry["path"])
            self.assertEqual(self.bundle, copied.parent)
            self.assertEqual(content, copied.read_bytes())
            self.assertEqual(hashlib.sha256(content).hexdigest(), entry["sha256"])
            self.assertEqual(0o400, stat.S_IMODE(copied.stat().st_mode))
        self.assertEqual(self.before_inputs, self.input_hashes())
        self.assertEqual(0o500, self.observation["bundle_mode"])
        self.assertEqual(0o600, self.observation["manifest_mode"])
        self.assertEqual([], self.observation["staging_left"])


if __name__ == "__main__":
    unittest.main()
