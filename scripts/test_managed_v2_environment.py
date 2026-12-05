"""Inspect the real Managed V2 main before its first subprocess; never start PG or Java."""
import contextlib
import io
import json
import os
from pathlib import Path
import shutil
import sys
import tempfile
import unittest
from unittest import mock

_DIRECTORY = str(Path(__file__).resolve().parent)
sys.path.insert(0, _DIRECTORY)
try:
    import verify_managed_v2 as subject
finally:
    sys.path.remove(_DIRECTORY)


class BeforeAnyProcess(RuntimeError):
    pass


class ManagedV2EnvironmentTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        initdb = shutil.which("initdb")
        postgres = os.environ.get("LONGO_TEST_PG_BIN") or (str(Path(initdb).parent) if initdb else None)
        maven = os.environ.get("LONGO_TEST_MAVEN") or shutil.which("mvn")
        java = os.environ.get("LONGO_TEST_JAVA_HOME") or os.environ.get("JAVA_HOME")
        if not all((postgres, maven, java)):
            raise unittest.SkipTest("Installed PostgreSQL/Maven/JDK paths are required for pre-launch admission only")
        cls.postgres = Path(postgres).resolve(strict=True)
        cls.maven = Path(maven).resolve(strict=True)
        cls.java = Path(java).resolve(strict=True)

    def exercise(self, inherited, selector="ManagedMainManagementConformanceTest", with_v1=False,
                 expected_sources=("LONGO_MANAGED_MAIN_TEST_URL",), expected_tests=1):
        with tempfile.TemporaryDirectory(prefix="longo-v2-env-admission-") as temporary:
            evidence = Path(temporary).resolve() / "evidence"
            environment = {
                "PATH": os.defpath, "JAVA_HOME": str(self.java),
                "R14_CONTROL_MARKER": "preserved",
                "LONGO_PACKAGE_TEST_URL": "jdbc:postgresql://unrelated.invalid/never-use",
                **inherited,
            }
            captured = {}
            password_file = None

            def before_process(command, **kwargs):
                nonlocal password_file
                self.assertEqual(str(self.postgres / "initdb"), command[0])
                self.assertEqual(str(evidence / "postgres"), command[command.index("-D") + 1])
                captured.update(kwargs["env"])
                password_file = Path(next(value.split("=", 1)[1] for value in command
                                          if value.startswith("--pwfile=")))
                self.assertTrue(password_file.is_file())
                raise BeforeAnyProcess("CONTROLLED_BEFORE_INITDB")

            argv = ["verify_managed_v2.py", "--java-home", str(self.java),
                    "--maven", str(self.maven), "--postgres-bin", str(self.postgres),
                    "--evidence", str(evidence)]
            if selector is not None:
                argv += ["--test", selector, "--expected-tests", str(expected_tests)]
            if with_v1:
                argv.append("--with-v1")
            with mock.patch.object(sys, "argv", argv), \
                    mock.patch.dict(os.environ, environment, clear=True), \
                    mock.patch.object(subject.subprocess, "run", side_effect=before_process) as process, \
                    mock.patch.object(subject, "sources", return_value={}), \
                    contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaisesRegex(BeforeAnyProcess, "^CONTROLLED_BEFORE_INITDB$"):
                    subject.main()
                self.assertEqual(environment, dict(os.environ), "The caller environment must not be changed")
            process.assert_called_once()
            self.assertIsNotNone(password_file)
            self.assertFalse(password_file.exists(), "The unstarted bootstrap secret must be cleaned up")
            self.assertFalse((evidence / "postgres").exists(), "No database process or data directory may be created")
            record = json.loads((evidence / "command.json").read_text())
            self.assertFalse(record["validationPassed"], "Pre-launch interception cannot grant runtime qualification")
            self.assertNotIn("postgresStopExitCode", record, "An unstarted cluster must not be stopped")
            self.assertNotIn("LONGO_PACKAGE_TEST_URL", captured)
            self.assertEqual("preserved", captured["R14_CONTROL_MARKER"])
            expected_urls = set(expected_sources) | {
                name.replace("_TEST_URL", "_TARGET_TEST_URL")
                for name in expected_sources if name in subject.DATABASES
            }
            self.assertEqual(expected_urls, {name for name in captured if name.startswith("LONGO_") and "TEST_URL" in name})
            self.assertEqual(len(expected_urls), len({captured[name] for name in expected_urls}))
            for name in expected_urls:
                self.assertTrue(captured[name].startswith("jdbc:postgresql://127.0.0.1:"))
            self.assertEqual(len(expected_urls), record["databaseCount"])
            self.assertEqual(expected_tests, record["expectedTests"])
            if selector is None:
                selection = next(value.removeprefix("-Dtest=") for value in record["argv"]
                                 if value.startswith("-Dtest="))
                consumer = selection.split(",")[0].split("#", 1)[1].split("+")
                self.assertEqual(list(subject.CONSUMER_METHODS), consumer)
                self.assertNotIn(subject.RESTORE_DRILL_METHOD, consumer)
            self.assertTrue(captured["PGPASSWORD"] == captured["LONGO_MANAGED_V2_ADMIN_PASSWORD"])
            self.assertNotEqual("inherited-password", captured["PGPASSWORD"])
            return captured

    def test_ambient_libpq_authority_is_removed_before_any_process(self):
        environment = self.exercise({
            "PGHOSTADDR": "203.0.113.99",
            "PGSERVICE": "never-read-service",
            "PGSERVICEFILE": "/__never_read_service_file__",
            "PGDATABASE": "unrelated_database",
            "PGOPTIONS": "-c role=unrelated_role",
            "PGPASSWORD": "inherited-password",
        })
        self.assertEqual({"PGPASSWORD"}, {key for key in environment if key.startswith("PG")})

    def test_recovery_and_jvm_options_cannot_inherit_an_external_authority(self):
        foreign = {
            "LONGO_RECOVERY_ADMIN_URL": "jdbc:postgresql://unrelated.invalid/postgres",
            "LONGO_RECOVERY_ADMIN_USER": "foreign",
            "LONGO_RECOVERY_ADMIN_PASSWORD": "foreign-secret",
            "LONGO_MANAGED_V2_RESTORE_ARTIFACTS": "/__foreign_restore_directory__",
            "LONGO_MANAGED_SESSION_UPDATE_PROTECTED": "true",
            "LONGO_POSTGRES_BIN": "/__foreign_postgres__",
            "MAVEN_ARGS": "-Dtest=PostgresRestoreDrillConformanceTest",
            "MAVEN_OPTS": "-Dlongo.test.postgres.url=jdbc:postgresql://unrelated.invalid/db",
            "JAVA_TOOL_OPTIONS": "-Dlongo.test.postgres.allowClean=true",
            "JDK_JAVA_OPTIONS": "-Dforeign.authority=true",
            "_JAVA_OPTIONS": "-Dforeign.authority=true",
            "JDK_JAVAC_OPTIONS": "-processor ForeignProcessor",
        }
        environment = self.exercise(foreign)
        self.assertTrue(set(foreign).isdisjoint(environment))
        self.assertEqual(str(self.java), environment["LONGO_BUILD_JAVA_HOME"])

    def test_clean_environment_preserves_owned_password_and_prelaunch_cleanup(self):
        environment = self.exercise({})
        self.assertEqual({"PGPASSWORD"}, {key for key in environment if key.startswith("PG")})


    def test_retention_selector_allocates_only_its_baseline_and_retention_databases(self):
        self.exercise({}, selector="ManagedV2ConsumerConformanceTest#"
                      "consumedNativeOccurrencesPreserveManagedEvidenceAndUnacknowledgedRun",
                      expected_sources=("LONGO_MANAGED_V2_TEST_URL", "LONGO_MANAGED_V2_RETENTION_TEST_URL"))

    def test_registered_suite_allocates_both_host_configurations(self):
        self.exercise({}, selector="RegisteredManagedHostConformanceTest", expected_tests=2,
                      expected_sources=("LONGO_MANAGED_V2_REGISTERED_TEST_URL",
                                        "LONGO_MANAGED_V2_REGISTERED_CONFIGURED_TEST_URL"))

    def test_default_matrix_registers_routine_databases_and_keeps_restore_drill_separate(self):
        required = {"LONGO_MANAGED_V2_RETENTION_TEST_URL",
                    "LONGO_MANAGED_V2_REGISTERED_CONFIGURED_TEST_URL"}
        self.assertTrue(required.issubset(subject.DATABASES))
        for with_v1, count in ((False, 27), (True, 43)):
            with self.subTest(with_v1=with_v1):
                sources = {**subject.DATABASES, **subject.SOURCE_ONLY_DATABASES,
                           **(subject.V1_DATABASES if with_v1 else {})}
                self.exercise({}, selector=None, with_v1=with_v1,
                              expected_sources=sources, expected_tests=count)


if __name__ == "__main__":
    unittest.main()
