"""Offline contracts for the Desktop workflow verifier's exact-once and input-I/O boundary."""
from pathlib import Path
import os
import re
import subprocess
import tempfile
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

    def action_pin(self, action):
        pins = set(re.findall(re.escape(action) + r"@[0-9a-f]{40}(?=\s|$)",
                              (ROOT / WORKFLOW).read_text()))
        self.assertEqual(len(pins), 1)
        return pins.pop()

    def test_reviewed_action_revisions_can_advance_without_editing_the_gate(self):
        original = self.workflow.read_text()
        for action in ("actions/download-artifact", "actions/attest"):
            pin = self.action_pin(action)
            replacement = action + "@" + "f" * 40
            self.assertNotEqual(pin, replacement)
            original = original.replace(pin, replacement)
        self.workflow.write_text(original)
        result = self.run_gate()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_download_consumers_cannot_use_different_revisions(self):
        pin = self.action_pin("actions/download-artifact")
        self.replace_in_job("packaged-clean-room", pin, "actions/download-artifact@" + "f" * 40)
        self.assertIn("packaged-clean-room", self.assert_rejected().stderr)

    def test_publisher_requires_pinned_provenance_with_correct_subject(self):
        pin = self.action_pin("actions/attest")
        for replacement in ("actions/attest@v4", "actions/other@" + "f" * 40):
            with self.subTest(replacement=replacement):
                self.replace_in_job("publish-release", pin, replacement)
                self.assertIn("publish-release", self.assert_rejected().stderr)
        self.replace_in_job("publish-release", "subject-path: release-assets/*", "subject-path: unrelated/*")
        self.assertIn("publish-release", self.assert_rejected().stderr)
        for bypass in ("if: false", "continue-on-error: true"):
            with self.subTest(bypass=bypass):
                self.replace_in_job("publish-release", "        uses: " + pin,
                                    "        " + bypass + "\n        uses: " + pin)
                self.assertIn("publish-release", self.assert_rejected().stderr)

    def test_each_job_requires_its_own_immutable_download(self):
        pin = self.action_pin("actions/download-artifact")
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
        pin = self.action_pin("actions/download-artifact")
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
