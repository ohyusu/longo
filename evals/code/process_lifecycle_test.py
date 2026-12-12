from __future__ import annotations

import os
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

import harnessbench
import polybench_evaluator
from process_lifecycle import ProcessLifecycleError, require_process_groups
import process_lifecycle

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import evaluation_baseline


CHILD = """
import os, pathlib, signal, sys, time
root = pathlib.Path(sys.argv[1])
signal.signal(signal.SIGTERM, signal.SIG_IGN)
(root / 'child.pid').write_text(str(os.getpid()))
while not (root / 'release').exists():
    time.sleep(0.01)
(root / 'late-mutation').write_text('ran after its owner returned')
"""
PARENT = """
import pathlib, subprocess, sys, time
root = pathlib.Path(sys.argv[1])
mode = sys.argv[3]
streams = {} if mode == 'inherited-output' else {
    'stdout': subprocess.DEVNULL, 'stderr': subprocess.DEVNULL,
}
subprocess.Popen([sys.executable, '-c', sys.argv[2], str(root)],
                 stdin=subprocess.DEVNULL, **streams)
while not (root / 'child.pid').exists():
    time.sleep(0.01)
(root / 'ready').write_text('ready')
if mode in {'timeout', 'interrupted'}:
    time.sleep(30)
"""


