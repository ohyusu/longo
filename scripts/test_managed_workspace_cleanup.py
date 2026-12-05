#!/usr/bin/env python3
"""Controlled cleanup contracts through the real workspace entry and process owner."""
import importlib.util
import io
import json
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import threading
import unittest
from contextlib import ExitStack
from unittest.mock import patch

SCRIPTS = Path(__file__).resolve().parent
if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))
import verify_managed_package as package

SPEC = importlib.util.spec_from_file_location(
    "managed_workspace_cleanup_entry", SCRIPTS / "managed-workspace-consumer-src/run.py")
workspace = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(workspace)


class BusinessFailure(RuntimeError):
    pass


class ControlledChild:
    """Popen boundary only: the production owner still polls, signals and drains."""
    def __init__(self, role, pid):
        self.role, self.pid = role, pid
        self.returncode = None
        self.group_alive = True
        self.stdout = io.BytesIO(b"READY http://127.0.0.1:19425\n")

    def poll(self):
        return self.returncode


class ControlledWorkspace:
    def __init__(self, *, primary=None, model_bad_exit=False, evidence_failure=False,
                 second_survives_kill=False, interrupt_times=(29.0,)):
        self.primary = primary
        self.model_bad_exit = model_bad_exit
        self.evidence_failure = OSError("r025-evidence-write-failed") if evidence_failure else None
        self.second_survives_kill = second_survives_kill
        self.controls = [KeyboardInterrupt("r025-control-" + str(i + 1))
                         for i in range(len(interrupt_times))]
        self.interrupts = list(zip(interrupt_times, self.controls))
        self.now = 0.0
        self.children, self.signals, self.consumer_modes = [], [], []
        self.second_stop_started = None
        self.active_pid = None
        self.original_thread = threading.Thread
        self.original_write_text = Path.write_text
        self.stack = ExitStack()

    def __enter__(self):
        temporary = self.stack.enter_context(tempfile.TemporaryDirectory(prefix="longo-workspace-cleanup-"))
        self.root = Path(temporary)
        private = self.root / "private"
        private.mkdir()
        registry = private / "registry.json"
        registry.write_text(json.dumps({"records": [{
            "compatibilityRef": "r025-fixture", "status": "ACTIVE",
            "scope": "INTEGRATION_TEST_ONLY"}]}))
        (private / "service.integration.json").write_text(json.dumps({
            "retention": {"qualificationRegistry": str(registry)},
            "releases": [{"compatibilityRef": "r025-fixture"}],
            "source": {"applicationId": "r025-source"}}))
        self.client = self.root / "client.ts"
        self.client.write_text("// Controlled subprocess boundary; no JS is executed.\n")
        self.deployment = self.root / "deployment.json"
        self.deployment.write_text(json.dumps({
            "directory": str(self.root), "repository": str(self.root),
            "java": "controlled-java-boundary", "workerHome": str(self.root),
            "classpath": []}))
        self.stack.enter_context(patch.object(package.subprocess, "Popen", self.popen))
        self.stack.enter_context(patch.object(workspace.subprocess, "run", self.run_process))
        self.stack.enter_context(patch.object(package.os, "killpg", self.killpg))
        self.stack.enter_context(patch.object(package.time, "monotonic", lambda: self.now))
        self.stack.enter_context(patch.object(package.time, "sleep", self.sleep))
        self.stack.enter_context(patch.object(package.threading, "Thread", self.reader_thread))
        self.stack.enter_context(patch.object(workspace.os, "umask", return_value=0o022))
        if self.evidence_failure is not None:
            fixture = self

            def write_text(path, *args, **kwargs):
                if path == fixture.root / "run-commands.json":
                    raise fixture.evidence_failure
                return fixture.original_write_text(path, *args, **kwargs)

            self.stack.enter_context(patch.object(Path, "write_text", write_text))
        return self

    def __exit__(self, *args):
        # Fixture release is not a replacement cleanup implementation.
        # These are in-memory children, and every production attempt is asserted below.
        for child in self.children:
            child.stdout.close()
        return self.stack.__exit__(*args)

    def reader_thread(self, *args, **kwargs):
        # Run the actual capture target in an actual thread, then make scheduling
        # deterministic before advancing the fake clock. No capture code is copied.
        thread = self.original_thread(*args, **kwargs)
        original_start = thread.start

        def start():
            original_start()
            thread.join(timeout=1)
            if thread.is_alive():
                raise AssertionError("controlled READY stream did not finish")

        thread.start = start
        return thread

    def popen(self, argv, **kwargs):
        if not kwargs.get("start_new_session"):
            raise AssertionError("owned subprocess must have its own session")
        if kwargs.get("stdout") != subprocess.PIPE or kwargs.get("stderr") != subprocess.STDOUT:
            raise AssertionError("unexpected owned subprocess I/O boundary")
        roles = ("model", "service-first", "service-second")
        if len(self.children) >= len(roles):
            raise AssertionError("unexpected additional subprocess")
        child = ControlledChild(roles[len(self.children)], 194250 + len(self.children))
        self.children.append(child)
        return child

    def run_process(self, argv, **kwargs):
        if "io.github.ohyusu.longo.service.ManagedServiceMain" in argv:
            location = ("ManagedWorkspaceServiceBootstrap" if
                        Path(argv[-1]).name == "negative-invalid-source.json" else
                        "FileRuntimeQualificationReader")
            return subprocess.CompletedProcess(argv, 1, "", location)
        if len(argv) > 1 and Path(argv[1]).name == "consume.ts":
            mode = argv[-1]
            if mode not in ("first", "restore"):
                raise AssertionError("unexpected consumer mode")
            self.consumer_modes.append(mode)
            if mode == "restore" and self.primary is not None:
                raise self.primary
            return subprocess.CompletedProcess(argv, 0, "", "")
        raise AssertionError("uncontrolled external command: " + repr(argv))

    def killpg(self, pid, signum):
        child = next((item for item in self.children if item.pid == pid), None)
        if child is None or not child.group_alive:
            raise ProcessLookupError(pid)
        if signum == 0:
            return
        if signum not in (signal.SIGTERM, signal.SIGKILL):
            raise AssertionError("unexpected signal")
        self.active_pid = pid
        self.signals.append((child.role, signum, self.now))
        if child.role == "service-second":
            if self.second_stop_started is None:
                self.second_stop_started = self.now
            if signum == signal.SIGTERM or self.second_survives_kill:
                return
        child.group_alive = False
        child.returncode = (17 if child.role == "model" and self.model_bad_exit
                            else -signum)

    def sleep(self, seconds):
        if seconds < 0 or self.now + seconds > 80:
            raise AssertionError("cleanup exceeded the bounded fake-clock harness")
        child = next((item for item in self.children if item.pid == self.active_pid), None)
        if child is not None and child.role == "service-second" and self.interrupts:
            offset, failure = self.interrupts[0]
            when = self.second_stop_started + offset
            if self.now <= when <= self.now + seconds + 1e-9:
                self.interrupts.pop(0)
                self.now = when
                raise failure
        self.now += seconds

    def invoke(self):
        try:
            workspace.main([str(self.deployment), "--scope", "INTEGRATION_TEST_ONLY",
                            "--client-entry", str(self.client), "--bun", "controlled-bun-boundary"])
        except BaseException as failure:
            return failure
        return None

    def observable_failures(self, failure):
        values = []
        evidence = self.root / "cleanup-failures.json"
        if evidence.exists():
            values.append(json.dumps(json.loads(evidence.read_text())))
        seen = set()
        while failure is not None and id(failure) not in seen:
            seen.add(id(failure))
            values.extend((str(failure), repr(getattr(failure, "__notes__", []))))
            failure = failure.__context__
        return "\n".join(values)


