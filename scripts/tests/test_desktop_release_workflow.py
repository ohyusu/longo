"""Offline contracts for the Desktop workflow verifier's exact-once and input-I/O boundary."""
from pathlib import Path
import os
import re
import subprocess
import tempfile
import textwrap
import unittest

ROOT = Path(__file__).resolve().parents[2]
OWNER = Path("scripts/verify-desktop-release-workflow.sh")
WORKFLOW = Path(".github/workflows/desktop-platform.yml")
TRIGGER = b"      publish_installers:\n"


class DesktopReleaseWorkflowContracts(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="longo-desktop-workflow-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.script = self.root / OWNER
        self.workflow = self.root / WORKFLOW
        self.script.parent.mkdir(parents=True)
        self.workflow.parent.mkdir(parents=True)
        self.script.write_bytes((ROOT / OWNER).read_bytes())
        self.workflow.write_bytes((ROOT / WORKFLOW).read_bytes())

    def run_gate(self):
        self.gate_result = subprocess.run(
            ["sh", str(self.script)], cwd=self.root, text=True, capture_output=True,
            env={"PATH": "/usr/bin:/bin", "LC_ALL": "C", "LANG": "C"}, timeout=10,
        )
        return self.gate_result

    def assert_rejected(self):
        result = self.run_gate()
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertNotIn("Desktop release workflow verified:", result.stdout)
        return result

    def test_current_workflow_is_accepted(self):
        result = self.run_gate()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("Desktop release workflow verified:", result.stdout)

    def test_macos_runner_choice_rejects_freeform_or_paid_options(self):
        original = self.workflow.read_text()
        for old, replacement in (
            ("        type: choice", "        type: string"),
            ("        default: macos-latest", "        default: macos-15-xlarge"),
            ("          - macos-15\n", "          - macos-15-xlarge\n"),
            ("          - macos-15\n", "          - macos-15\n          - macos-latest-xlarge\n"),
        ):
            with self.subTest(replacement=replacement):
                self.assertEqual(original.count(old), 1)
                self.workflow.write_text(original.replace(old, replacement, 1))
                self.assertIn("standard ARM64 macOS runner choices", self.assert_rejected().stderr)

    def test_macos_matrix_resolves_only_to_literal_free_runners(self):
        original = self.workflow.read_text()
        selection = "${{ inputs.macos_runner == 'macos-15' && 'macos-15' || 'macos-latest' }}"
        for replacement in (
            "${{ inputs.macos_runner }}",
            selection.replace("'macos-15' ||", "inputs.macos_runner ||"),
            selection.replace("'macos-latest'", "'macos-latest-xlarge'"),
            selection.replace("'macos-15' ||", "'macos-15-xlarge' ||"),
        ):
            with self.subTest(replacement=replacement):
                self.assertEqual(original.count(selection), 1)
                self.workflow.write_text(original.replace(selection, replacement, 1))
                self.assertIn("native runner matrix", self.assert_rejected().stderr)

    def test_native_job_name_and_runner_follow_the_selected_matrix(self):
        for old, replacement in (
            ("name: ${{ matrix.os }} packaged clean room", "name: macos-latest packaged clean room"),
            ("runs-on: ${{ matrix.os }}", "runs-on: macos-latest"),
        ):
            with self.subTest(replacement=replacement):
                self.replace_in_job("packaged-clean-room", old, replacement)
                self.assertIn("selected matrix runner", self.assert_rejected().stderr)

    def test_matrix_uses_native_maven_wrappers_with_identical_provider_coverage(self):
        matrix = self.workflow.read_text().split("  packaged-clean-room:\n", 1)[1].split("  publish-release:\n", 1)[0]
        steps = re.split(r"^      - ", matrix, flags=re.MULTILINE)
        version = None
        provider_steps = {}
        for step in steps:
            if "actions/setup-java@" in step:
                version = re.search(r"java-version: '(\d+)'", step).group(1)
            if "-Dtest=" in step and "PROVIDER_ADMISSION_TESTS" in step:
                self.assertEqual(version, "21")
                step_id = re.search(r"^        id: (.+)$", step, re.MULTILINE).group(1)
                self.assertNotIn(step_id, provider_steps)
                provider_steps[step_id] = step
                self.assertNotIn("continue-on-error:", step)
            if "bun run package:" in step or "run-linux-desktop-evidence.sh package:" in step:
                self.assertEqual(set(provider_steps), {"provider-admission", "provider-admission-windows"})
                self.assertEqual(version, "17")
        self.assertEqual(set(provider_steps), {"provider-admission", "provider-admission-windows"})
        unix = provider_steps["provider-admission"]
        windows = provider_steps["provider-admission-windows"]
        self.assertIn("        if: runner.os != 'Windows'\n", unix)
        self.assertIn("        shell: bash\n", unix)
        self.assertIn("          ./mvnw -B -ntp -Pmanaged-product,desktop-product-providers -pl :longo-web -am test\n", unix)
        self.assertIn("        if: runner.os == 'Windows'\n", windows)
        self.assertIn("        shell: pwsh\n", windows)
        self.assertIn(r'          .\mvnw.cmd -B -ntp "-Pmanaged-product,desktop-product-providers" -pl :longo-web -am test' + "\n", windows)
        selector = re.search(r"^      PROVIDER_ADMISSION_TESTS: (.+)$", matrix, re.MULTILINE).group(1)
        self.assertIn('"-Dtest=$PROVIDER_ADMISSION_TESTS"', unix)
        self.assertIn('"-Dtest=$env:PROVIDER_ADMISSION_TESTS"', windows)
        self.assertEqual(selector, "ProductProviderRuntimeTest,ProductCredentialAppProtocolTest#"
            "unavailableLocalSandboxDoesNotCreateEmptyTasks+unavailableConfiguredOciRuntimeDoesNotCreateEmptyTasks+"
            "windowsPlanReadsWorkspaceWithoutCommandSandbox+windowsPlanRejectsForgedMutationWithoutCommandSandbox+"
            "planRunsReadWithoutASandboxAndRejectEffectsBeforeDispatch+customHostRunPolicyRejectsBeforeTaskAdmission+"
            "legacyProductHostPolicyHooksRequireMigrationBeforeAdmission")
        for step in (unix, windows):
            self.assertIn("-Dsurefire.failIfNoSpecifiedTests=false", step)
        report = next(step for step in steps if step.startswith("name: Preserve native Provider and task admission reports\n"))
        for step_id in provider_steps:
            for outcome in ("success", "failure"):
                self.assertIn(f"steps.{step_id}.outcome == '{outcome}'", report)
        self.assertIn("&& 'error' || 'warn'", report)
        started = next(step for step in steps if step.startswith("name: Record native admission evidence start\n"))
        required = next(step for step in steps if step.startswith("name: Require complete native Provider and task admission evidence\n"))
        for step in (started, required):
            self.assertNotIn("        if:", step)
            self.assertNotIn("continue-on-error:", step)
        self.assertIn("NATIVE_ADMISSION_STARTED_AT=$(python3", started)
        self.assertIn("python3 -B scripts/verify-durable-conformance.py", required)
        self.assertIn("--native-admission-platform '${{ runner.os }}'", required)
        self.assertIn('--reports-not-before "$NATIVE_ADMISSION_STARTED_AT"', required)
        self.assertIn("--output target/native-admission-evidence.json", required)
        for step in provider_steps.values():
            self.assertLess(steps.index(started), steps.index(step))
            self.assertLess(steps.index(step), steps.index(required))
        self.assertLess(steps.index(required), steps.index(report))
        for report_path in ("product/longo-web/target/surefire-reports/TEST-io.github.ohyusu.longo.web.ProductProviderRuntimeTest.xml",
                            "product/longo-product-host/target/surefire-reports/TEST-io.github.ohyusu.longo.producthost.ProductCredentialAppProtocolTest.xml",
                            "target/native-admission-evidence.json"):
            self.assertIn(report_path, report)
        self.assertIn("run-name: Desktop evidence / ${{ inputs.publish_installers && 'publish' || 'unsigned' }} / ${{ inputs.macos_runner }} / ${{ github.ref_name }}", self.workflow.read_text())

    def test_routine_windows_ci_checks_cold_native_maven_bootstrap(self):
        workflow = (ROOT / ".github/workflows/ci.yml").read_text()
        job = workflow.split("  desktop-windows-state:\n", 1)[1].split("\n  product-renderer:\n", 1)[0]
        self.assertIn("runs-on: windows-latest", job)
        self.assertIn("java-version: '21'", job)
        self.assertIn("name: Verify cold native Windows Maven bootstrap", job)
        self.assertIn("shell: pwsh", job)
        self.assertIn("MAVEN_USER_HOME: ${{ runner.temp }}/longo-native-maven-bootstrap", job)
        self.assertIn(r"run: .\mvnw.cmd -B -ntp --version", job)

    def test_unpacked_evidence_round_trip_keeps_native_layout(self):
        workflow = self.workflow.read_text()
        step = workflow.split("      - name: Archive the tested unpacked application\n", 1)[1].split("\n      - ", 1)[0]
        self.assertIn("        working-directory: product/clients/desktop/release\n", step)
        command = textwrap.dedent(step.split("        run: |\n", 1)[1])
        release = self.root / "release"
        release.mkdir()
        (release / "builder-debug.yml").write_text("outside the tested application")
        for os_name, arch, bundle in (("Linux", "X64", "linux-unpacked"),
                                      ("macOS", "ARM64", "mac-arm64/Longo Code.app"),
                                      ("Windows", "X64", "win-unpacked")):
            with self.subTest(platform=os_name):
                app = release / bundle
                app.mkdir(parents=True)
                launcher = app / "launch"
                launcher.write_text("#!/bin/sh\nexit 0\n")
                launcher.chmod(0o775)
                (app / "current").symlink_to("launch")
                env = dict(os.environ, RUNNER_OS=os_name, RUNNER_ARCH=arch)
                subprocess.run(["bash", "-e", "-o", "pipefail", "-c", command],
                               cwd=release, env=env, check=True)
                dest = self.root / os_name
                dest.mkdir()
                archive = self.root / f"longo-code-{os_name}-{arch}.tar.gz"
                subprocess.run(["tar", "-xzpf", str(archive), "-C", str(dest)], check=True)
                restored = dest / bundle
                self.assertEqual((restored / "launch").read_bytes(), launcher.read_bytes())
                self.assertEqual((restored / "launch").stat().st_mode, launcher.stat().st_mode)
                self.assertEqual(os.readlink(restored / "current"), "launch")
                self.assertFalse((dest / "builder-debug.yml").exists())
                subprocess.run([str(restored / "current")], check=True)
                launcher.unlink()
                (app / "current").unlink()
                app.rmdir()

    def test_linux_profile_is_scoped_and_cleaned_up_after_packaging(self):
        commands = self.root / "bin"
        commands.mkdir()
        for name, body in {
            "uname": 'echo "$TEST_ARCH"',
            "sudo": 'test "$1" = apparmor_parser || exit 98\ncat >"$TEST_ROOT/$2.profile"',
            "xvfb-run": ('test -s "$TEST_ROOT/--add.profile" && test ! -e "$TEST_ROOT/--remove.profile" || exit 97\n'
                         'echo "$*" >"$TEST_ROOT/display-arguments"\nexit "$TEST_EXIT"'),
        }.items():
            command = commands / name
            command.write_text("#!/bin/sh\n" + body + "\n")
            command.chmod(0o700)
        executable = ROOT / "scripts/run-linux-desktop-evidence.sh"
        cases = (("x86_64", "linux-unpacked", "package:dir", 19),
                 ("aarch64", "linux-arm64-unpacked", "package:linux", 0))
        for arch, directory, package, code in cases:
            with self.subTest(arch=arch, package=package):
                env = dict(os.environ, PATH=str(commands) + os.pathsep + os.environ["PATH"],
                           TEST_ROOT=str(self.root), TEST_ARCH=arch, TEST_EXIT=str(code))
                result = subprocess.run(["bash", str(executable), package], cwd=self.root,
                                        env=env, capture_output=True, text=True)
                self.assertEqual(result.returncode, code, result.stderr)
                profile = (self.root / "--add.profile").read_text()
                self.assertIn(f'"{self.root.resolve()}/release/{directory}/longo-code"', profile)
                self.assertIn("    userns,\n", profile)
                self.assertEqual((self.root / "--remove.profile").read_text(), profile)
                self.assertEqual((self.root / "display-arguments").read_text().strip(),
                                 f"--auto-servernum bun run {package}")
                for output in ("--add.profile", "--remove.profile", "display-arguments"):
                    (self.root / output).unlink()

    def test_managed_product_build_rejects_java_17(self):
        original = self.workflow.read_bytes()
        selected = b"          java-version: '21'"
        self.assertEqual(original.count(selected), 1)
        self.workflow.write_bytes(original.replace(selected, b"          java-version: '17'", 1))
        self.assertIn("Managed Product build JDK", self.assert_rejected().stderr)

    def test_publisher_requires_explicit_repository(self):
        original = self.workflow.read_bytes()
        selected = b"          GH_REPO: ${{ github.repository }}\n"
        self.assertEqual(original.count(selected), 1)
        self.workflow.write_bytes(original.replace(selected, b"", 1))
        self.assertIn("explicit publication repository", self.assert_rejected().stderr)

    def replace_in_job(self, name, old, new):
        original = (ROOT / WORKFLOW).read_text()
        section = re.search(r"^  " + re.escape(name) + r":\n.*?(?=^  [^ \n#]|\Z)",
                            original, re.MULTILINE | re.DOTALL)
        self.assertIsNotNone(section)
        body = section.group()
        self.assertEqual(body.count(old), 1)
        self.workflow.write_text(original[:section.start()] + body.replace(old, new) + original[section.end():])

    def test_each_job_requires_its_own_immutable_download(self):
        pin = "actions/download-artifact@3e5f45b2cfb9172054b4087a40e8e0b5a5461e7c"
        for name in ("terminal-distribution", "packaged-clean-room", "publish-release"):
            for replacement in ("actions/upload-artifact@v4", "actions/download-artifact@v8"):
                with self.subTest(job=name, replacement=replacement):
                    self.replace_in_job(name, pin, replacement)
                    self.assertIn(name, self.assert_rejected().stderr)

    def test_each_consumer_requires_the_paired_input_and_commit_verification(self):
        for name in ("terminal-distribution", "packaged-clean-room"):
            for selected, changed in (
                ("needs: paired-product", "needs: other"),
                ("needs.paired-product.outputs.upstream_artifact", "needs.other.outputs.artifact"),
                ('--compileflow-ref "$(cat integrations/compileflow/upstream.ref)"', '--compileflow-ref unverified'),
                ("python3 scripts/verify-paired-sources.py verify-upstream-transfer", "echo unverified"),
            ):
                with self.subTest(job=name, contract=selected):
                    self.replace_in_job(name, selected, changed)
                    self.assertIn(name, self.assert_rejected().stderr)

    def test_duplicate_download_in_one_job_cannot_substitute_for_another(self):
        pin = "actions/download-artifact@3e5f45b2cfb9172054b4087a40e8e0b5a5461e7c"
        self.replace_in_job("terminal-distribution", "      - uses: " + pin,
                            "      - uses: " + pin + "\n      - uses: " + pin)
        self.assertIn("terminal-distribution", self.assert_rejected().stderr)

    def test_provenance_check_must_run_unconditionally(self):
        command = "        run: >-\n          python3 scripts/verify-paired-sources.py"
        self.replace_in_job("packaged-clean-room", command, "        if: false\n" + command)
        self.assertIn("packaged-clean-room", self.assert_rejected().stderr)

    def test_publisher_requires_release_assets_from_packaged_desktop(self):
        self.replace_in_job("publish-release", "pattern: longo-code-release-*", "pattern: *")
        self.assertIn("publish-release", self.assert_rejected().stderr)

    def test_tag_push_cannot_start_signing(self):
        value = self.workflow.read_text()
        self.workflow.write_text(value.replace("  workflow_dispatch:", "  push:\n    tags: ['v*']\n  workflow_dispatch:", 1))
        self.assertIn("dispatch", self.assert_rejected().stderr)

    def test_signing_requires_explicit_opt_in(self):
        self.replace_in_job("packaged-clean-room",
                            "      - name: Prepare Apple notarization key\n        if: ",
                            "      - name: Prepare Apple notarization key\n        if: true || ")
        self.assertIn("notarization", self.assert_rejected().stderr)

    def test_publisher_requires_each_windows_installers_own_blockmap(self):
        step = self.workflow.read_text().split("      - name: Verify and checksum public assets\n", 1)[1]
        script = step.split("        run: |\n", 1)[1].split("\n      - ", 1)[0]
        assets = self.root / "release-assets"
        assets.mkdir()
        for name in ("latest-mac.yml", "latest.yml", "latest-linux.yml", "app.dmg",
                     "app.zip", "app.zip.blockmap", "app.AppImage", "app.deb",
                     "app.exe", "app.exe.blockmap", "app-arm64.exe"):
            (assets / name).write_text("fixture\n")

        blockmap = assets / "app-arm64.exe.blockmap"
        for state in ("missing", "empty", "symlink", "complete"):
            with self.subTest(state=state):
                blockmap.unlink(missing_ok=True)
                if state == "symlink":
                    blockmap.symlink_to("app.exe.blockmap")
                elif state != "missing":
                    blockmap.write_bytes(b"arm64 map" if state == "complete" else b"")
                checked = subprocess.run(["bash", "-c", script], cwd=self.root,
                                         text=True, capture_output=True)
                if state == "complete":
                    self.assertEqual(checked.returncode, 0, checked.stderr)
                    self.assertIn("app-arm64.exe.blockmap", (assets / "SHA256SUMS").read_text())
                else:
                    self.assertNotEqual(checked.returncode, 0, checked.stdout)
                    self.assertIn("app-arm64.exe.blockmap", checked.stderr)
                    self.assertFalse((assets / "SHA256SUMS").exists())

    def test_release_upload_cannot_replace_existing_assets(self):
        self.replace_in_job("publish-release", "gh release upload ", "gh release upload --clobber ")
        self.assertIn("publish-release", self.assert_rejected().stderr)

    def test_release_target_must_match_checkout_and_existing_tag(self):
        repository = self.root / "checkout"
        repository.mkdir()
        package = repository / "product/clients/desktop/package.json"
        package.parent.mkdir(parents=True)
        package.write_text('{"version":"1.0.0"}')
        (repository / "pom.xml").write_text(
            '<project xmlns="http://maven.apache.org/POM/4.0.0"><version>1.0.0</version></project>')
        gh = self.root / "gh"
        gh.write_text('#!/bin/sh\n[ "$1 $2" = "release view" ] && printf "%s\\n" "$TEST_RELEASE"\n')
        gh.chmod(0o700)
        env = dict(os.environ, PATH=str(self.root) + os.pathsep + os.environ["PATH"],
                   GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1",
                   GITHUB_REF_TYPE="tag", GITHUB_REF_NAME="v1.0.0",
                   GITHUB_REPOSITORY="example/product", TEST_RELEASE="v1.0.0")

        def git(*args):
            return subprocess.check_output(
                ["git", "-c", "user.name=Example", "-c", "user.email=author@example.invalid", *args],
                cwd=repository, env=env, text=True).strip()

        def verify(**overrides):
            return subprocess.run(["sh", str(ROOT / "scripts/check-desktop-release-target.sh")],
                                  cwd=repository, env=dict(env, **overrides),
                                  capture_output=True, text=True)

        git("init", "-q")
        git("add", ".")
        git("commit", "-qm", "Initial version")
        env["GITHUB_SHA"] = git("rev-parse", "HEAD")
        git("tag", "-a", "v1.0.0", "-m", "Release")
        git("remote", "add", "origin", str(repository))
        self.assertEqual(verify().returncode, 0)
        for changes in ({"GITHUB_REF_TYPE": "branch"}, {"GITHUB_REF_NAME": "v2.0.0"},
                        {"TEST_RELEASE": ""}, {"GITHUB_SHA": "unknown"}):
            with self.subTest(changes=changes):
                self.assertNotEqual(verify(**changes).returncode, 0)
        git("commit", "--allow-empty", "-qm", "Next version")
        git("tag", "-f", "v1.0.0")
        git("checkout", "-q", env["GITHUB_SHA"])
        self.assertNotEqual(verify().returncode, 0)

    def test_missing_required_line_is_rejected(self):
        original = self.workflow.read_bytes()
        self.assertEqual(original.count(TRIGGER), 1)
        self.workflow.write_bytes(original.replace(TRIGGER, b"", 1))
        result = self.assert_rejected()
        self.assertIn("exactly one installer dispatch input", result.stderr)

    def test_duplicate_required_line_is_rejected(self):
        original = self.workflow.read_bytes()
        self.assertEqual(original.count(TRIGGER), 1)
        self.workflow.write_bytes(original + TRIGGER)
        result = self.assert_rejected()
        self.assertIn("exactly one installer dispatch input", result.stderr)

    def test_missing_workflow_is_rejected(self):
        self.workflow.unlink()
        result = self.assert_rejected()
        self.assertIn("Desktop platform workflow is missing:", result.stderr)

    def test_empty_workflow_is_rejected(self):
        self.workflow.write_bytes(b"")
        result = self.assert_rejected()
        self.assertIn("Desktop platform workflow is missing:", result.stderr)

    def test_unreadable_workflow_is_rejected(self):
        self.assertGreater(self.workflow.stat().st_size, 0)
        self.workflow.chmod(0)
        try:
            with self.assertRaises(PermissionError, msg="Fixture requires a real input read denial"):
                self.workflow.read_bytes()
            self.permission_denial_observed = True
            self.assert_rejected()
        finally:
            self.workflow.chmod(0o600)


if __name__ == "__main__":
    unittest.main(verbosity=2)
