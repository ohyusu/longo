"""Public shell entry-point checks for a JDK path containing spaces."""
import os
from pathlib import Path
import shutil
import signal
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[2] / "scripts/verify-public-api.sh"


class PublicApiJavaHomeTest(unittest.TestCase):
    def invoke(self, jdk_name, version):
        with tempfile.TemporaryDirectory(prefix="public-api-java-home-") as temporary:
            root = Path(temporary)
            checkout = root / "fixture-checkout"
            scripts = checkout / "scripts"
            scripts.mkdir(parents=True)
            shutil.copy2(SCRIPT, scripts / SCRIPT.name)
            (scripts / "unsupported-public-api-prefixes.txt").write_text(
                "example.internal.\n", encoding="utf-8")
            (scripts / "release-modules.txt").write_text(
                "fixture-api|example.fixture|fixture-api\n", encoding="utf-8")
            jdk = root / jdk_name
            (jdk / "bin").mkdir(parents=True)
            javap_log = root / "javap-arguments.txt"
            javap = jdk / "bin/javap"
            javap.write_text(
                "#!/bin/sh\n"
                "printf '%s\\n' \"$@\" >> \"$FIXTURE_JAVAP_LOG\"\n"
                "printf '%s\\n' '" + version + "'\n", encoding="utf-8")
            javap.chmod(0o755)
            jar = jdk / "bin/jar"
            jar.write_text("#!/bin/sh\nexit 97\n", encoding="utf-8")
            jar.chmod(0o755)
            temporary_parent = root / "owned-temporary"
            temporary_parent.mkdir()
            runtime_temporary = root / "runtime-temporary"
            runtime_temporary.mkdir()
            environment = {
                "PATH": os.defpath, "JAVA_HOME": str(jdk),
                "LONGO_PROJECT_VERSION": "fixture-1",
                "FIXTURE_JAVAP_LOG": str(javap_log),
                "TMPDIR": str(runtime_temporary),
                "LANG": "C", "LC_ALL": "C",
            }
            child = subprocess.Popen(
                ["/bin/sh", str(scripts / SCRIPT.name), "--check"],
                cwd=checkout, env=environment, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE, text=True, start_new_session=True)
            try:
                stdout, stderr = child.communicate(timeout=5)
            except BaseException:
                try:
                    os.killpg(child.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                child.communicate(timeout=3)
                raise
            self.assertEqual([], list(temporary_parent.iterdir()),
                             "The public CLI must release its temporary output")
            arguments = javap_log.read_text(encoding="utf-8") if javap_log.exists() else None
            return child.returncode, stdout + stderr, arguments

    def assert_valid_jdk_reaches_candidate_boundary(self, name):
        exit_code, output, arguments = self.invoke(name, "17.0.99")
        self.assertEqual(1, exit_code)
        self.assertIn(
            "Public API candidate JAR is missing: fixture-api/target/fixture-api-fixture-1.jar",
            output)
        self.assertEqual("-version\n", arguments)
        self.assertNotIn("signatures must be generated with JDK 17", output)

    def test_java_home_with_spaces_keeps_one_executable_identity(self):
        self.assert_valid_jdk_reaches_candidate_boundary("fixture jdk 17")

    def test_plain_java_home_reaches_same_candidate_boundary(self):
        self.assert_valid_jdk_reaches_candidate_boundary("fixture-jdk-17")

    def test_non_17_version_is_still_rejected_before_candidate_read(self):
        exit_code, output, arguments = self.invoke("fixture-jdk-21", "21.0.1")
        self.assertEqual(1, exit_code)
        self.assertIn("signatures must be generated with JDK 17; javap is: 21.0.1", output)
        self.assertEqual("-version\n", arguments)
        self.assertNotIn("Public API candidate JAR is missing", output)


if __name__ == "__main__":
    unittest.main()
