#!/usr/bin/env python3
"""Real POSIX process ownership regressions for the Managed package verifier."""
import os
from pathlib import Path
import signal
import threading
import sys
import tempfile
import unittest
from unittest.mock import patch

from verify_managed_package import ProtocolFixture, ServiceProcess, http


@unittest.skipUnless(os.name == "posix", "ServiceProcess owns a POSIX process group")
class ServiceProcessTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory(prefix="longo-package-lifecycle-")
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)

    def launch(self, child=False, exit_after=None, ignore_term=False):
        code = "import subprocess,signal,sys,time\n"
        if ignore_term:
            code += "signal.signal(signal.SIGTERM, signal.SIG_IGN)\n"
        if child:
            code += "subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(60)'])\n"
        code += "print('READY http://127.0.0.1:54321', flush=True)\n"
        code += "time.sleep(" + str(60 if exit_after is None else exit_after) + ")\n"
        service = ServiceProcess(self.root / "service.log")
        self.addCleanup(self.release, service)
        service.start([sys.executable, "-c", code], self.root, dict(os.environ))
        return service

    @staticmethod
    def release(service):
        if service.process is None:
            service.stop(False)
            return
        try:
            os.killpg(service.process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        service.process.wait(10)
        if service.reader is not None:
            service.reader.join(10)
        if service.reader is None or not service.reader.is_alive():
            service.process.stdout.close()
            service.log.close()

    def assert_settled(self, service):
        self.assertIsNotNone(service.process.poll())
        self.assertFalse(service.group_exists())
        self.assertFalse(service.reader.is_alive())
        self.assertTrue(service.log.closed)

    def test_leader_only_stops_cleanly(self):
        service = self.launch()
        service.stop()
        self.assert_settled(service)

    def test_descendant_retaining_stdout_is_stopped_before_log_close(self):
        service = self.launch(child=True)
        service.stop()
        self.assert_settled(service)

    def test_exited_leader_does_not_hide_the_remaining_owned_child(self):
        service = self.launch(child=True, exit_after=0.5)
        service.process.wait(5)
        self.assertTrue(service.reader.is_alive())
        with self.assertRaisesRegex(RuntimeError, "SERVICE_SHUTDOWN_UNCONFIRMED"):
            service.stop()
        self.assert_settled(service)

    def test_forced_kill_settles_resources_but_does_not_claim_graceful_shutdown(self):
        service = self.launch(ignore_term=True)
        with patch.object(ServiceProcess, "GRACE_SECONDS", 0.1):
            with self.assertRaisesRegex(RuntimeError, "SERVICE_SHUTDOWN_UNCONFIRMED"):
                service.stop()
        self.assert_settled(service)

    def test_permission_error_keeps_cleanup_unconfirmed_and_writer_log_open(self):
        service = self.launch()
        real_killpg = os.killpg

        def denied_group(pgid, value):
            if pgid == service.process.pid:
                raise PermissionError("controlled group permission failure")
            return real_killpg(pgid, value)

        with patch("verify_managed_package.os.killpg", side_effect=denied_group), \
                patch.object(ServiceProcess, "GRACE_SECONDS", 0.1), \
                patch.object(ServiceProcess, "KILL_SECONDS", 0.1):
            with self.assertRaisesRegex(RuntimeError, "SERVICE_SHUTDOWN_UNCONFIRMED"):
                service.stop()
            self.assertTrue(service.group_exists())
            self.assertTrue(service.reader.is_alive())
            self.assertFalse(service.log.closed)
        service.stop()
        self.assert_settled(service)

    def test_failed_start_keeps_the_owner_available_for_unconfirmed_cleanup(self):
        service = ServiceProcess(self.root / "failed-start.log")
        self.addCleanup(self.release, service)
        with patch.object(service.ready, "wait", return_value=False):
            with self.assertRaisesRegex(RuntimeError, "SERVICE_NOT_READY"):
                service.start([sys.executable, "-c", "import time; time.sleep(60)"],
                              self.root, dict(os.environ))
        self.assertIsNotNone(service.process)
        with patch("verify_managed_package.os.killpg", side_effect=PermissionError("controlled")), \
                patch.object(ServiceProcess, "GRACE_SECONDS", 0.1), \
                patch.object(ServiceProcess, "KILL_SECONDS", 0.1):
            cleanup_confirmed = True
            try:
                service.stop()
            except RuntimeError:
                cleanup_confirmed = False
            self.assertFalse(cleanup_confirmed)
            self.assertTrue(service.reader.is_alive())
            self.assertFalse(service.log.closed)
        service.stop()
        self.assert_settled(service)

    def test_fixture_close_waits_for_its_active_handler(self):
        fixture = ProtocolFixture(self.root, "controlled-token")
        self.addCleanup(fixture.close)
        entered, release, closed = threading.Event(), threading.Event(), threading.Event()
        failures = []

        def respond(*_):
            entered.set()
            if not release.wait(5):
                raise RuntimeError("test did not release handler")
            return b"{}"

        def request():
            try:
                http("POST", fixture.uri + "/v1/responses", "controlled-token", body=b"{}")
            except Exception as failure:
                failures.append(type(failure).__name__)

        def close():
            fixture.close()
            closed.set()

        fixture.respond = respond
        client = threading.Thread(target=request)
        closer = threading.Thread(target=close)
        client.start()
        try:
            self.assertTrue(entered.wait(5))
            closer.start()
            self.assertFalse(closed.wait(0.6))
        finally:
            release.set()
            client.join(5)
            if closer.ident is not None:
                closer.join(5)
            else:
                fixture.close()
        self.assertTrue(closed.is_set())
        self.assertFalse(client.is_alive())
        self.assertFalse(closer.is_alive())
        self.assertFalse(fixture.thread.is_alive())
        self.assertEqual([], failures)


if __name__ == "__main__":
    unittest.main()