class ManagedWorkspaceCleanupTest(unittest.TestCase):
    def test_installed_browser_accepts_longo_and_rejects_retired_launcher(self):
        for name in ("longo", "cfa"):
            with self.subTest(launcher=name), ControlledWorkspace(interrupt_times=()) as fixture:
                installed = fixture.root / "installed"
                (installed / "bin").mkdir(parents=True)
                (installed / "lib").mkdir()
                jar = installed / "lib/runtime.jar"
                jar.write_bytes(b"controlled package identity; no Java is executed")
                launcher = installed / "bin" / name
                launcher.write_text("#!/bin/sh\nexit 99\n")
                launcher.chmod(0o700)
                (installed / "distribution.json").write_text(
                    json.dumps({"runtime": [{"path": "lib/runtime.jar"}]}))
                deployment = json.loads(fixture.deployment.read_text())
                deployment["classpath"] = [str(jar)]
                fixture.deployment.write_text(json.dumps(deployment))
                playwright = fixture.root / "playwright.mjs"
                playwright.write_text("// Controlled boundary; no browser is executed.\n")
                boundary = RuntimeError("controlled-installed-package-verify")
                arguments = [str(fixture.deployment), "--scope", "INTEGRATION_TEST_ONLY",
                             "--client-entry", str(fixture.client), "--browser",
                             "--app-server-launcher", str(launcher),
                             "--playwright-module", str(playwright)]
                with patch.object(workspace.subprocess, "run", side_effect=boundary) as verify:
                    if name == "longo":
                        with self.assertRaises(RuntimeError) as observed:
                            workspace.main(arguments)
                        self.assertIs(boundary, observed.exception,
                                      "current installed launcher must reach package verification")
                        verify.assert_called_once()
                        self.assertEqual([str(launcher.resolve()), "verify"], verify.call_args.args[0])
                    else:
                        with self.assertRaisesRegex(RuntimeError, "Browser requires installed package bin/longo"):
                            workspace.main(arguments)
                        verify.assert_not_called()
                self.assertEqual([], fixture.children, "identity checks must precede process launch")

    def assert_later_owner_attempted(self, fixture):
        self.assertEqual(["first", "restore"], fixture.consumer_modes)
        self.assertEqual(["model", "service-first", "service-second"],
                         [child.role for child in fixture.children])
        term_roles = [role for role, signum, _ in fixture.signals if signum == signal.SIGTERM]
        self.assertIn("model", term_roles, "later registered model owner was not attempted")
        self.assertIn("service-second", term_roles)
        self.assertFalse((fixture.root / "run-result.json").exists(),
                         "control or cleanup failure must not publish success")

    def test_control_exception_finishes_registered_cleanup_and_is_rethrown(self):
        with ControlledWorkspace() as fixture:
            failure = fixture.invoke()
            self.assert_later_owner_attempted(fixture)
            self.assertIs(fixture.controls[0], failure)
            self.assertTrue(all(not child.group_alive for child in fixture.children),
                            "owned groups must settle before delayed control propagation")

    def test_primary_identity_and_all_cleanup_failures_survive_evidence_write_failure(self):
        for broken_evidence in (False, True):
            with self.subTest(evidence_write_failure=broken_evidence):
                primary = BusinessFailure("r025-original-business-failure")
                with ControlledWorkspace(primary=primary, model_bad_exit=True,
                                         evidence_failure=broken_evidence) as fixture:
                    failure = fixture.invoke()
                    self.assert_later_owner_attempted(fixture)
                    self.assertIs(primary, failure, "cleanup must preserve the original business exception")
                    observed = fixture.observable_failures(failure)
                    self.assertIn("r025-control-1", observed)
                    self.assertIn("SERVICE_SHUTDOWN_UNCONFIRMED", observed)
                    if broken_evidence:
                        self.assertIn("r025-evidence-write-failed", observed)

    def test_interrupts_do_not_restart_grace_or_kill_deadlines(self):
        with ControlledWorkspace(second_survives_kill=True,
                                 interrupt_times=(29.0, 39.0)) as fixture:
            failure = fixture.invoke()
            self.assert_later_owner_attempted(fixture)
            self.assertIs(fixture.controls[0], failure)
            kills = [when for role, signum, when in fixture.signals
                     if role == "service-second" and signum == signal.SIGKILL]
            self.assertTrue(kills, "an interrupted grace wait still needs bounded escalation")
            self.assertLessEqual(kills[0] - fixture.second_stop_started,
                                 package.ServiceProcess.GRACE_SECONDS + 1e-7)
            self.assertLessEqual(fixture.now - fixture.second_stop_started,
                                 package.ServiceProcess.GRACE_SECONDS +
                                 package.ServiceProcess.KILL_SECONDS + 1e-7)
            self.assertFalse(fixture.interrupts, "both control injections must actually run")
            observed = fixture.observable_failures(failure)
            self.assertIn("r025-control-2", observed)
            self.assertIn("SERVICE_SHUTDOWN_UNCONFIRMED", observed)


if __name__ == "__main__":
    unittest.main()
