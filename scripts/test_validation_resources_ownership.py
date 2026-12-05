"""Public resource samples release real directory handles after metadata failures."""
import errno
import os
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import validation_resources as resources


class ResourceSampleOwnershipTest(unittest.TestCase):
    def test_root_metadata_failure_releases_the_acquired_directory(self):
        self._sample_with_metadata_failure(1, 1)

    def test_child_metadata_failure_releases_child_and_parent_directories(self):
        self._sample_with_metadata_failure(2, 2)

    def test_complete_nested_sample_releases_directories_and_retains_counts(self):
        self._sample_with_metadata_failure(None, 2)

    def _sample_with_metadata_failure(self, fail_at, expected_open_count):
        real_open, real_fstat, real_close = os.open, os.fstat, os.close
        opened = []
        stat_calls = 0

        def open_directory(*args, **kwargs):
            descriptor = real_open(*args, **kwargs)
            opened.append(descriptor)
            return descriptor

        def inspect_directory(descriptor):
            nonlocal stat_calls
            stat_calls += 1
            if stat_calls == fail_at:
                raise OSError(errno.EIO, "injected directory metadata failure")
            return real_fstat(descriptor)

        def still_open():
            retained = []
            for descriptor in opened:
                try:
                    real_fstat(descriptor)
                except OSError as problem:
                    if problem.errno != errno.EBADF:
                        raise
                else:
                    retained.append(descriptor)
            return retained

        with tempfile.TemporaryDirectory(prefix="longo-resource-owner-") as temporary:
            owned = Path(temporary)
            (owned / "nested").mkdir()
            (owned / "nested" / "data").write_bytes(b"four")
            try:
                with patch.object(resources.os, "open", side_effect=open_directory), \
                        patch.object(resources.os, "fstat", side_effect=inspect_directory), \
                        patch.object(resources.sys, "platform", "linux"), \
                        patch.object(resources.shutil, "disk_usage",
                                     return_value=SimpleNamespace(total=1024, free=512)), \
                        patch.object(resources, "_command",
                                     side_effect=AssertionError("no child process expected")):
                    actual = resources.sample(owned, [], "before")
                directory = actual["consumerDirectory"]
                self.assertEqual(expected_open_count, len(opened))
                self.assertEqual("NO_OWNED_PROCESSES", actual["processes"]["status"])
                self.assertEqual("UNSUPPORTED", actual["systemSwap"]["status"])
                if fail_at is None:
                    self.assertEqual("OK", directory["status"])
                    self.assertTrue(directory["complete"])
                    self.assertEqual(1, directory["uniqueRegularFiles"])
                    self.assertEqual(4, directory["logicalUniqueFileBytes"])
                else:
                    self.assertEqual("UNAVAILABLE", directory["status"])
                    self.assertFalse(directory["complete"])
                    self.assertEqual("OSError", directory["errorType"])
                    self.assertNotIn("injected directory metadata failure", str(actual))
                self.assertEqual([], still_open(),
                                 "sampling must release every acquired directory before returning")
            finally:
                # Compensate only after the ownership oracle observed the actual result.
                for descriptor in still_open():
                    real_close(descriptor)


if __name__ == "__main__":
    unittest.main()
