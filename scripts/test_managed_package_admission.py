"""Offline admission checks for the public Managed READ package entry point."""
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest import mock


_SPEC = importlib.util.spec_from_file_location(
    "managed_package_admission_subject", Path(__file__).with_name("verify_managed_package.py"))
subject = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(subject)


class InstallationBoundaryReached(RuntimeError):
    pass


class ManagedPackageAdmissionTest(unittest.TestCase):
    def run_until_install_or_rejection(self, target, stop_at_install):
        with tempfile.TemporaryDirectory(prefix="longo-managed-admission-") as temporary:
            root = Path(temporary)
            runtime = root / "runtime"
            (runtime / "lib").mkdir(parents=True)
            (runtime / "bin").mkdir()
            (runtime / "bin/longo").write_text("fixture launcher: never executed\n")
            (runtime / "classpath.list").write_text("fixture.jar\n")
            output = root / "output"
            commands = []
            fixture = mock.Mock(uri="http://127.0.0.1:1", requests=[], errors=[])
            environment = {
                "PATH": os.defpath,
                "LONGO_PACKAGE_TEST_URL": target,
                "LONGO_PACKAGE_TEST_USER": "fixture-user",
                "LONGO_PACKAGE_TEST_PASSWORD": "fixture-password-not-logged",
            }

            def controlled_command(command, _cwd, _environment, _log, **_kwargs):
                operation = command[1]
                commands.append(operation)
                if operation in ("prepare", "inspect"):
                    release = "2" if Path(command[-1]).name == "release-v2" else "1"
                    return subject.canonical({
                        "qualification": "NOT_EVALUATED",
                        "releaseRef": "sha256:" + release * 64,
                    }) + b"\n"
                if operation == "admin-install":
                    installed_target = json.loads(Path(command[2]).read_text())["source"]["url"]
                    self.assertEqual(target, installed_target)
                    if stop_at_install:
                        raise InstallationBoundaryReached("controlled-install-boundary")
                    return b""
                self.fail("Unexpected launcher operation: " + operation)

            def controlled_psql(command, **_kwargs):
                self.assertEqual("__fixture_psql__", command[0])
                self.assertTrue(stop_at_install, "Rejected remote target reached a database process")
                return subprocess.CompletedProcess(command, 0, b'{"database":"fixture"}', b"")

            argv = ["verify_managed_package.py", "--runtime", str(runtime),
                    "--output", str(output), "--psql", "__fixture_psql__"]
            with mock.patch.object(sys, "argv", argv), \
                    mock.patch.dict(os.environ, environment, clear=True), \
                    mock.patch.object(subject, "ProtocolFixture", return_value=fixture) as fixture_factory, \
                    mock.patch.object(subject, "run", side_effect=controlled_command), \
                    mock.patch.object(subject.subprocess, "run", side_effect=controlled_psql), \
                    mock.patch.object(subject, "ServiceProcess",
                                      side_effect=AssertionError("No service may start in this admission test")):
                try:
                    subject.main()
                except RuntimeError as failure:
                    observed = failure
                else:
                    self.fail("The admission test must stop before any business flow")
            if fixture_factory.called:
                fixture.close.assert_called_once_with()
            result_path = output / "result.json"
            if result_path.exists():
                self.assertFalse(json.loads(result_path.read_text())["passed"])
            return commands, observed

    def test_remote_target_is_rejected_before_admin_install(self):
        commands, failure = self.run_until_install_or_rejection(
            "jdbc:postgresql://remote.invalid/fixture", stop_at_install=False)
        self.assertEqual("ISOLATED_LOCAL_POSTGRES_REQUIRED", str(failure))
        self.assertNotIn("admin-install", commands,
                         "A nonlocal database target must be rejected before migration")

    def test_loopback_targets_reach_the_controlled_install_boundary(self):
        for host in ("127.0.0.1", "localhost"):
            with self.subTest(host=host):
                commands, failure = self.run_until_install_or_rejection(
                    "jdbc:postgresql://" + host + "/fixture", stop_at_install=True)
                self.assertIsInstance(failure, InstallationBoundaryReached)
                self.assertEqual(1, commands.count("admin-install"))


if __name__ == "__main__":
    unittest.main()
