"""Exercise the dependency scan CLI in isolated Git checkouts with a fake Docker CLI."""

import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest


HELPER = Path(__file__).resolve().parents[1] / "scan-dependencies.py"

LOCKS = (
    "product/clients/desktop/bun.lock",
    "product/clients/terminal/bun.lock",
    "product/clients/typescript/bun.lock",
    "product/clients/web/bun.lock",
    "examples/mcp-standalone/peer/package-lock.json",
    "testing/conformance/longo-mcp-conformance/src/test/mcp-peer/package-lock.json",
)

FAKE_DOCKER = r'''#!/usr/bin/env python3
import json
import os
from pathlib import Path
import sys

args = sys.argv[1:]
behavior = json.loads(Path(os.environ["OSV_TEST_BEHAVIOR"]).read_text())
entrypoint = args[args.index("--entrypoint") + 1]
with Path(os.environ["OSV_TEST_CALLS"]).open("a") as calls:
    calls.write(json.dumps({"entrypoint": entrypoint, "argv": args}) + "\n")

def option(prefix):
    return next(value[len(prefix):] for value in args if value.startswith(prefix))

def package(ecosystem="npm", name="example", version="1.0.0"):
    return {"package": {"ecosystem": ecosystem, "name": name, "version": version}}

if entrypoint == "/root/osv-scanner":
    paths = [value[len("--lockfile="):] for value in args
             if value.startswith("--lockfile=")]
    groups = []
    for path in paths:
        if path == behavior.get("omit_source"):
            continue
        is_bom = path.endswith("/bom.json")
        group = {"source": {"path": "/workspace/" + path,
                            "type": "sbom" if is_bom else "lockfile"},
                 "packages": [package("Maven", "example:core") if is_bom else package()]}
        if behavior.get("invalid_package"):
            group["packages"] = [behavior["invalid_package"]]
        if path == behavior.get("empty_source"):
            group["packages"] = []
        groups.append(group)
        if is_bom and behavior.get("split_bom"):
            groups.append({"source": {"path": "/workspace/" + path + ":src/Library.java",
                                      "type": "sbom"},
                           "packages": [package("Maven", "example:second", "2.0.0")]})
        if path == behavior.get("duplicate_source"):
            groups.append(group)
    if behavior.get("extra_source"):
        groups.append({"source": {"path": behavior["extra_source"], "type": "lockfile"},
                       "packages": [package()]})
    target = Path(option("--output-file="))
    mode = behavior.get("scanner_report", "valid")
    if mode != "missing":
        target.write_text({"empty": "", "malformed": "{", "empty-results": '{"results": []}',
                           "wrong-schema": '{"results": {}}'}.get(mode, json.dumps({"results": groups})))
    if behavior.get("mutate_input"):
        with Path(behavior["mutate_input"]).open("a") as stream:
            stream.write("changed during scan\n")
    print("controlled scanner stdout")
    print("controlled scanner stderr", file=sys.stderr)
    sys.exit(behavior.get("scanner_exit", 0))
elif entrypoint == "/root/osv-reporter":
    target = Path(option("--output-files=sarif:"))
    mode = behavior.get("reporter_report", "valid")
    if mode != "missing":
        value = {"version": "2.1.0", "runs": [{"tool": {"driver": {"name": "osv-scanner"}},
                                                "results": []}]}
        target.write_text("{" if mode == "malformed" else json.dumps(value))
    print("controlled reporter stdout")
    sys.exit(behavior.get("reporter_exit", 0))
raise SystemExit("Unexpected Docker entrypoint: " + entrypoint)
'''


class Checkout:
    def __init__(self, locks=LOCKS, behavior=None):
        self.temporary = tempfile.TemporaryDirectory(prefix="dependency scan test ")
        self.root = Path(self.temporary.name) / "checkout"
        self.root.mkdir()
        self.script = self.root / "scripts/scan-dependencies.py"
        self.script.parent.mkdir()
        shutil.copyfile(HELPER, self.script)
        self.output = self.root / "target/dependency-scan"
        self.bom = self.root / "target/sdk-bom/longo-0.1.0-bom.json"
        self.bom.parent.mkdir(parents=True)
        self.bom.write_text(json.dumps({
            "bomFormat": "CycloneDX", "specVersion": "1.6",
            "components": [{"type": "library", "group": "example", "name": "core",
                            "version": "1.0.0", "purl": "pkg:maven/example/core@1.0.0"}],
        }))
        self.behavior = self.root / "docker-behavior.json"
        self.behavior.write_text(json.dumps(behavior or {}))
        self.calls_file = self.root / "docker-calls.jsonl"
        binary = self.root / "test-bin/docker"
        binary.parent.mkdir()
        binary.write_text(FAKE_DOCKER)
        binary.chmod(0o755)
        self.env = {**os.environ, "PATH": str(binary.parent) + os.pathsep + os.environ["PATH"],
                    "OSV_TEST_BEHAVIOR": str(self.behavior), "OSV_TEST_CALLS": str(self.calls_file)}
        self.git("init", "--quiet")
        for path in locks:
            self.add_lock(path)
        self.git("-c", "user.name=Dependency gate test", "-c", "user.email=gate@example.invalid",
                 "-c", "commit.gpgsign=false", "commit", "--quiet", "--allow-empty", "-m", "fixture")

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.temporary.cleanup()

    def git(self, *args):
        return subprocess.run(["git", *args], cwd=self.root, env=self.env, check=True,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True).stdout

    def add_lock(self, path, tracked=True):
        file = self.root / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text('{"lockfileVersion": 1, "packages": {}}\n')
        if tracked:
            self.git("add", "--", path)

    def configure(self, **values):
        data = json.loads(self.behavior.read_text())
        data.update(values)
        self.behavior.write_text(json.dumps(data))

    def cli(self, *args):
        return subprocess.run([sys.executable, str(self.script), *args], cwd=self.root,
                              env=self.env, capture_output=True, text=True, timeout=15)

    def scan(self, javascript=True, offline=False):
        args = ["scan", "--sbom", "target/sdk-bom/*-bom.json"]
        if javascript:
            args.append("--javascript")
        if offline:
            args.append("--offline")
        return self.cli(*args)

    def receipt(self):
        return json.loads((self.output / "scan.json").read_text())

    def calls(self):
        return [json.loads(line) for line in self.calls_file.read_text().splitlines()] \
            if self.calls_file.exists() else []