@unittest.skipUnless(os.name == "posix", "requires a real POSIX process group")
class ProcessLifecycleTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temporary = tempfile.TemporaryDirectory(prefix="eval-process-test-")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)

    def invoke(self, runner: str, mode: str) -> dict:
        root = self.root / runner
        root.mkdir()
        self.addCleanup(self.stop_child, root)
        argv = [sys.executable, "-c", PARENT, str(root), CHILD, mode]
        # The leader-exit cases need both interpreters to start and the parent
        # to exit normally. A deadline during startup tests a different path.
        timeout = 1 if mode == "timeout" else 10
        if runner == "baseline":
            return evaluation_baseline.run_check(
                {"id": "lifecycle", "lanes": ["chaos"], "argv": argv, "timeoutSeconds": timeout},
                sys.executable,
            )
        if runner == "harness":
            return harnessbench.run_process(argv, root, dict(os.environ), timeout, 4096, root, "adapter")
        return polybench_evaluator.run_process(argv, dict(os.environ), timeout, 4096)

    @staticmethod
    def stop_child(root: Path) -> None:
        path = root / "child.pid"
        if path.exists():
            try:
                os.kill(int(path.read_text()), signal.SIGKILL)
            except ProcessLookupError:
                pass

    def assert_child_stopped(self, runner: str) -> None:
        root = self.root / runner
        pid = int((root / "child.pid").read_text())
        with self.assertRaises(ProcessLookupError):
            os.kill(pid, 0)
        (root / "release").write_text("release")
        self.assertFalse((root / "late-mutation").exists())

    def test_leader_exit_cannot_hide_a_live_child_with_closed_output(self) -> None:
        for runner, failure in (
            ("harness", harnessbench.BenchError),
            ("control", polybench_evaluator.EvaluationError),
            ("baseline", evaluation_baseline.BaselineError),
        ):
            with self.subTest(runner=runner):
                with self.assertRaisesRegex(failure, "outlived"):
                    self.invoke(runner, "normal-exit")
                self.assert_child_stopped(runner)

    def test_leader_exit_cannot_hide_a_child_holding_the_output_pipes(self) -> None:
        for runner, failure in (
            ("harness", harnessbench.BenchError),
            ("control", polybench_evaluator.EvaluationError),
            ("baseline", evaluation_baseline.BaselineError),
        ):
            with self.subTest(runner=runner):
                with self.assertRaisesRegex(failure, "outlived"):
                    self.invoke(runner, "inherited-output")
                self.assert_child_stopped(runner)

    def test_timeout_stops_a_child_that_ignores_term_after_its_leader_exits(self) -> None:
        for runner in ("harness", "control", "baseline"):
            with self.subTest(runner=runner):
                result = self.invoke(runner, "timeout")
                self.assertTrue(result["timedOut"])
                self.assertNotEqual(0, result["exitCode"])
                self.assert_child_stopped(runner)

    def test_caller_interruption_cleans_up_before_propagating(self) -> None:
        original_wait = subprocess.Popen.wait
        for runner in ("harness", "control", "baseline"):
            with self.subTest(runner=runner):
                interrupted = False

                def wait(process, timeout=None):
                    nonlocal interrupted
                    if not interrupted:
                        deadline = time.monotonic() + 3
                        while not (self.root / runner / "ready").exists():
                            if time.monotonic() >= deadline:
                                self.fail("child did not become ready")
                            time.sleep(0.01)
                        interrupted = True
                        raise KeyboardInterrupt()
                    return original_wait(process, timeout=timeout)

                with patch.object(subprocess.Popen, "wait", wait):
                    with self.assertRaises(KeyboardInterrupt):
                        self.invoke(runner, "interrupted")
                self.assert_child_stopped(runner)

    def test_success_and_nonzero_exit_preserve_the_observed_exit_and_complete_capture(self) -> None:
        for code in (0, 7):
            with self.subTest(exit_code=code):
                argv = [sys.executable, "-c", f"print('complete output'); raise SystemExit({code})"]
                result = harnessbench.run_process(
                    argv, self.root, dict(os.environ), 3, 4096, self.root, f"exit-{code}",
                )
                self.assertEqual(code, result["exitCode"])
                self.assertFalse(result["timedOut"])
                self.assertEqual(b"complete output\n", (self.root / f"exit-{code}.stdout.log").read_bytes())
                control = polybench_evaluator.run_process(argv, dict(os.environ), 3, 4096)
                self.assertEqual(code, control["exitCode"])
                self.assertFalse(control["timedOut"])
                self.assertEqual("complete output\n", control["stdout"])
                baseline = evaluation_baseline.run_check(
                    {"id": "normal", "lanes": ["chaos"], "argv": argv, "timeoutSeconds": 3},
                    sys.executable,
                )
                self.assertEqual(code, baseline["exitCode"])
                self.assertEqual(code == 0, baseline["passed"])
                self.assertEqual(
                    evaluation_baseline.sha256_bytes(b"complete output\n"), baseline["stdoutSha256"],
                )

    def test_unsupported_process_ownership_fails_before_dispatch(self) -> None:
        with patch("process_lifecycle.os.name", "nt"), patch("subprocess.Popen") as launch:
            with self.assertRaises(ProcessLifecycleError):
                require_process_groups()
            with self.assertRaises(harnessbench.BenchError):
                harnessbench.run_process([sys.executable], self.root, {}, 1, 4096, self.root, "unused")
            with self.assertRaises(polybench_evaluator.EvaluationError):
                polybench_evaluator.run_process([sys.executable], {}, 1, 4096)
            with self.assertRaises(evaluation_baseline.BaselineError):
                evaluation_baseline.run_check(
                    {"id": "unsupported", "lanes": ["chaos"], "argv": [sys.executable], "timeoutSeconds": 1},
                    sys.executable,
                )
            launch.assert_not_called()

    def test_transient_permission_denial_is_not_mistaken_for_group_absence(self) -> None:
        original = os.killpg
        denied = False

        def probe(pid, requested_signal):
            nonlocal denied
            if requested_signal == 0 and not denied:
                denied = True
                raise PermissionError("injected transient group probe denial")
            return original(pid, requested_signal)

        with patch("process_lifecycle.os.killpg", side_effect=probe):
            result = harnessbench.run_process(
                [sys.executable, "-c", "import signal; signal.pause()"],
                self.root, dict(os.environ), 1, 4096, self.root, "probe-denial",
            )
        self.assertTrue(denied)
        self.assertTrue(result["timedOut"])
        self.assertEqual(-signal.SIGTERM, result["exitCode"])

    def test_evaluator_revision_binds_the_lifecycle_helper_bytes(self) -> None:
        helper = self.root / "process_lifecycle.py"
        helper.write_bytes(Path(process_lifecycle.__file__).read_bytes())
        with patch.object(process_lifecycle, "__file__", str(helper)):
            original = polybench_evaluator.evaluator_revision()
            helper.write_bytes(helper.read_bytes() + b"\n# changed lifecycle implementation\n")
            self.assertNotEqual(original, polybench_evaluator.evaluator_revision())


if __name__ == "__main__":
    unittest.main()
