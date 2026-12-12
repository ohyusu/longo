"""Real package-verifier entry point with inert tool boundaries; no SDK build, network or service."""
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
VERIFIER = Path(os.environ.get("LONGO_SDK_PACKAGE_VERIFIER", str(ROOT / "scripts/verify-typescript-package.py")))
EXPORTS = [".", "./approval-evidence", "./approval-inspection", "./artifact-viewer",
           "./client", "./delivery-evidence", "./platform", "./projection", "./prompt"]


class PackageSourceMembershipTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="longo-sdk-source-membership-")
        self.addCleanup(temporary.cleanup)
        self.base = Path(temporary.name).resolve()
        self.repository = self.base / "repository"
        self.client = self.repository / "product/clients/typescript"
        self.generated = self.repository / "product/clients/protocol/generated"
        self.output = self.base / "evidence"
        self.source = self.client / "src/original.ts"
        self.source.parent.mkdir(parents=True)
        self.generated.mkdir(parents=True)
        self.source.write_text("export const original = 1;\n")
        (self.generated / "protocol.ts").write_text("export const protocol = 1;\n")
        for name in ("package.json", "bun.lock", "tsconfig.json", "tsconfig.build.json", "README.md", "README.zh.md"):
            (self.client / name).write_text("{}\n")
        script = self.repository / "scripts/verify-typescript-package.py"
        script.parent.mkdir()
        shutil.copyfile(VERIFIER, script)
        fixture = script.parent / "typescript-package-consumer-src"
        fixture.mkdir()
        for name in ("consumer.ts", "browser.ts", "import-smoke.mjs", "tsconfig.json"):
            (fixture / name).write_text("// inert tool-boundary fixture\n")
        spec = importlib.util.spec_from_file_location("sdk_package_fixture", script)
        self.verifier = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.verifier)
        self.tool_calls = []
        self.mutation = lambda: None
        self.mutate_installed = lambda path: None
        self.addCleanup(os.umask, os.umask(0o077))

    def tool(self, command, **kwargs):
        self.tool_calls.append(list(command))
        stdout = ""
        if command == ["npx", "--yes", "bun@1.3.14", "--version"]:
            stdout = "1.3.14\n"
        elif command == ["npx", "--yes", "bun@1.3.14", "run", "build"]:
            self.mutation()
        elif command[:2] == ["npm", "pack"]:
            archive = self.output / "inert-sdk.tgz"
            archive.write_bytes(b"inert package boundary, not a built SDK")
            stdout = json.dumps([{"filename": archive.name, "integrity": "fixture-only"}])
        elif command[:2] == ["npm", "install"]:
            installed = Path(kwargs["cwd"]) / "node_modules/@ohyusu/longo-app-client"
            (installed / "dist").mkdir(parents=True)
            (installed / "dist/entry.js").write_text("export {};\n")
            (installed / "dist/entry.d.ts").write_text("export {};\n")
            package = {"exports": {name: {"types": "./dist/entry.d.ts", "import": "./dist/entry.js"}
                                   for name in EXPORTS}, "dependencies": {"@types/node": "26.2.0"}}
            (installed / "package.json").write_text(json.dumps(package))
            for name in ("README.md", "README.zh.md"):
                shutil.copyfile(self.client / name, installed / name)
            self.mutate_installed(installed)
        elif command[:2] == ["npm", "ls"]:
            stdout = "{}"
        elif command == ["node", "--version"]:
            stdout = "v0-fixture\n"
        elif (command[:2] == ["npx", "--yes"] and command[3:] == ["import-smoke.mjs"]
              or command[:4] == ["npx", "--yes", "bun@1.3.14", "build"]
              or command[0] == "node" and (command[1] == "import-smoke.mjs"
                  or command[1].endswith("/node_modules/typescript/bin/tsc"))):
            pass
        else:
            raise AssertionError("Unexpected tool boundary: " + repr(command))
        return SimpleNamespace(returncode=0, stdout=stdout, stderr="")

    def invoke(self):
        failure = None
        with patch.object(sys, "argv", [str(VERIFIER), "--output", str(self.output), "--offline"]), \
                patch.object(self.verifier.subprocess, "run", side_effect=self.tool), \
                contextlib.redirect_stdout(io.StringIO()):
            try:
                self.verifier.main()
            except Exception as caught:
                failure = caught
        report = self.output / "result.json"
        self.assertTrue(report.is_file(), "source drift must retain the verifier's failure evidence")
        return failure, json.loads(report.read_text())

    def assert_drift(self, changed):
        failure, report = self.invoke()
        self.assertFalse(report["passed"], "a changed source set must not receive a clean package qualification")
        self.assertIsInstance(failure, RuntimeError)
        self.assertEqual(sorted(changed), report["sourceChanged"])
        return report

    def test_unchanged_inputs_keep_the_existing_positive_path(self):
        failure, report = self.invoke()
        self.assertIsNone(failure)
        self.assertTrue(report["passed"])
        self.assertEqual([], report["sourceChanged"])
        self.assertEqual(report["sourcesBefore"], report["sourcesAfter"])
        self.assertTrue(self.tool_calls)

    def test_new_sdk_source_is_in_the_after_snapshot_and_rejects_success(self):
        added = self.client / "src/added.ts"
        self.mutation = lambda: added.write_text("export const added = 2;\n")
        name = added.relative_to(self.repository).as_posix()
        report = self.assert_drift([name])
        self.assertNotIn(name, report["sourcesBefore"])
        self.assertIn(name, report["sourcesAfter"])

    def test_new_generated_protocol_source_rejects_success(self):
        added = self.generated / "added.ts"
        self.mutation = lambda: added.write_text("export const added = 2;\n")
        self.assert_drift([added.relative_to(self.repository).as_posix()])

    def test_removed_source_retains_a_failed_report(self):
        self.mutation = self.source.unlink
        name = self.source.relative_to(self.repository).as_posix()
        report = self.assert_drift([name])
        self.assertIn(name, report["sourcesBefore"])
        self.assertNotIn(name, report["sourcesAfter"])

    def test_removed_fixed_input_retains_a_failed_report(self):
        source = self.client / "tsconfig.build.json"
        self.mutation = source.unlink
        self.assert_drift([source.relative_to(self.repository).as_posix()])

    def test_localized_readme_is_a_fingerprinted_input(self):
        translated = self.client / "README.zh.md"
        self.mutation = lambda: translated.write_text("# Changed\n")
        self.assert_drift([translated.relative_to(self.repository).as_posix()])

    def test_missing_localized_readme_in_package_is_rejected(self):
        self.mutate_installed = lambda installed: (installed / "README.zh.md").unlink()
        failure, report = self.invoke()
        self.assertFalse(report["passed"])
        self.assertIsInstance(failure, RuntimeError)
        self.assertIn("Installed SDK README differs from source: README.zh.md", str(failure))

    def test_existing_content_change_still_rejects_success(self):
        self.mutation = lambda: self.source.write_text("export const original = 2;\n")
        self.assert_drift([self.source.relative_to(self.repository).as_posix()])


if __name__ == "__main__":
    unittest.main(verbosity=2)