class DependencyScanCLITest(unittest.TestCase):
    def assert_ok(self, result):
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def assert_scan_failed(self, checkout, result, raw=None):
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        receipt = checkout.receipt()
        self.assertFalse(receipt["complete"], receipt)
        if raw is not None:
            self.assertEqual(receipt["scannerExitCode"], raw)
            self.assertEqual((checkout.output / "scanner.exit-code").read_text(), str(raw) + "\n")

    def test_real_git_discovery_keeps_same_basename_inputs_and_ignores_untracked_locks(self):
        with Checkout(behavior={"split_bom": True}) as checkout:
            added = "additional/client with spaces/yarn.lock"
            checkout.add_lock(added)
            checkout.add_lock("generated/package-lock.json", tracked=False)
            self.assert_ok(checkout.scan())
            receipt = checkout.receipt()
            expected = {"target/dependency-scan/bom.json", *LOCKS, added}
            self.assertEqual({item["path"] for item in receipt["inputs"]}, expected)
            self.assertEqual(set(receipt["packageOccurrencesByInput"]), expected)
            self.assertEqual(receipt["packageOccurrencesByInput"]["target/dependency-scan/bom.json"], 2)
            self.assertEqual((checkout.output / "bom.json").read_bytes(), checkout.bom.read_bytes())
            call = checkout.calls()[0]
            self.assertEqual(call["entrypoint"], "/root/osv-scanner")
            self.assertEqual({arg[len("--lockfile="):] for arg in call["argv"]
                              if arg.startswith("--lockfile=")}, expected)
            self.assertIn("--all-packages", call["argv"])
            self.assertIn("--format=json", call["argv"])
            self.assertNotIn("--recursive", call["argv"])
            self.assertNotIn("./", call["argv"])
            self.assertRegex(receipt["scannerImage"], r"@sha256:[0-9a-f]{64}$")
            before = (checkout.output / "scan.json").read_bytes()
            self.assert_ok(checkout.cli("report"))
            self.assertEqual((checkout.output / "scan.json").read_bytes(), before)
            self.assertTrue((checkout.output / "results.sarif").is_file())

    def test_bom_only_offline_scan_does_not_discover_javascript(self):
        with Checkout() as checkout:
            self.assert_ok(checkout.scan(javascript=False, offline=True))
            self.assertEqual(len(checkout.receipt()["inputs"]), 1)
            args = checkout.calls()[0]["argv"]
            self.assertIn("--offline", args)
            self.assertIn("--download-offline-databases", args)

    def test_error_exit_codes_stay_failed_even_with_complete_package_reports(self):
        for raw in (127, 128, 129, 130):
            with self.subTest(raw=raw), Checkout(behavior={"scanner_exit": raw}) as checkout:
                result = checkout.scan()
                self.assertEqual(result.returncode, raw, result.stderr)
                self.assert_scan_failed(checkout, result, raw)
                before = (checkout.output / "scan.json").read_bytes()
                report = checkout.cli("report")
                self.assertNotEqual(report.returncode, 0)
                self.assertEqual(len(checkout.calls()), 1, "Incomplete scans must not publish SARIF")
                self.assertEqual((checkout.output / "scan.json").read_bytes(), before)
                self.assertFalse((checkout.output / "results.sarif").exists())
                self.assertIn("controlled scanner stderr", (checkout.output / "scanner.stderr.log").read_text())

    def test_vulnerability_exit_remains_one_when_reporter_succeeds(self):
        with Checkout(behavior={"scanner_exit": 1, "reporter_exit": 0}) as checkout:
            result = checkout.scan()
            self.assertEqual(result.returncode, 1, result.stderr)
            self.assertTrue(checkout.receipt()["complete"])
            before = (checkout.output / "scan.json").read_bytes()
            self.assert_ok(checkout.cli("report"))
            self.assertEqual((checkout.output / "scan.json").read_bytes(), before)
            self.assertEqual((checkout.output / "scanner.exit-code").read_text(), "1\n")
            self.assertEqual([call["entrypoint"] for call in checkout.calls()],
                             ["/root/osv-scanner", "/root/osv-reporter"])

    def test_zero_without_a_valid_nonempty_report_fails(self):
        for mode in ("missing", "empty", "malformed", "empty-results", "wrong-schema"):
            with self.subTest(mode=mode), Checkout(behavior={"scanner_report": mode}) as checkout:
                self.assert_scan_failed(checkout, checkout.scan(), 0)

    def test_missing_same_basename_source_cannot_be_replaced_by_duplicate_groups(self):
        with Checkout(behavior={"omit_source": "product/clients/web/bun.lock",
                                "duplicate_source": "product/clients/terminal/bun.lock"}) as checkout:
            self.assert_scan_failed(checkout, checkout.scan(), 0)
            self.assertIn("product/clients/web/bun.lock", checkout.receipt()["error"])

    def test_empty_or_unexpected_source_groups_fail(self):
        variants = ({"empty_source": LOCKS[0]},
                    {"extra_source": "/workspace/product/clients/web/bun.lock.unexpected"})
        for variant in variants:
            with self.subTest(variant=variant), Checkout(behavior=variant) as checkout:
                self.assert_scan_failed(checkout, checkout.scan(), 0)

    def test_nonempty_groups_without_valid_package_records_are_not_coverage(self):
        for package in ("not a package", {"unexpected": True},
                        {"package": {"ecosystem": "npm", "name": "", "version": ""}}):
            with self.subTest(package=package), Checkout(behavior={"invalid_package": package}) as checkout:
                self.assert_scan_failed(checkout, checkout.scan(), 0)

    def test_no_tracked_locks_or_missing_tracked_lock_fails_before_docker(self):
        with Checkout(locks=()) as checkout:
            self.assert_scan_failed(checkout, checkout.scan())
            self.assertEqual(checkout.calls(), [])
        with Checkout() as checkout:
            (checkout.root / LOCKS[0]).unlink()
            self.assert_scan_failed(checkout, checkout.scan())
            self.assertEqual(checkout.calls(), [])

    def test_bom_selection_must_be_unique_and_nonempty(self):
        for mode in ("missing", "multiple", "empty-components"):
            with self.subTest(mode=mode), Checkout() as checkout:
                if mode == "missing":
                    checkout.bom.unlink()
                elif mode == "multiple":
                    shutil.copyfile(checkout.bom, checkout.bom.with_name("second-bom.json"))
                else:
                    value = json.loads(checkout.bom.read_text())
                    value["components"] = []
                    checkout.bom.write_text(json.dumps(value))
                self.assert_scan_failed(checkout, checkout.scan())
                self.assertEqual(checkout.calls(), [])

    def test_existing_output_cannot_supply_a_stale_scanner_report(self):
        with Checkout() as checkout:
            self.assert_ok(checkout.scan())
            receipt = (checkout.output / "scan.json").read_bytes()
            checkout.configure(scanner_report="missing")
            self.assertNotEqual(checkout.scan().returncode, 0)
            self.assertEqual(len(checkout.calls()), 1)
            self.assertEqual((checkout.output / "scan.json").read_bytes(), receipt)

    def test_input_mutation_during_scan_invalidates_success(self):
        with Checkout(behavior={"mutate_input": LOCKS[0]}) as checkout:
            self.assert_scan_failed(checkout, checkout.scan(), 0)
            self.assertIn("changed while scanning", checkout.receipt()["error"])

    def test_report_rejects_changed_scanner_bytes(self):
        with Checkout() as checkout:
            self.assert_ok(checkout.scan())
            result = checkout.output / "results.json"
            expected = hashlib.sha256(result.read_bytes()).hexdigest()
            self.assertEqual(checkout.receipt()["result"]["sha256"], expected)
            with result.open("a") as stream:
                stream.write("\n")
            self.assertNotEqual(checkout.cli("report").returncode, 0)
            self.assertEqual(len(checkout.calls()), 1)

    def test_successful_reporter_must_emit_a_fresh_valid_sarif(self):
        for mode in ("missing", "malformed", "stale"):
            with self.subTest(mode=mode), Checkout() as checkout:
                self.assert_ok(checkout.scan())
                if mode == "stale":
                    self.assert_ok(checkout.cli("report"))
                checkout.configure(reporter_report="missing" if mode == "stale" else mode)
                self.assertNotEqual(checkout.cli("report").returncode, 0)

    def test_reporter_failure_preserves_its_exit_and_the_scanner_receipt(self):
        with Checkout(behavior={"reporter_exit": 127}) as checkout:
            self.assert_ok(checkout.scan())
            before = (checkout.output / "scan.json").read_bytes()
            result = checkout.cli("report")
            self.assertEqual(result.returncode, 127, result.stderr)
            self.assertEqual((checkout.output / "reporter.exit-code").read_text(), "127\n")
            self.assertEqual((checkout.output / "scan.json").read_bytes(), before)


if __name__ == "__main__":
    unittest.main()
