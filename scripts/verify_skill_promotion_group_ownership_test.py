"""Public invoke ownership checks using only finite-lived local Python fixtures."""
from __future__ import annotations

import json
import os
from pathlib import Path
import signal
import sys
import tempfile
import textwrap
import time
import unittest

import verify_skill_promotion as promotion


CHILD = textwrap.dedent("""
    import json
    import os
    from pathlib import Path
    import sys
    import time

    directory = Path(sys.argv[1])
    (directory / "child.ready").write_text(json.dumps({
        "pid": os.getpid(), "pgid": os.getpgrp()
    }))
    deadline = time.monotonic() + 20
    while time.monotonic() < deadline:
        time.sleep(0.01)
""")

LEADER = textwrap.dedent("""
    import json
    import os
    from pathlib import Path
    import subprocess
    import sys
    import time

    directory = Path(sys.argv[1])
    (directory / "leader.json").write_text(json.dumps({
        "pid": os.getpid(), "pgid": os.getpgrp()
    }))
    child = subprocess.Popen(
        [sys.executable, "-B", str(directory / "child.py"), str(directory)],
        stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL, close_fds=True,
    )
    deadline = time.monotonic() + 5
    while not (directory / "child.ready").is_file():
        if child.poll() is not None or time.monotonic() >= deadline:
            raise RuntimeError("fixture child did not reach the readiness latch")
        time.sleep(0.005)
    print("leader-complete", flush=True)
    raise SystemExit(int(sys.argv[2]))
""")


def group_alive(group):
    try:
        os.killpg(group, 0)
        return True
    except ProcessLookupError:
        return False


def compensate_fixture(directory):
    """Runs only after the ownership oracle; never repairs the observed result."""
    marker = directory / "leader.json"
    if not marker.is_file():
        return
    group = json.loads(marker.read_text())["pgid"]
    try:
        os.killpg(group, signal.SIGKILL)
    except ProcessLookupError:
        return
    deadline = time.monotonic() + 3
    while group_alive(group) and time.monotonic() < deadline:
        time.sleep(0.01)
    if group_alive(group):
        raise RuntimeError("owned test process group did not exit during compensation")


@unittest.skipUnless(os.name == "posix", "requires POSIX process groups")
class InvokeGroupOwnershipTest(unittest.TestCase):
    def _surviving_descendant(self, leader_exit):
        with tempfile.TemporaryDirectory(prefix="longo-skill-invoke-group-") as temporary:
            directory = Path(temporary)
            (directory / "child.py").write_text(CHILD)
            (directory / "leader.py").write_text(LEADER)
            environment = {"PATH": os.defpath, "PYTHONDONTWRITEBYTECODE": "1"}
            failure = None
            try:
                try:
                    promotion.invoke(
                        [sys.executable, "-B", str(directory / "leader.py"),
                         str(directory), str(leader_exit)],
                        directory, environment, directory, "owned", timeout=6,
                    )
                except RuntimeError as problem:
                    failure = problem

                leader = json.loads((directory / "leader.json").read_text())
                child = json.loads((directory / "child.ready").read_text())
                outcome = json.loads((directory / "owned.exit.json").read_text())
                self.assertEqual(leader["pid"], leader["pgid"])
                self.assertEqual(child["pgid"], leader["pgid"])
                self.assertEqual(outcome["pid"], leader["pid"])
                self.assertEqual(outcome["exitCode"], leader_exit)
                self.assertFalse(outcome["timedOut"])
                self.assertEqual((directory / "owned.log").read_bytes(), b"leader-complete\n")

                alive_at_delivery = group_alive(leader["pgid"])
                print(json.dumps({
                    "oracle": "owned-group-settled-before-invoke-delivery",
                    "leaderExit": leader_exit,
                    "childReady": True,
                    "groupAliveAtDelivery": alive_at_delivery,
                    "failure": str(failure) if failure is not None else None,
                }), flush=True)
                self.assertFalse(
                    alive_at_delivery,
                    "invoke delivered while its redirected-stdio descendant was still alive",
                )
                self.assertIsInstance(failure, RuntimeError)
                self.assertEqual(str(failure), "COMMAND_FAILED:owned")
            finally:
                compensate_fixture(directory)

    def test_zero_exit_leader_cleans_owned_descendant_before_failure(self):
        self._surviving_descendant(0)

    def test_nonzero_exit_leader_cleans_owned_descendant_before_failure(self):
        self._surviving_descendant(7)

    def test_normal_zero_exit_returns_original_bytes_with_group_exited(self):
        with tempfile.TemporaryDirectory(prefix="longo-skill-invoke-control-") as temporary:
            directory = Path(temporary)
            raw = promotion.invoke(
                [sys.executable, "-B", "-c", "print('normal-control')"],
                directory, {"PATH": os.defpath, "PYTHONDONTWRITEBYTECODE": "1"},
                directory, "normal", timeout=6,
            )
            outcome = json.loads((directory / "normal.exit.json").read_text())
            self.assertEqual(raw, b"normal-control\n")
            self.assertEqual(outcome["exitCode"], 0)
            self.assertFalse(outcome["timedOut"])
            self.assertTrue(outcome["ownedGroupExited"])
            self.assertFalse(group_alive(outcome["pid"]))


if __name__ == "__main__":
    unittest.main()
