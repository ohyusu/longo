"""Public API gate propagates tool failures; all JDK tools are synthetic shell fixtures."""
import os
from pathlib import Path
import shutil
import signal
import subprocess
import tempfile
import unittest


SCRIPTS = Path(__file__).resolve().parents[1]


class PublicApiToolFailureTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="public-api-tool-failure-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.checkout = self.root / "fixture-checkout"
        scripts = self.checkout / "scripts"
        scripts.mkdir(parents=True)
        for name in ("verify-public-api.sh", "public_api_surface.py"):
            shutil.copy2(SCRIPTS / name, scripts / name)
        (scripts / "unsupported-public-api-prefixes.txt").write_text(
            "example.internal.\n", encoding="utf-8")
        (scripts / "release-modules.txt").write_text(
            "fixture-api|example.fixture|fixture-api\n", encoding="utf-8")
        candidate = self.checkout / "fixture-api/target/fixture-api-fixture-1.jar"
        candidate.parent.mkdir(parents=True)
        candidate.write_bytes(b"Synthetic candidate: no real JDK reads this file.")
        self.baseline = self.checkout / "docs/reference/PUBLIC_API_BASELINE.txt"
        self.baseline.parent.mkdir(parents=True)
        jdk = self.root / "fixture JDK 17"
        (jdk / "bin").mkdir(parents=True)
        self.log = self.root / "tool-calls.txt"
        self.temporary_parent = self.root / "owned-temporary"
        self.temporary_parent.mkdir()
        self.runtime_temporary = self.root / "runtime-temporary"
        self.runtime_temporary.mkdir()
        signature = self.root / "signatures.txt"
        metadata = self.root / "metadata.txt"
        boundary = (
            "Classfile jar:file:///synthetic.jar!/example/PublicApi.class\n"
            "  SHA-256 checksum " + "a" * 64 + "\n"
        )
        signature.write_text(
            boundary + "public final class example.PublicApi {\n"
            "  public example.PublicApi();\n"
            "    descriptor: ()V\n}\n", encoding="utf-8")
        metadata.write_text(boundary, encoding="utf-8")
        javap = jdk / "bin/javap"
        javap.write_text(
            '#!/bin/sh\n'
            'if [ "$1" = "-version" ]; then\n'
            '  printf "%s\\n" version >> "$FIXTURE_TOOL_LOG"\n'
            '  printf "%s\\n" 17.0.99\n'
            '  if [ "$FIXTURE_TOOL_FAILURE" = version ]; then exit 37; fi\n'
            '  exit 0\n'
            'fi\n'
            'case " $* " in\n'
            '  *" -v "*) stage=metadata; document="$FIXTURE_METADATA" ;;\n'
            '  *) stage=signature; document="$FIXTURE_SIGNATURE" ;;\n'
            'esac\n'
            'printf "%s\\n" "$stage" >> "$FIXTURE_TOOL_LOG"\n'
            'cat "$document"\n'
            'if [ "$FIXTURE_TOOL_FAILURE" = "$stage" ]; then exit 37; fi\n',
            encoding="utf-8")
        javap.chmod(0o755)
        jar = jdk / "bin/jar"
        jar.write_text(
            '#!/bin/sh\n'
            'printf "%s\\n" jar >> "$FIXTURE_TOOL_LOG"\n'
            'if [ "$FIXTURE_TOOL_FAILURE" = empty ]; then exit 0; fi\n'
            'printf "%s\\n" example/PublicApi.class\n'
            'if [ "$FIXTURE_TOOL_FAILURE" = jar ]; then exit 37; fi\n',
            encoding="utf-8")
        jar.chmod(0o755)
        self.environment = {
            "PATH": os.defpath, "JAVA_HOME": str(jdk),
            "LONGO_PROJECT_VERSION": "fixture-1",
            "FIXTURE_TOOL_LOG": str(self.log),
            "FIXTURE_SIGNATURE": str(signature),
            "FIXTURE_METADATA": str(metadata),
            "TMPDIR": str(self.runtime_temporary),
            "LANG": "C", "LC_ALL": "C",
        }
        code, output, calls = self.invoke("none", "--update")
        self.assertEqual(0, code, output)
        self.assertEqual(["version", "jar", "signature", "metadata"], calls)
        self.original_baseline = self.baseline.read_bytes()

    def invoke(self, failure, mode="--check"):
        self.log.write_text("", encoding="utf-8")
        environment = dict(self.environment, FIXTURE_TOOL_FAILURE=failure)
        child = subprocess.Popen(
            ["/bin/sh", str(self.checkout / "scripts/verify-public-api.sh"), mode],
            cwd=self.checkout, env=environment, stdout=subprocess.PIPE,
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
        self.assertEqual([], list(self.temporary_parent.iterdir()),
                         "The gate must release its own temporary files")
        return child.returncode, stdout + stderr, self.log.read_text(encoding="utf-8").splitlines()

    def test_valid_tools_still_verify_with_jdk_path_containing_spaces(self):
        code, output, calls = self.invoke("none")
        self.assertEqual(0, code, output)
        self.assertIn("Public API baseline verified:", output)
        self.assertEqual(["version", "jar", "signature", "metadata"], calls)
        self.assertEqual(self.original_baseline, self.baseline.read_bytes())

    def test_failed_version_probe_is_not_accepted_as_jdk_17(self):
        code, output, calls = self.invoke("version")
        self.assertNotEqual(0, code, output)
        self.assertEqual(["version"], calls)
        self.assertEqual(self.original_baseline, self.baseline.read_bytes())

    def test_partial_jar_listing_does_not_verify_or_update_baseline(self):
        for mode in ("--check", "--update"):
            with self.subTest(mode=mode):
                code, output, calls = self.invoke("jar", mode)
                self.assertNotEqual(0, code, output)
                self.assertEqual(["version", "jar"], calls)
                self.assertEqual(self.original_baseline, self.baseline.read_bytes())

    def test_failed_signature_or_metadata_probe_still_rejects(self):
        for failure in ("signature", "metadata"):
            with self.subTest(stage=failure):
                code, output, _calls = self.invoke(failure)
                self.assertNotEqual(0, code, output)
                self.assertEqual(self.original_baseline, self.baseline.read_bytes())

    def test_empty_jar_listing_cannot_produce_empty_candidate(self):
        code, output, calls = self.invoke("empty")
        self.assertNotEqual(0, code, output)
        self.assertEqual(["version", "jar"], calls)
        self.assertEqual(self.original_baseline, self.baseline.read_bytes())


if __name__ == "__main__":
    unittest.main()
