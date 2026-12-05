"""Admission ordering at public Orders main; every external operation is a test double."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock

_DIRECTORY = str(Path(__file__).resolve().parent)
sys.path.insert(0, _DIRECTORY)
try:
    import verify_managed_orders_package as subject
finally:
    sys.path.remove(_DIRECTORY)


class InstallationBoundaryReached(RuntimeError):
    pass


class ForbiddenService:
    def __init__(self, *_args, **_kwargs):
        raise AssertionError("No service may start in an admission test")


class ManagedOrdersAdmissionTest(unittest.TestCase):
    def exercise(self, source_host, target_host):
        with tempfile.TemporaryDirectory(prefix="longo-orders-admission-") as temporary:
            root = Path(temporary).resolve()
            runtime = root / "runtime"
            (runtime / "bin").mkdir(parents=True)
            (runtime / "lib").mkdir()
            files = {"bin/longo": b"fixture launcher, never executed\n",
                     "lib/application.jar": b"synthetic artifact, never loaded\n",
                     "classpath.list": b"lib/application.jar\n"}
            for name, data in files.items():
                (runtime / name).write_bytes(data)
            (runtime / "package.sha256.json").write_text(json.dumps({
                name: hashlib.sha256(data).hexdigest() for name, data in files.items()}))
            java = root / "synthetic-java"
            (java / "bin").mkdir(parents=True)
            (java / "release").write_text('JAVA_VERSION="21"\n')
            for executable in ("java", "javac"):
                (java / "bin" / executable).write_text("fixture, never executed\n")
            output = root / "output"
            environment = {
                "PATH": os.defpath, "JAVA_HOME": str(java),
                "LONGO_PACKAGE_TEST_URL": "jdbc:postgresql://" + source_host + "/source_fixture",
                "LONGO_PACKAGE_TEST_USER": "source_user",
                "LONGO_PACKAGE_TEST_PASSWORD": "source-fixture-secret",
                "LONGO_PACKAGE_TARGET_TEST_URL": "jdbc:postgresql://" + target_host + "/target_fixture",
                "LONGO_PACKAGE_TARGET_USER": "target_user",
                "LONGO_PACKAGE_TARGET_PASSWORD": "target-fixture-secret",
                "LONGO_PACKAGE_ADMIN_USER": "admin_user",
                "LONGO_PACKAGE_ADMIN_PASSWORD": "admin-fixture-secret",
                "LONGO_PACKAGE_OWNER_ROLE": "owner_role",
                "LONGO_PACKAGE_WORKLOAD_USER": "workload_user",
            }
            commands = []
            fixture = mock.Mock(uri="http://127.0.0.1:1", requests=[], errors=[])

            def controlled_command(command, _cwd, _environment, _log, **_kwargs):
                if command[0] == str(java / "bin/javac"):
                    commands.append("javac-fixture")
                    return b""
                self.assertEqual(str(runtime / "bin/longo"), command[0],
                                 "Only the inert compiler/launcher boundary is allowed")
                operation = command[1]
                commands.append(operation)
                if operation in ("prepare", "inspect"):
                    bundle = Path(command[-1])
                    if operation == "prepare":
                        bundle.mkdir()
                        (bundle / "release.json").write_bytes(b'{"fixture":"inert"}')
                    return subject.canonical({
                        "qualification": "NOT_EVALUATED",
                        "releaseRef": "sha256:" + hashlib.sha256((bundle / "release.json").read_bytes()).hexdigest(),
                    }) + b"\n"
                if operation == "admin-install":
                    raise InstallationBoundaryReached("CONTROLLED_INSTALL_BOUNDARY")
                self.fail("Unexpected launcher operation: " + operation)

            def controlled_psql(command, **_kwargs):
                self.assertEqual("__fixture_psql__", command[0])
                self.assertIn(command[command.index("-h") + 1], ("127.0.0.1", "localhost"),
                              "A nonlocal target reached a database-process boundary")
                user = command[command.index("-U") + 1]
                self.assertIn(user, ("source_user", "admin_user"))
                database = {"source_user": "source_fixture", "admin_user": "target_fixture"}[user]
                return subprocess.CompletedProcess(command, 0,
                                                    json.dumps({"database": database}).encode(), b"")

            argv = ["verify_managed_orders_package.py", "--runtime", str(runtime),
                    "--output", str(output), "--psql", "__fixture_psql__"]
            with mock.patch.object(sys, "argv", argv), \
                    mock.patch.dict(os.environ, environment, clear=True), \
                    mock.patch.object(subject, "OrdersProtocol", return_value=fixture) as fixture_factory, \
                    mock.patch.object(subject, "ServiceProcess", ForbiddenService), \
                    mock.patch.object(subject, "run", side_effect=controlled_command), \
                    mock.patch.object(subject.subprocess, "run", side_effect=controlled_psql), \
                    mock.patch.object(subject.shutil, "disk_usage", return_value=SimpleNamespace(free=1024**3)):
                try:
                    subject.main()
                except RuntimeError as failure:
                    observed = failure
                else:
                    self.fail("No business or recovery flow may run beyond admission")
            if fixture_factory.called:
                fixture.close.assert_called_once_with()
            result = output / "result.json"
            if result.exists():
                self.assertFalse(json.loads(result.read_text())["passed"])
            return commands, observed

    def test_remote_source_is_rejected_before_any_install(self):
        commands, failure = self.exercise("remote.invalid", "127.0.0.1")
        self.assertNotIn("admin-install", commands, "Source admission must precede the first migration")
        self.assertEqual("ISOLATED_LOCAL_POSTGRES_REQUIRED", str(failure))

    def test_remote_target_is_rejected_before_any_install(self):
        commands, failure = self.exercise("127.0.0.1", "remote.invalid")
        self.assertNotIn("admin-install", commands, "Target admission must precede the first migration")
        self.assertEqual("ISOLATED_LOCAL_POSTGRES_REQUIRED", str(failure))

    def test_loopback_targets_reach_the_controlled_install_boundary(self):
        commands, failure = self.exercise("127.0.0.1", "localhost")
        self.assertIsInstance(failure, InstallationBoundaryReached)
        self.assertEqual(1, commands.count("admin-install"))


if __name__ == "__main__":
    unittest.main()
