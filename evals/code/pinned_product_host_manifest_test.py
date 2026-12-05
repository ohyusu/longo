#!/usr/bin/env python3
"""Regression tests for the immutable Product Host classpath bundle."""

from __future__ import annotations

import hashlib
import json
import os
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import pinned_product_host_manifest as manifest


SCRIPT = Path(__file__).with_name("pinned_product_host_manifest.py")


class PinnedProductHostManifestTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temporary_directory = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary_directory.name).resolve()
        self.java = self.root / "java"
        self.primary = self.root / "primary.jar"
        self.dependency = self.root / "dependency.jar"
        self.classpath = self.root / "classpath.txt"
        self.java.write_bytes(b"java-runtime\n")
        self.java.chmod(0o700)
        self.primary.write_bytes(b"primary-v1\n")
        self.dependency.write_bytes(b"dependency-v1\n")
        self.classpath.write_text(str(self.dependency), encoding="utf-8")

    def tearDown(self) -> None:
        for directory in self.root.glob("bundle*"):
            if directory.is_dir():
                directory.chmod(0o700)
        self.temporary_directory.cleanup()

    def command(
        self,
        *,
        bundle: Path,
        output: Path,
        classpath: Path | None = None,
        runtime_version: str = "test-runtime",
    ) -> list[str]:
        return [
            sys.executable,
            str(SCRIPT),
            "--java",
            str(self.java),
            "--classpath-file",
            str(classpath or self.classpath),
            "--primary-jar",
            str(self.primary),
            "--bundle-directory",
            str(bundle),
            "--runtime-version",
            runtime_version,
            "--output",
            str(output),
        ]

    def test_manifest_uses_read_only_copies_unchanged_by_source_mutation(self) -> None:
        bundle = self.root / "bundle"
        output = self.root / "manifest.json"

        subprocess.run(self.command(bundle=bundle, output=output), check=True)
        manifest = json.loads(output.read_text(encoding="utf-8"))
        entries = manifest["classpath"]
        original_digests = [entry["sha256"] for entry in entries]

        self.primary.write_bytes(b"primary-v2\n")
        self.dependency.write_bytes(b"dependency-v2\n")

        self.assertEqual(stat.S_IMODE(bundle.stat().st_mode), 0o500)
        self.assertEqual(stat.S_IMODE(output.stat().st_mode), 0o600)
        for entry, expected_digest in zip(entries, original_digests, strict=True):
            copy = Path(entry["path"])
            self.assertEqual(copy.parent, bundle)
            self.assertNotIn(copy, (self.primary, self.dependency))
            self.assertEqual(stat.S_IMODE(copy.stat().st_mode), 0o400)
            self.assertEqual(hashlib.sha256(copy.read_bytes()).hexdigest(), expected_digest)

    def test_existing_bundle_and_duplicate_classpath_are_rejected_before_copy(self) -> None:
        existing_bundle = self.root / "bundle-existing"
        existing_bundle.mkdir()
        existing_result = subprocess.run(
            self.command(bundle=existing_bundle, output=self.root / "existing.json"),
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(existing_result.returncode, 0)
        self.assertIn("bundle directory must be a new absolute path", existing_result.stderr)

        duplicate_classpath = self.root / "duplicate-classpath.txt"
        duplicate_classpath.write_text(str(self.primary), encoding="utf-8")
        duplicate_bundle = self.root / "bundle-duplicate"
        duplicate_result = subprocess.run(
            self.command(
                bundle=duplicate_bundle,
                output=self.root / "duplicate.json",
                classpath=duplicate_classpath,
            ),
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(duplicate_result.returncode, 0)
        self.assertIn("classpath must contain 1..512 unique files", duplicate_result.stderr)
        self.assertFalse(duplicate_bundle.exists())

    def test_unrepresentable_bundle_is_rejected_before_staging_or_copy(self) -> None:
        bundle = self.root / f"bundle{os.pathsep}other"
        before = set(self.root.iterdir())
        with mock.patch.object(manifest.tempfile, "mkdtemp") as create_staging, \
                mock.patch.object(manifest, "copy_pinned") as copy:
            with self.assertRaisesRegex(ValueError, "cannot be represented literally by Java -cp"):
                manifest.bundled_classpath([self.primary, self.dependency], bundle)
        create_staging.assert_not_called()
        copy.assert_not_called()
        self.assertFalse(bundle.exists())
        self.assertEqual(set(self.root.iterdir()), before)

    def test_unrepresentable_final_name_is_rejected_before_any_copy(self) -> None:
        source = self.root / f"dependency{os.pathsep}other.jar"
        source.write_bytes(b"delimiter in a retained source basename\n")
        bundle = self.root / "bundle-invalid-entry"
        before = set(self.root.iterdir())
        with mock.patch.object(manifest.tempfile, "mkdtemp") as create_staging, \
                mock.patch.object(manifest, "copy_pinned") as copy:
            with self.assertRaisesRegex(ValueError, "cannot be represented literally by Java -cp"):
                manifest.bundled_classpath([self.primary, source], bundle)
        create_staging.assert_not_called()
        copy.assert_not_called()
        self.assertFalse(bundle.exists())
        self.assertEqual(set(self.root.iterdir()), before)

    @unittest.skipIf(os.name == "nt", "Windows does not allow a literal '*' filename")
    def test_source_wildcard_is_allowed_when_final_name_is_literal(self) -> None:
        source_directory = self.root / f"source{os.pathsep}directory"
        source_directory.mkdir()
        source = source_directory / "*"
        source.write_bytes(b"literal source bytes\n")
        bundle = self.root / "bundle-renamed-wildcard"
        entries = manifest.bundled_classpath([source], bundle)
        self.assertEqual(len(entries), 1)
        destination = Path(entries[0]["path"])
        self.assertNotEqual(destination.name, "*")
        self.assertNotIn(os.pathsep, str(destination))
        self.assertEqual(destination.read_bytes(), source.read_bytes())
        self.assertEqual(entries[0]["sha256"], hashlib.sha256(source.read_bytes()).hexdigest())

    def test_runtime_version_must_match_consumer_contract_before_copy(self) -> None:
        bundle = self.root / "bundle-invalid-runtime"
        result = subprocess.run(
            self.command(
                bundle=bundle,
                output=self.root / "invalid-runtime.json",
                runtime_version="openjdk 17.0.19",
            ),
            capture_output=True,
            text=True,
        )

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("runtime version must match the Product Host manifest contract", result.stderr)
        self.assertFalse(bundle.exists())


if __name__ == "__main__":
    unittest.main()
