from __future__ import annotations

import os
import signal
import subprocess
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from unittest.mock import patch

import harnessbench
import polybench_evaluator


@unittest.skipUnless(os.name == "posix", "requires a real owned POSIX subprocess")
class ReaderStartOwnershipTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temporary = tempfile.TemporaryDirectory(prefix="longo-reader-start-")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)

    def invoke(self, owner: str, argv: list[str]) -> dict:
        environment = {"PATH": "/usr/bin:/bin"}
        if owner == "harness":
            return harnessbench.run_process(
                argv, self.root, environment, 10, 4096, self.root, "reader-start",
            )
        return polybench_evaluator.run_process(argv, environment, 10, 4096)

    def assert_start_failure_is_owned(self, owner: str, failed_reader: int) -> None:
        original_popen = subprocess.Popen
        original_start = threading.Thread.start
        children: list[subprocess.Popen] = []
        readers: list[threading.Thread] = []
        failure = RuntimeError("fixture cannot start output reader")

        def launch(*args, **kwargs):
            child = original_popen(*args, **kwargs)
            children.append(child)
            return child

        def start(reader):
            readers.append(reader)
            if len(readers) == failed_reader:
                raise failure
            return original_start(reader)

        try:
            with patch.object(subprocess, "Popen", launch), patch.object(threading.Thread, "start", start):
                with self.assertRaises(RuntimeError) as caught:
                    self.invoke(owner, [sys.executable, "-c", "import time; time.sleep(60)"])
            self.assertIs(caught.exception, failure)
            self.assertEqual(1, len(children))
            self.assertIsNotNone(children[0].poll(), "owned child is still alive when start failure escapes")
            self.assertFalse(any(reader.is_alive() for reader in readers))
            self.assertTrue(children[0].stdout.closed)
            self.assertTrue(children[0].stderr.closed)
            self.assertFalse((self.root / "reader-start.stdout.log").exists())
        finally:
            # Baseline leaks must not escape this deterministic local fixture.
            for child in children:
                try:
                    os.killpg(child.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                child.wait(timeout=5)
            for reader in readers:
                if reader.ident is not None:
                    reader.join(timeout=5)
            for child in children:
                child.stdout.close()
                child.stderr.close()

    def test_harness_owns_failure_starting_first_reader(self) -> None:
        self.assert_start_failure_is_owned("harness", 1)

    def test_harness_owns_failure_starting_second_reader(self) -> None:
        self.assert_start_failure_is_owned("harness", 2)

    def test_evaluator_owns_failure_starting_first_reader(self) -> None:
        self.assert_start_failure_is_owned("evaluator", 1)

    def test_evaluator_owns_failure_starting_second_reader(self) -> None:
        self.assert_start_failure_is_owned("evaluator", 2)

    def test_harness_normal_output_and_exit_remain_complete(self) -> None:
        result = self.invoke("harness", [sys.executable, "-c", "print('complete'); raise SystemExit(7)"])
        self.assertEqual(7, result["exitCode"])
        self.assertFalse(result["timedOut"])
        self.assertEqual(b"complete\n", (self.root / "reader-start.stdout.log").read_bytes())
        self.assertEqual(9, result["stdout"]["totalBytes"])

    def test_evaluator_normal_output_and_exit_remain_complete(self) -> None:
        result = self.invoke("evaluator", [sys.executable, "-c", "print('complete'); raise SystemExit(7)"])
        self.assertEqual(7, result["exitCode"])
        self.assertFalse(result["timedOut"])
        self.assertEqual("complete\n", result["stdout"])
        self.assertEqual(9, result["stdoutBytes"])


if __name__ == "__main__":
    unittest.main()
