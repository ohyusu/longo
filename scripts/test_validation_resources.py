"""No database, JVM or application process is launched by these tests."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import validation_resources as resources


class ResourceSamplesTest(unittest.TestCase):
    def test_metadata_counts_hardlinks_once_without_opening_file_contents(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root)
            (path / "data").write_bytes(b"private-contents")
            os.link(path / "data", path / "alias")
            (path / "nested").mkdir()
            with patch.object(Path, "read_bytes", side_effect=AssertionError("must not read bytes")), \
                    patch("builtins.open", side_effect=AssertionError("must not open contents")):
                actual = resources._directory(path)
            self.assertEqual("OK", actual["status"])
            self.assertTrue(actual["complete"])
            self.assertEqual(1, actual["uniqueRegularFiles"])
            self.assertEqual(len(b"private-contents"), actual["logicalUniqueFileBytes"])

    def test_symlink_root_is_rejected_and_child_link_is_not_followed(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root)
            outside = path / "outside"
            outside.mkdir()
            (outside / "secret").write_bytes(b"must-not-be-counted")
            owned = path / "owned"
            owned.mkdir()
            (owned / "link").symlink_to(outside, target_is_directory=True)
            actual = resources._directory(owned)
            self.assertEqual("PARTIAL", actual["status"])
            self.assertEqual(0, actual["uniqueRegularFiles"])
            self.assertEqual(1, actual["symlinksSkipped"])
            self.assertEqual("REJECTED_SYMLINK_ROOT", resources._directory(owned / "link")["status"])

    def test_entry_limit_is_partial_not_an_exact_directory_total(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root)
            (path / "a").touch()
            (path / "b").touch()
            with patch.object(resources, "MAX_ENTRIES", 1):
                actual = resources._directory(path)
            self.assertFalse(actual["complete"])
            self.assertEqual("ENTRY_LIMIT", actual["reason"])
            self.assertEqual(1, actual["entriesVisited"])

    def test_time_limit_is_partial_not_an_exact_directory_total(self):
        with tempfile.TemporaryDirectory() as root, \
                patch.object(resources.time, "monotonic", side_effect=[0, 1]):
            actual = resources._directory(Path(root))
        self.assertFalse(actual["complete"])
        self.assertEqual("TIME_LIMIT", actual["reason"])

    def test_no_owned_processes_does_not_report_a_zero_rss_measurement(self):
        with patch.object(resources, "_command", side_effect=AssertionError("no command expected")):
            actual = resources._processes([])
        self.assertEqual("NO_OWNED_PROCESSES", actual["status"])
        self.assertNotIn("rssBytes", actual)

    def test_disappeared_process_and_failed_ps_are_not_zero_memory(self):
        with patch.object(resources, "_command", return_value=(1, "")):
            gone = resources._processes([123])
        self.assertEqual("PARTIAL", gone["status"])
        self.assertEqual([123], gone["missingPids"])
        self.assertEqual([], gone["entries"])
        with patch.object(resources, "_command", side_effect=subprocess.TimeoutExpired("ps", 0.5)):
            failed = resources._processes([123])
        self.assertEqual("UNAVAILABLE", failed["status"])
        self.assertNotIn("entries", failed)

    def test_ps_only_reads_exact_owned_pids_and_numeric_memory_fields(self):
        def execute(argv, **kwargs):
            self.assertEqual(["/bin/ps", "-p", "11,12", "-o", "pid=,ppid=,rss="], argv)
            self.assertEqual({"PATH": "/usr/bin:/bin:/usr/sbin:/sbin", "LC_ALL": "C"}, kwargs["env"])
            self.assertEqual(resources.COMMAND_SECONDS, kwargs["timeout"])
            self.assertEqual(subprocess.DEVNULL, kwargs["stdin"])
            return subprocess.CompletedProcess(argv, 0, b"11 1 1024\n12 11 2048\n")
        with patch.object(resources.subprocess, "run", side_effect=execute), \
                patch.dict(os.environ, {"RESOURCE_TEST_SECRET": "must-not-inherit"}):
            actual = resources._processes([12, 11])
        self.assertEqual("OK", actual["status"])
        self.assertEqual(1048576, actual["entries"][0]["rssBytes"])
        self.assertNotIn("must-not-inherit", str(actual))

    def test_unexpected_pid_and_overlarge_pid_sets_are_rejected(self):
        with patch.object(resources, "_command", return_value=(0, "99 1 12\n")):
            self.assertEqual("UNAVAILABLE", resources._processes([12])["status"])
        with patch.object(resources, "_command", side_effect=AssertionError("no command expected")):
            self.assertEqual("INVALID_PID_SET", resources._processes(range(1, 66))["status"])
            self.assertEqual("INVALID_PID_SET", resources._processes([True])["status"])

    def test_swap_is_explicitly_unsupported_or_system_wide(self):
        with patch.object(resources.sys, "platform", "linux"), \
                patch.object(resources, "_command", side_effect=AssertionError("no command expected")):
            self.assertEqual("UNSUPPORTED", resources._swap()["status"])
        with patch.object(resources.sys, "platform", "darwin"), \
                patch.object(resources, "_command", return_value=(0, "total = 2048.00M used = 1024.00M free = 1024.00M (encrypted)\n")):
            actual = resources._swap()
        self.assertEqual(1073741824, actual["usedBytes"])
        self.assertIn("SYSTEM_WIDE", actual["scope"])

    def test_sample_preserves_independent_missing_measurements(self):
        with tempfile.TemporaryDirectory() as root, \
                patch.object(resources.sys, "platform", "linux"), \
                patch.object(resources.shutil, "disk_usage", side_effect=PermissionError("private-value")):
            actual = resources.sample(Path(root) / "not-created", [], "before")
        self.assertEqual("UNAVAILABLE", actual["disk"]["status"])
        self.assertEqual("ABSENT", actual["consumerDirectory"]["status"])
        self.assertEqual("NO_OWNED_PROCESSES", actual["processes"]["status"])
        self.assertEqual("UNSUPPORTED", actual["systemSwap"]["status"])
        self.assertNotIn("private-value", str(actual))


if __name__ == "__main__":
    unittest.main()
