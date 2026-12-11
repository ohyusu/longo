"""Public distribution CLI ownership checks with temporary, inert tool fixtures."""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import tempfile
import unittest


SOURCE_ROOT = Path(__file__).resolve().parents[2]
PRODUCT = "scripts/build-terminal-product-distribution.ts"
SMOKE = "scripts/build-terminal-distribution-smoke.sh"

MAVEN = """#!/bin/sh
set -eu
printf 'maven:%s\\n' "$*" >> "$LONGO_FIXTURE_CALLS"
for argument do
    case "$argument" in
        -Dexpression=project.version) printf '0.1.0-SNAPSHOT\\n'; exit 0 ;;
        -Dmdep.outputFile=*)
            destination=${argument#-Dmdep.outputFile=}
            printf '%s\\n' "$LONGO_FIXTURE_REPO/dependency.jar" > "$destination"
            exit 0 ;;
    esac
done
case "$LONGO_FIXTURE_MODE" in
    build-failure) exit 23 ;;
    foreign-before-failure)
        mkdir "$LONGO_FIXTURE_OUTPUT"
        printf 'foreign output\\n' > "$LONGO_FIXTURE_OUTPUT/sentinel.txt"
        exit 23 ;;
    smoke-claim)
        mkdir "$LONGO_FIXTURE_OUTPUT"
        printf 'other build\\n' > "$LONGO_FIXTURE_OUTPUT/sentinel.txt"
        exit 0 ;;
    owned-failure|smoke) exit 0 ;;
    *) exit 91 ;;
esac
"""

JAVA = """#!/bin/sh
set -eu
printf 'java:%s\\n' "$*" >> "$LONGO_FIXTURE_CALLS"
[ "$#" = 1 ] && [ "$1" = -version ] || exit 91
printf 'openjdk version "17.0.0"\\n' >&2
"""

BUN = """#!/bin/sh
set -eu
printf 'bun:%s\\n' "$*" >> "$LONGO_FIXTURE_CALLS"
case "$*" in
    --version) printf '1.3.14\\n' ;;
    'run prepare:client'|'run check'|'run build:standalone') ;;
    *) exit 91 ;;
esac
"""

JAR = """#!/bin/sh
set -eu
printf 'jar:%s\\n' "$*" >> "$LONGO_FIXTURE_CALLS"
[ "$1" = --create ] && [ "$2" = --file ] || exit 91
printf 'synthetic archive\\n' > "$3"
"""

JLINK = """#!/bin/sh
set -eu
printf 'jlink:%s\\n' "$*" >> "$LONGO_FIXTURE_CALLS"
previous=
for argument do
    if [ "$previous" = --output ]; then
        mkdir -p "$argument/bin"
        printf 'synthetic runtime\\n' > "$argument/bin/java"
        exit 0
    fi
    previous=$argument
done
exit 91
"""

UNZIP = """#!/bin/sh
set -eu
[ "$1" = -Z1 ] || exit 91
printf '%s\\n' \\
    io/github/ohyusu/longo/appserver/LongoAppServerMain.class \\
    io/github/ohyusu/longo/appserver/AppServerGoldenProductHost.class \\
    io/github/ohyusu/longo/core/AgentRunners.class \\
    io/github/ohyusu/longo/testkit/ScriptedModel.class \\
    io/github/ohyusu/longo/session/file/FileSessionStore.class \\
    io/github/ohyusu/longo/session/codec/SessionEntryCodec.class \\
    tools/jackson/core/JacksonException.class
"""


class DistributionOutputOwnershipTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        if os.name != "posix":
            raise unittest.SkipTest("The smoke distribution launcher requires POSIX sh")
        selected = os.environ.get("LONGO_TEST_BUN") or shutil.which("bun")
        if not selected:
            raise RuntimeError("Bun 1.3.14 is required for the public product distribution CLI")
        cls.bun = str(Path(selected).resolve())

    def setUp(self) -> None:
        temporary = tempfile.TemporaryDirectory(prefix="longo-distribution-ownership-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.project = self.root / "project"
        self.caller = self.root / "caller"
        self.temporary = self.root / "temporary"
        self.runtime_temporary = self.root / "runtime-temporary"
        self.bin = self.root / "fixture-bin"
        self.java_home = self.root / "fixture-jdk"
        for path in (self.project, self.caller, self.temporary, self.runtime_temporary,
                     self.bin, self.java_home / "bin"):
            path.mkdir(parents=True)
        for relative in (
            PRODUCT, SMOKE, "scripts/windows-batch-command.ts",
            "scripts/java-runtime-dependencies.ts", "scripts/product-execution-mode.ts",
            "scripts/sbom-license-policy.json", "scripts/node-license-notices.ts",
            "scripts/bun-runtime-notices.ts", "scripts/read-build-file.ts", "scripts/publish-new-directory.py",
        ):
            target = self.project / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes((SOURCE_ROOT / relative).read_bytes())
        self.calls = self.root / "calls.txt"
        self.write_executable(self.project / "mvnw", MAVEN)
        for name, body in (("bun", BUN), ("unzip", UNZIP)):
            self.write_executable(self.bin / name, body)
        for name, body in (("java", JAVA), ("jar", JAR), ("jlink", JLINK)):
            self.write_executable(self.java_home / "bin" / name, body)
        self.terminal = self.project / "product/clients/terminal"
        self.write_executable(self.terminal / "dist/longo", "#!/bin/sh\nexit 0\n")
        launcher = "#!/bin/sh\nLONGO_AVAILABLE_PROVIDERS=deepseek,openai,openai-compatible,zhipu\n"
        for name in ("longo-app-server", "longo-web"):
            self.write_executable(self.project / "packaging/runtime/bin" / name, launcher)
        self.write_executable(
            self.project / "testing/fixtures/terminal-distribution/longo-app-server",
            "#!/bin/sh\nexit 0\n",
        )
        self.write_file(self.project / "dependency.jar", b"synthetic dependency\n")
        for relative in (
            "product/longo-app-server/target/longo-app-server-0.1.0-SNAPSHOT.jar",
            "testing/longo-testkit/target/longo-testkit-0.1.0-SNAPSHOT.jar",
            "longo-core/target/longo-core-0.1.0-SNAPSHOT.jar",
            "sessions/longo-session-file/target/longo-session-file-0.1.0-SNAPSHOT.jar",
        ):
            self.write_file(self.project / relative, b"synthetic artifact\n")
        self.write_file(self.project / "LICENSE", b"synthetic license\n")
        self.write_file(self.project / "NOTICE", b"synthetic notice\n")
        required = (
            "longo-product-host", "longo-deepseek",
            "longo-product-provider-openai", "longo-product-provider-zhipu",
            "longo-session-codec",
        )
        bom = {
            "bomFormat": "CycloneDX", "specVersion": "1.6",
            "metadata": {"component": {"group": "io.github.ohyusu.longo",
                                     "name": "longo-web", "version": "0.1.0-SNAPSHOT"}},
            "components": [{"group": "io.github.ohyusu.longo", "name": name,
                            "version": "0.1.0-SNAPSHOT", "licenses": [{"license": {"id": "MIT"}}]}
                           for name in required],
        }
        self.write_file(
            self.project / "product/longo-web/target/longo-product-runtime-bom.json",
            json.dumps(bom).encode(),
        )

    def test_preexisting_dangling_product_output_is_preserved(self) -> None:
        output = self.caller / "bundle"
        target = self.caller / "missing-target"
        output.symlink_to(target, target_is_directory=True)

        result = self.run_cli(PRODUCT, output, "build-failure")

        self.assertNotEqual(0, result.returncode)
        self.assertTrue(output.is_symlink(), "Unowned dangling output must not be removed")
        self.assertEqual(str(target), os.readlink(output))
        self.assertFalse(target.exists())
        self.assertEqual([], list(self.temporary.iterdir()))

    def test_output_claimed_during_failed_product_build_is_preserved(self) -> None:
        output = self.caller / "bundle"

        result = self.run_cli(PRODUCT, output, "foreign-before-failure")

        self.assertNotEqual(0, result.returncode)
        self.assertIn("failed with exit code 23", result.stderr)
        self.assertTrue((output / "sentinel.txt").is_file(), "Build cleanup deleted another owner's output")
        self.assertEqual(b"foreign output\n", (output / "sentinel.txt").read_bytes())
        self.assertEqual([], list(self.temporary.iterdir()))

    def test_version_probe_reports_maven_output_and_exit_code(self) -> None:
        self.write_executable(self.project / "mvnw", """#!/bin/sh
printf '%s\\n' 'Model could not resolve its parent'
printf '%s\\n' 'Mirror unavailable' >&2
exit 41
""")

        result = self.run_cli(PRODUCT, self.caller / "bundle", "build-failure")

        self.assertNotEqual(0, result.returncode)
        for detail in ("exit code 41", "Model could not resolve its parent", "Mirror unavailable"):
            self.assertIn(detail, result.stderr)

    def test_product_build_failure_before_output_creation_leaves_no_output(self) -> None:
        output = self.caller / "bundle"

        result = self.run_cli(PRODUCT, output, "build-failure")

        self.assertNotEqual(0, result.returncode)
        self.assertIn("failed with exit code 23", result.stderr)
        self.assertFalse(output.exists())
        self.assertEqual(2, self.calls.read_text().count("maven:"))
        self.assertEqual([], list(self.temporary.iterdir()))

    def test_product_failure_after_output_creation_cleans_owned_output(self) -> None:
        output = self.caller / "bundle"
        (self.project / "LICENSE").unlink()

        result = self.run_cli(PRODUCT, output, "owned-failure")

        self.assertNotEqual(0, result.returncode)
        self.assertIn("LICENSE", result.stderr)
        self.assertIn("ENOENT", result.stderr)
        self.assertFalse(output.exists())
        self.assertEqual(4, self.calls.read_text().count("maven:"))
        self.assertEqual([], list(self.temporary.iterdir()))

    def test_product_build_keeps_a_destination_claimed_during_jar_validation(self) -> None:
        output = self.caller / "bundle"
        self.write_file(self.project / "packaging/runtime/bin/longo-host-mode", b"local\n")
        self.write_file(self.project / "product/longo-web/target/longo-web-0.1.0-SNAPSHOT.jar", b"fixture")
        self.write_executable(self.java_home / "bin/jar", """#!/bin/sh
[ "$1" = tf ] || exit 91
if mkdir "$LONGO_FIXTURE_OUTPUT"; then
    printf 'other build\\n' > "$LONGO_FIXTURE_OUTPUT/sentinel.txt"
fi
exit 33
""")

        result = self.run_cli(PRODUCT, output, "owned-failure")

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("33", result.stderr)
        self.assertTrue((output / "sentinel.txt").is_file())
        self.assertEqual(b"other build\n", (output / "sentinel.txt").read_bytes())
        self.assertEqual([output], list(self.caller.iterdir()))
        self.assertEqual([], list(self.temporary.iterdir()))

    def test_existing_product_output_is_rejected_before_tools(self) -> None:
        output = self.caller / "bundle"
        self.write_file(output / "sentinel.txt", b"retained\n")
        before = self.snapshot(output)

        result = self.run_cli(PRODUCT, output, "build-failure")

        self.assertNotEqual(0, result.returncode)
        self.assertIn("already exists", result.stderr)
        self.assertEqual(before, self.snapshot(output))
        self.assertFalse(self.calls.exists())

    def test_relative_smoke_output_uses_caller_directory_and_preserves_terminal_neighbor(self) -> None:
        foreign = self.terminal / "relative-bundle"
        self.write_file(foreign / "sentinel.txt", b"terminal neighbor\n")
        before = self.snapshot(foreign)

        result = self.run_cli(SMOKE, Path("relative-bundle"), "smoke")

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(before, self.snapshot(foreign), "Relative output wrote into the script's later working directory")
        self.assertTrue((self.caller / "relative-bundle/longo").is_file())
        self.assertTrue((self.caller / "relative-bundle/SHA256SUMS").is_file())
        self.assertEqual([], list(self.temporary.iterdir()))

    def test_absolute_smoke_output_still_finishes_with_manifest(self) -> None:
        output = self.caller / "absolute-bundle"

        result = self.run_cli(SMOKE, output, "smoke")

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue((output / "longo").is_file())
        self.assertTrue((output / "SHA256SUMS").is_file())
        self.assertIn("jlink:", self.calls.read_text())
        self.assertEqual([], list(self.temporary.iterdir()))

    def test_smoke_keeps_directory_claimed_while_building(self) -> None:
        output = self.caller / "bundle"

        result = self.run_cli(SMOKE, output, "smoke-claim")

        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(["sentinel.txt"], [p.name for p in output.iterdir()])
        self.assertEqual(b"other build\n", (output / "sentinel.txt").read_bytes())
        self.assertEqual([output], list(self.caller.iterdir()))

    def test_existing_relative_smoke_output_is_rejected_before_tools(self) -> None:
        output = self.caller / "bundle"
        self.write_file(output / "sentinel.txt", b"retained\n")
        before = self.snapshot(output)

        result = self.run_cli(SMOKE, Path("bundle"), "smoke")

        self.assertNotEqual(0, result.returncode)
        self.assertIn("already exists", result.stderr)
        self.assertEqual(before, self.snapshot(output))
        self.assertFalse(self.calls.exists())
        self.assertEqual([], list(self.temporary.iterdir()))

    def run_cli(self, script: str, output: Path, mode: str) -> subprocess.CompletedProcess[str]:
        command = ([self.bun, "run", str(self.project / script), str(output), "--host-only"]
                   if script == PRODUCT else ["/bin/sh", str(self.project / script), str(output)])
        environment = {
            "PATH": str(self.bin) + os.pathsep + "/usr/bin:/bin",
            "JAVA_HOME": str(self.java_home), "TMPDIR": str(self.runtime_temporary),
            "LONGO_EXECUTION_MODE": "local",
            "LONGO_FIXTURE_MODE": mode, "LONGO_FIXTURE_REPO": str(self.project),
            "LONGO_FIXTURE_OUTPUT": str(output), "LONGO_FIXTURE_CALLS": str(self.calls),
        }
        process = subprocess.Popen(command, cwd=self.caller, env=environment,
                                   stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                   text=True, start_new_session=True)
        try:
            stdout, stderr = process.communicate(timeout=10)
        except subprocess.TimeoutExpired:
            os.killpg(process.pid, signal.SIGKILL)
            process.communicate(timeout=5)
            self.fail("Synthetic distribution CLI did not exit within its bound")
        finally:
            if process.poll() is None:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait(timeout=5)
        return subprocess.CompletedProcess(command, process.returncode, stdout, stderr)

    @staticmethod
    def write_file(path: Path, value: bytes) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(value)

    @classmethod
    def write_executable(cls, path: Path, value: str) -> None:
        cls.write_file(path, value.encode())
        path.chmod(0o700)

    @staticmethod
    def snapshot(root: Path):
        return {str(path.relative_to(root)):
                ("directory" if path.is_dir() else hashlib.sha256(path.read_bytes()).hexdigest())
                for path in root.rglob("*")}


if __name__ == "__main__":
    unittest.main()
