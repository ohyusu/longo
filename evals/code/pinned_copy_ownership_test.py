#!/usr/bin/env python3
"""Public bundle creation must release owned descriptors on partial acquisition."""

from __future__ import annotations

import errno
import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import pinned_product_host_manifest as manifest


class PinnedCopyOwnershipTest(unittest.TestCase):
    def test_destination_open_failure_closes_the_already_open_source(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            source = root / "source.fixture"
            source.write_bytes(b"private deterministic fixture\n")
            bundle = root / "bundle"
            real_open = os.open
            real_close = os.close
            opened: list[int] = []
            closed: list[int] = []
            owned: set[int] = set()
            failure = OSError(errno.ENOSPC, "fixture destination cannot be opened")

            def open_fixture(path, flags, mode=0o777, *, dir_fd=None):
                if Path(path).name.endswith(".copying"):
                    raise failure
                fd = real_open(path, flags, mode, dir_fd=dir_fd)
                if Path(path) == source:
                    opened.append(fd)
                    owned.add(fd)
                return fd

            def close_fixture(fd):
                if fd in owned:
                    owned.remove(fd)
                    closed.append(fd)
                return real_close(fd)

            try:
                with mock.patch.object(manifest.os, "open", side_effect=open_fixture), \
                        mock.patch.object(manifest.os, "close", side_effect=close_fixture):
                    with self.assertRaises(OSError) as raised:
                        manifest.bundled_classpath([source], bundle)
                self.assertIs(raised.exception, failure)
                self.assertEqual(len(opened), 1)
                self.assertEqual(closed, opened, "source ownership must end before public failure")
                with self.assertRaises(OSError) as unavailable:
                    os.fstat(opened[0])
                self.assertEqual(unavailable.exception.errno, errno.EBADF)
                self.assertFalse(bundle.exists())
                self.assertEqual(list(root.iterdir()), [source])
            finally:
                for fd in opened:
                    if fd in owned:
                        real_close(fd)

    def test_direct_copy_rejects_unrepresentable_destination_before_open(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            ordinary = root / "source.jar"
            ambiguous = root / f"source{os.pathsep}other.jar"
            ordinary.write_bytes(b"ordinary fixture\n")
            ambiguous.write_bytes(b"ambiguous fixture\n")
            staging = root / "staging"
            staging.mkdir()
            before = set(root.iterdir())
            for source, bundle in (
                (ordinary, root / f"bundle{os.pathsep}other"),
                (ambiguous, root / "bundle"),
            ):
                with self.subTest(source=source.name, bundle=bundle.name):
                    with mock.patch.object(manifest.os, "open") as open_file:
                        with self.assertRaisesRegex(ValueError, "cannot be represented literally by Java -cp"):
                            manifest.copy_pinned(source, staging, bundle, 0)
                    open_file.assert_not_called()
                    self.assertEqual(list(staging.iterdir()), [])
                    self.assertFalse(bundle.exists())
                    self.assertEqual(set(root.iterdir()), before)

    def test_success_keeps_exact_bytes_in_the_owned_bundle(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            source = root / "source.fixture"
            source.write_bytes(b"exact\x00fixture\n")
            bundle = root / "bundle"
            try:
                entries = manifest.bundled_classpath([source], bundle)
                self.assertEqual(len(entries), 1)
                self.assertEqual(Path(entries[0]["path"]).read_bytes(), source.read_bytes())
                self.assertEqual(list(root.glob(".bundle.*")), [])
            finally:
                if bundle.exists():
                    bundle.chmod(0o700)


if __name__ == "__main__":
    unittest.main()
