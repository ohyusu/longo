"""Paired build evidence must retain dirty sources and reject stale or foreign inputs."""

import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET


SPEC = importlib.util.spec_from_file_location(
    "paired_source_evidence", Path(__file__).with_name("verify-paired-sources.py"))
PAIR = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PAIR)


class UpstreamRevisionTest(unittest.TestCase):
    def test_checkout_and_explicit_candidate_revisions(self):
        script = Path(PAIR.__file__).resolve()
        pin = (script.parents[1] / "integrations/compileflow/upstream.ref").read_text(encoding="ascii")
        self.assertRegex(pin, r"^[0-9a-f]{40}\n\Z")
        with tempfile.TemporaryDirectory() as directory:
            def select(*args):
                return subprocess.run([sys.executable, str(script), "upstream-ref", *args],
                                      cwd=directory, capture_output=True, text=True, check=False)
            for args, expected in [((), pin), (("--candidate", ""), pin),
                                   (("--candidate", "f" * 40), "f" * 40 + "\n")]:
                result = select(*args)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(result.stdout, expected)
            for unpinned in ("main", "deadbee", "f" * 40 + "\nother=value"):
                with self.subTest(unpinned=unpinned):
                    self.assertNotEqual(select("--candidate", unpinned).returncode, 0)


class PairedSourcesTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.base = Path(directory.name).resolve()
        self.root, self.upstream = self.base / "agent", self.base / "compileflow"
        for root in (self.root, self.upstream):
            root.mkdir()
            self.git(root, "init", "-q")
            (root / ".gitignore").write_text("target/\n__pycache__/\n")
            (root / "source.java").write_text("committed source\n")
            (root / "deleted.java").write_text("will be deleted\n")
            if root == self.upstream:
                for name in PAIR.REQUIRED:
                    (root / name).mkdir()
                    (root / name / "pom.xml").write_text("<project>fixture " + name + "</project>")
            self.git(root, "add", ".")
            self.git(root, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                     "commit", "-qm", "fixture")
            (root / "source.java").write_text("dirty source\n")
            (root / "new.java").write_text("untracked source\n")
            (root / "deleted.java").unlink()
        self.repository = self.base / "m2"
        self.manifest = self.base / "pair.json"
        self.output = self.base / "verified.json"

    @staticmethod
    def git(root, *args):
        subprocess.run(["git", "-C", str(root), *args], check=True, capture_output=True)

    def clean_upstream(self):
        self.git(self.upstream, "restore", "--source=HEAD", "--staged", "--worktree", ".")
        (self.upstream / "new.java").unlink()

    def capture(self):
        return PAIR.capture(self.root, self.upstream, self.repository, self.manifest)

    def install(self):
        for name in PAIR.REQUIRED:
            jar = self.repository / PAIR.GROUP / name / PAIR.VERSION / f"{name}-{PAIR.VERSION}.jar"
            jar.parent.mkdir(parents=True, exist_ok=True)
            jar.write_bytes(("built fixture " + name).encode())
            shutil.copy2(self.upstream / name / "pom.xml", jar.with_suffix(".pom"))

    def bind(self):
        self.capture()
        self.install()
        return PAIR.bind(self.manifest)

    def evidence(self, evidence_name="durable"):
        bound = PAIR.load(self.manifest)
        schema = "compileflow-agent-durable-conformance/v1"
        directory, required = PAIR.REPORT_LOCATIONS[schema]
        reports, paths = [], []
        for class_name, methods in required.items():
            report = self.root / PAIR.report_directory(schema, class_name) / f"TEST-{class_name}.xml"
            report.parent.mkdir(parents=True, exist_ok=True)
            suite = ET.Element("testsuite", name=class_name, tests=str(sum(methods.values())),
                               errors="0", failures="0", skipped="0")
            properties = ET.SubElement(suite, "properties")
            if class_name == PAIR.DURABLE.SESSION_CLASS:
                for name, value in {
                    "longo.test.postgres.allowClean": "true",
                    "longo.test.postgres.url": "jdbc:postgresql://localhost:5432/session",
                    "longo.test.postgres.database": "session",
                }.items():
                    ET.SubElement(properties, "property", name=name, value=value)
            else:
                ET.SubElement(properties, "property", name="java.class.path",
                              value=os.pathsep.join(str(PAIR.artifact_path(self.repository, name))
                                                    for name in sorted(bound["upstreamArtifacts"])))
            names = []
            for method, count in methods.items():
                for index in range(1, count + 1):
                    name = method if count == 1 else f"{method}(Mode)[{index}]"
                    names.append(name)
                    ET.SubElement(suite, "testcase", classname=class_name, name=name)
            ET.ElementTree(suite).write(report)
            reports.append({"class": class_name, "tests": len(names), "passedCases": sorted(names),
                            "xmlSha256": PAIR.digest(report)})
            paths.append(report)
        result = {"schema": schema, "tests": sum(report["tests"] for report in reports),
                  "failures": 0, "errors": 0, "skipped": 0,
                  "upstreamArtifacts": bound["upstreamArtifacts"], "reports": reports}
        shared = sum(report["tests"] for report in reports
                     if report["class"] in PAIR.DURABLE.SHARED_REQUEST_REQUIRED)
        result.update(sharedRequestTests=shared, databaseTests=result["tests"] - shared)
        evidence = self.base / (evidence_name + ".json")
        evidence.write_text(json.dumps(result))
        return evidence, paths[0]

    def test_round_trip_includes_dirty_untracked_and_deleted_source_state(self):
        bound = self.bind()
        files = bound["root"]["files"]
        self.assertEqual(files["source.java"]["sha256"], PAIR.sha256(b"dirty source\n"))
        self.assertEqual(files["new.java"]["sha256"], PAIR.sha256(b"untracked source\n"))
        self.assertNotIn("deleted.java", files)
        self.assertFalse(bound["upstream"]["matchesCommitTree"])
        first, _ = self.evidence()
        second, _ = self.evidence("second")
        result = PAIR.verify(self.manifest, [first, second], self.output)
        self.assertEqual(result["phase"], "verified")
        self.assertEqual(len(result["upstreamArtifacts"]), 4)
        self.assertEqual(len(result["evidence"]), 2)
        self.assertEqual(result["root"], bound["root"])
        self.assertEqual(PAIR.load(self.manifest)["phase"], "bound")

    def test_dirty_upstream_can_be_qualified_locally_but_cannot_claim_its_head_as_exported_bytes(self):
        bound = self.bind()
        evidence, _ = self.evidence()
        verified = PAIR.verify(self.manifest, [evidence], self.output)
        self.assertEqual(verified["upstream"]["head"], bound["upstream"]["head"])
        transfer = self.base / "transfer"
        with self.assertRaisesRegex(ValueError, "exact upstream commit tree"):
            PAIR.export_upstream(self.output, transfer, bound["upstream"]["head"])
        self.assertFalse(transfer.exists())

    def test_commit_tree_is_verified_from_bytes_even_when_git_status_hides_a_change(self):
        self.clean_upstream()
        self.git(self.upstream, "update-index", "--assume-unchanged", "source.java")
        (self.upstream / "source.java").write_text("different bytes hidden from status\n")
        self.assertEqual(PAIR.git(self.upstream, "status", "--porcelain"), b"")
        self.assertFalse(self.capture()["upstream"]["matchesCommitTree"])

    def test_committed_crlf_checkout_rule_preserves_pin_without_admitting_other_changes(self):
        self.clean_upstream()
        attributes = self.upstream / ".gitattributes"
        command = self.upstream / "launch.cmd"
        attributes.write_text("*.cmd text eol=crlf\n")
        raw = b"x" * (1024 * 1024 - 1) + b"\nnext\n"
        command.write_bytes(raw)
        self.git(self.upstream, "add", ".gitattributes", "launch.cmd")
        self.git(self.upstream, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                 "commit", "-qm", "explicit checkout conversion")
        original = PAIR.git(self.upstream, "show", "HEAD:launch.cmd")
        checkout = original.replace(b"\r\n", b"\n").replace(b"\n", b"\r\n")
        command.write_bytes(checkout)
        def matches():
            return PAIR.snapshot(self.upstream, self.manifest, compare_commit=True)["matchesCommitTree"]
        self.assertTrue(matches())
        command.write_bytes(checkout.replace(b"next", b"evil"))
        self.assertFalse(matches())
        command.write_bytes(checkout)
        (self.upstream / "source.java").write_bytes(b"committed source\r\n")
        self.assertFalse(matches())

    def test_local_attributes_cannot_authorize_uncommitted_crlf_conversion(self):
        self.clean_upstream()
        command = self.upstream / "launch.cmd"
        command.write_bytes(b"echo original\n")
        self.git(self.upstream, "add", "launch.cmd")
        self.git(self.upstream, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                 "commit", "-qm", "raw script")
        info = self.upstream / ".git/info/attributes"
        info.write_text("*.cmd text eol=crlf\n")
        command.write_bytes(b"echo original\r\n")
        self.assertFalse(self.capture()["upstream"]["matchesCommitTree"])

    def test_commit_tree_does_not_follow_local_git_replacement_refs(self):
        self.clean_upstream()
        original = PAIR.git(self.upstream, "rev-parse", "HEAD").decode().strip()
        (self.upstream / "source.java").write_text("replacement commit bytes\n")
        self.git(self.upstream, "add", "source.java")
        self.git(self.upstream, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                 "commit", "-qm", "replacement commit")
        replacement = PAIR.git(self.upstream, "rev-parse", "HEAD").decode().strip()
        self.git(self.upstream, "replace", original, replacement)
        self.git(self.upstream, "checkout", "--quiet", "--detach", original)
        self.assertEqual((self.upstream / "source.java").read_text(), "replacement commit bytes\n")
        captured = self.capture()["upstream"]
        self.assertEqual(captured["head"], original)
        self.assertFalse(captured["matchesCommitTree"])

    def test_commit_tree_requires_original_mode_membership_and_symlink_target(self):
        self.clean_upstream()
        executable = self.upstream / "run.sh"
        executable.write_text("#!/bin/sh\nexit 0\n")
        executable.chmod(0o755)
        link = self.upstream / "input-link"
        link.symlink_to("source.java")
        self.git(self.upstream, "add", "run.sh", "input-link")
        self.git(self.upstream, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                 "commit", "-qm", "executable and link fixture")
        def matches():
            return PAIR.snapshot(self.upstream, self.manifest, compare_commit=True)["matchesCommitTree"]
        self.assertTrue(matches())
        executable.chmod(0o644)
        self.assertFalse(matches())
        executable.chmod(0o755)
        link.unlink()
        link.symlink_to("deleted.java")
        self.assertFalse(matches())
        link.unlink()
        link.symlink_to("source.java")
        (self.upstream / "extra.java").write_text("extra")
        self.assertFalse(matches())
        (self.upstream / "extra.java").unlink()
        (self.upstream / "deleted.java").unlink()
        self.assertFalse(matches())

    def test_transfer_binds_commit_manifest_main_poms_and_separate_test_classifier(self):
        self.clean_upstream()
        self.assertTrue(self.capture()["upstream"]["matchesCommitTree"])
        self.install()
        jar = PAIR.artifact_path(self.repository, "compileflow-api-" + PAIR.VERSION + ".jar")
        tests = jar.with_name("compileflow-api-" + PAIR.VERSION + "-tests.jar")
        tests.write_bytes(b"test-only fixture")
        PAIR.bind(self.manifest)
        evidence, _ = self.evidence()
        verified = PAIR.verify(self.manifest, [evidence], self.output)
        ref = verified["upstream"]["head"]
        transfer = self.base / "transfer"
        result = PAIR.export_upstream(self.output, transfer, ref)
        self.assertEqual(result["runtimeFiles"], 8)
        self.assertEqual(result["testFiles"], 1)
        self.assertEqual(PAIR.verify_upstream_transfer(transfer, ref)["phase"], "transfer-verified")
        relative_check = subprocess.run(
            [sys.executable, str(Path(PAIR.__file__).resolve()), "verify-upstream-transfer",
             "--directory", transfer.name, "--compileflow-ref", ref],
            cwd=self.base, capture_output=True, text=True)
        self.assertEqual(relative_check.returncode, 0, relative_check.stderr)
        self.assertEqual(json.loads(relative_check.stdout)["phase"], "transfer-verified")
        for value in ("", "main", "f" * 40):
            with self.subTest(ref=value), self.assertRaises(ValueError):
                PAIR.verify_upstream_transfer(transfer, value)
        for relative in (jar.relative_to(self.repository), jar.with_suffix(".pom").relative_to(self.repository),
                         tests.relative_to(self.repository)):
            path = transfer / "repository" / relative
            original = path.read_bytes()
            path.write_bytes(b"replaced artifact")
            with self.subTest(path=str(relative)), self.assertRaisesRegex(ValueError, "file hash mismatch"):
                PAIR.verify_upstream_transfer(transfer, ref)
            path.write_bytes(original)
        manifest = transfer / "paired-sources.json"
        original_manifest = manifest.read_text()
        old_manifest = json.loads(original_manifest)
        del old_manifest["upstream"]["matchesCommitTree"]
        manifest.write_text(json.dumps(old_manifest))
        with self.assertRaisesRegex(ValueError, "exact upstream commit tree"):
            PAIR.verify_upstream_transfer(transfer, ref)
        manifest.write_text(original_manifest + "\n")
        with self.assertRaisesRegex(ValueError, "manifest hash mismatch"):
            PAIR.verify_upstream_transfer(transfer, ref)

    def test_transfer_rejects_extra_snapshot_artifact_or_symlink(self):
        self.clean_upstream()
        self.bind()
        evidence, _ = self.evidence()
        verified = PAIR.verify(self.manifest, [evidence], self.output)
        ref = verified["upstream"]["head"]
        transfer = self.base / "transfer"
        PAIR.export_upstream(self.output, transfer, ref)
        extra = transfer / "repository" / PAIR.GROUP / "compileflow-foreign" / PAIR.VERSION
        extra.mkdir(parents=True)
        (extra / ("compileflow-foreign-" + PAIR.VERSION + ".jar")).write_bytes(b"foreign")
        with self.assertRaisesRegex(ValueError, "file hash mismatch"):
            PAIR.verify_upstream_transfer(transfer, ref)
        shutil.rmtree(extra)
        stale_agent = transfer / "repository" / PAIR.GROUP / "longo-core" / "0.1.0-SNAPSHOT" / "longo-core-0.1.0-SNAPSHOT.jar"
        stale_agent.parent.mkdir(parents=True)
        stale_agent.write_bytes(b"unrelated old Agent snapshot")
        with self.assertRaisesRegex(ValueError, "unlisted repository inputs"):
            PAIR.verify_upstream_transfer(transfer, ref)
        stale_agent.unlink()
        source = next((self.repository / PAIR.GROUP).rglob("*.jar"))
        target = transfer / "repository" / source.relative_to(self.repository)
        target.unlink()
        target.symlink_to(source)
        with self.assertRaisesRegex(ValueError, "not a repository file"):
            PAIR.verify_upstream_transfer(transfer, ref)

    def test_bind_rejects_foreign_or_missing_pom_but_allows_preserved_source_timestamp(self):
        self.capture()
        self.install()
        pom = next(self.repository.rglob("*.pom"))
        original = pom.read_bytes()
        pom.unlink()
        with self.assertRaisesRegex(ValueError, "missing upstream artifact POM"):
            PAIR.bind(self.manifest)
        pom.write_bytes(original)
        os.utime(pom, (1, 1))
        pom.write_bytes(b"<project>foreign old descriptor</project>")
        with self.assertRaisesRegex(ValueError, "POM does not match captured source"):
            PAIR.bind(self.manifest)
        pom.write_bytes(original)
        os.utime(pom, (1, 1))
        self.assertEqual(PAIR.bind(self.manifest)["phase"], "bound")

    def test_bind_rejects_dirty_source_changed_after_capture(self):
        self.capture()
        self.install()
        (self.upstream / "source.java").write_text("changed dirty source\n")
        with self.assertRaisesRegex(ValueError, "upstream source changed"):
            PAIR.bind(self.manifest)
        self.assertEqual(PAIR.load(self.manifest)["phase"], "captured")

    def test_verify_rejects_changed_untracked_added_deleted_or_permission_sources(self):
        self.bind()
        evidence, _ = self.evidence()
        source = self.root / "new.java"
        for change in ("contents", "addition", "deletion", "permissions"):
            with self.subTest(change=change):
                original, mode = source.read_bytes(), source.stat().st_mode
                added = self.root / "another.java"
                if change == "contents":
                    source.write_text("different untracked source")
                elif change == "addition":
                    added.write_text("newly introduced source")
                elif change == "deletion":
                    source.unlink()
                else:
                    source.chmod(0o755)
                try:
                    with self.assertRaisesRegex(ValueError, "root source changed"):
                        PAIR.verify(self.manifest, [evidence], self.output)
                    self.assertFalse(self.output.exists())
                finally:
                    source.write_bytes(original)
                    source.chmod(mode)
                    added.unlink(missing_ok=True)

    def test_symlink_target_text_is_bound_without_following_it(self):
        link = self.root / "link.java"
        link.symlink_to("source.java")
        self.bind()
        evidence, _ = self.evidence()
        self.assertEqual(PAIR.load(self.manifest)["root"]["files"]["link.java"]["kind"], "symlink")
        link.unlink()
        link.symlink_to("new.java")
        with self.assertRaisesRegex(ValueError, "root source changed"):
            PAIR.verify(self.manifest, [evidence], self.output)

    def test_verify_rejects_upstream_jar_replaced_after_bind(self):
        bound = self.bind()
        evidence, _ = self.evidence()
        jar = PAIR.artifact_path(self.repository, next(iter(bound["upstreamArtifacts"])))
        jar.write_bytes(b"replacement implementation")
        with self.assertRaisesRegex(ValueError, "upstream artifacts changed since bind"):
            PAIR.verify(self.manifest, [evidence], self.output)

    def test_verify_rejects_stale_report_even_when_its_digest_matches(self):
        bound = self.bind()
        evidence, report = self.evidence()
        old_ns = bound["reportsNotBeforeNs"] - 1_000_000_000
        os.utime(report, ns=(old_ns, old_ns))
        with self.assertRaisesRegex(ValueError, "stale report"):
            PAIR.verify(self.manifest, [evidence], self.output)

    def test_verify_rejects_missing_required_report_even_with_consistent_summary(self):
        self.bind()
        evidence, _ = self.evidence()
        value = PAIR.load(evidence)
        omitted = value["reports"].pop()
        value["tests"] -= omitted["tests"]
        evidence.write_text(json.dumps(value))
        with self.assertRaisesRegex(ValueError, "required class set"):
            PAIR.verify(self.manifest, [evidence], self.output)

    def test_verify_rejects_missing_parameter_invocation_even_with_matching_xml_digest(self):
        self.bind()
        evidence, _ = self.evidence()
        value = PAIR.load(evidence)
        directory = PAIR.REPORT_LOCATIONS[value["schema"]][0]
        for report in value["reports"]:
            if not any(name.endswith("[2]") for name in report["passedCases"]):
                continue
            xml = self.root / directory / f"TEST-{report['class']}.xml"
            suite = ET.parse(xml)
            case = next(case for case in suite.findall("testcase") if case.get("name").endswith("[2]"))
            suite.getroot().remove(case)
            report["passedCases"].remove(case.get("name"))
            report["tests"] -= 1
            value["tests"] -= 1
            suite.getroot().set("tests", str(report["tests"]))
            suite.write(xml)
            report["xmlSha256"] = PAIR.digest(xml)
            break
        else:
            self.fail("the Durable gate must include a parameter matrix")
        evidence.write_text(json.dumps(value))
        with self.assertRaisesRegex(ValueError, "expected .* passed invocations"):
            PAIR.verify(self.manifest, [evidence], self.output)

    def test_shared_request_units_may_have_no_native_dependency(self):
        self.bind()
        evidence, _ = self.evidence()
        value = PAIR.load(evidence)
        for report in value["reports"]:
            if report["class"] in PAIR.DURABLE.SHARED_REQUEST_REQUIRED:
                xml = self.root / PAIR.report_directory(value["schema"], report["class"]) / f"TEST-{report['class']}.xml"
                suite = ET.parse(xml)
                suite.find("properties/property").set("value", "")
                suite.write(xml)
                report["xmlSha256"] = PAIR.digest(xml)
        evidence.write_text(json.dumps(value))
        PAIR.verify(self.manifest, [evidence], self.output)

    def test_shared_request_unit_native_dependencies_still_belong_to_the_bound_pair(self):
        self.bind()
        evidence, _ = self.evidence()
        value = PAIR.load(evidence)
        report = next(report for report in value["reports"] if report["class"] in PAIR.DURABLE.SHARED_REQUEST_REQUIRED)
        xml = self.root / PAIR.report_directory(value["schema"], report["class"]) / f"TEST-{report['class']}.xml"
        suite = ET.parse(xml)
        prop = suite.find("properties/property")
        entries = prop.get("value").split(os.pathsep)
        original = Path(entries[0])
        foreign = self.base / original.name
        foreign.write_bytes(original.read_bytes())
        entries[0] = str(foreign)
        prop.set("value", os.pathsep.join(entries))
        suite.write(xml)
        report["xmlSha256"] = PAIR.digest(xml)
        evidence.write_text(json.dumps(value))
        with self.assertRaisesRegex(ValueError, "foreign upstream artifact in report classpath"):
            PAIR.verify(self.manifest, [evidence], self.output)

    def test_shared_request_units_cannot_be_counted_as_database_contracts(self):
        self.bind()
        evidence, _ = self.evidence()
        original = PAIR.load(evidence)
        for field in ("sharedRequestTests", "databaseTests"):
            forged = dict(original)
            forged[field] += 1
            evidence.write_text(json.dumps(forged))
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, "database and shared request counts"):
                PAIR.verify(self.manifest, [evidence], self.output)

    def test_verify_rejects_changed_report(self):
        self.bind()
        evidence, report = self.evidence()
        with report.open("a") as stream:
            stream.write("\n")
        with self.assertRaisesRegex(ValueError, "report digest changed"):
            PAIR.verify(self.manifest, [evidence], self.output)

    def test_session_report_has_its_own_required_raw_path_and_freshness_boundary(self):
        bound = self.bind()
        evidence, _ = self.evidence()
        value = PAIR.load(evidence)
        report = next(report for report in value["reports"] if report["class"] == PAIR.DURABLE.SESSION_CLASS)
        xml = self.root / PAIR.DURABLE.SESSION_REPORTS / f"TEST-{report['class']}.xml"
        old_ns = bound["reportsNotBeforeNs"] - 1_000_000_000
        os.utime(xml, ns=(old_ns, old_ns))
        with self.assertRaisesRegex(ValueError, "missing or stale report"):
            PAIR.verify(self.manifest, [evidence], self.output)
        xml.rename(self.root / PAIR.DURABLE.REPORTS / xml.name)
        with self.assertRaisesRegex(ValueError, "missing or stale report"):
            PAIR.verify(self.manifest, [evidence], self.output)

    def test_session_xml_digest_cannot_change_after_gate(self):
        self.bind()
        evidence, _ = self.evidence()
        xml = self.root / PAIR.DURABLE.SESSION_REPORTS / f"TEST-{PAIR.DURABLE.SESSION_CLASS}.xml"
        with xml.open("a") as stream:
            stream.write("\n")
        with self.assertRaisesRegex(ValueError, "report digest changed"):
            PAIR.verify(self.manifest, [evidence], self.output)

    def test_session_skips_and_wrong_database_properties_cannot_be_forged_into_clean_evidence(self):
        self.bind()
        for mutation in ("skipped", "property"):
            with self.subTest(mutation=mutation):
                evidence, _ = self.evidence()
                value = PAIR.load(evidence)
                report = next(report for report in value["reports"] if report["class"] == PAIR.DURABLE.SESSION_CLASS)
                xml = self.root / PAIR.DURABLE.SESSION_REPORTS / f"TEST-{report['class']}.xml"
                suite = ET.parse(xml)
                if mutation == "skipped":
                    ET.SubElement(suite.find("testcase"), "skipped")
                else:
                    suite.find("properties/property").set("value", "false")
                suite.write(xml)
                report["xmlSha256"] = PAIR.digest(xml)
                evidence.write_text(json.dumps(value))
                with self.assertRaisesRegex(ValueError, "failed, skipped or retried|dedicated PostgreSQL"):
                    PAIR.verify(self.manifest, [evidence], self.output)

    def test_verify_rejects_foreign_artifact_digest_in_gate_json(self):
        self.bind()
        evidence, _ = self.evidence()
        value = PAIR.load(evidence)
        value["upstreamArtifacts"][next(iter(value["upstreamArtifacts"]))] = "f" * 64
        evidence.write_text(json.dumps(value))
        with self.assertRaisesRegex(ValueError, "foreign upstream artifact"):
            PAIR.verify(self.manifest, [evidence], self.output)

    def test_verify_requires_the_gate_upstream_classpath_even_with_consistent_summary(self):
        self.bind()
        evidence, report = self.evidence("second")
        suite = ET.parse(report)
        prop = suite.find("properties/property")
        missing = f"compileflow-durable-runtime-{PAIR.VERSION}.jar"
        prop.set("value", os.pathsep.join(entry for entry in prop.get("value").split(os.pathsep)
                                        if Path(entry).name != missing))
        suite.write(report)
        value = PAIR.load(evidence)
        del value["upstreamArtifacts"][missing]
        value["reports"][0]["xmlSha256"] = PAIR.digest(report)
        evidence.write_text(json.dumps(value))
        with self.assertRaisesRegex(ValueError, "lacks required upstream artifact classpath"):
            PAIR.verify(self.manifest, [evidence], self.output)

    def test_verify_rejects_foreign_classpath_even_with_identical_jar_bytes(self):
        self.bind()
        evidence, report = self.evidence()
        suite = ET.parse(report)
        prop = suite.find("properties/property")
        entries = prop.get("value").split(os.pathsep)
        original = Path(entries[0])
        foreign = self.base / original.name
        foreign.write_bytes(original.read_bytes())
        entries[0] = str(foreign)
        prop.set("value", os.pathsep.join(entries))
        suite.write(report)
        value = PAIR.load(evidence)
        value["reports"][0]["xmlSha256"] = PAIR.digest(report)
        evidence.write_text(json.dumps(value))
        with self.assertRaisesRegex(ValueError, "foreign upstream artifact in report"):
            PAIR.verify(self.manifest, [evidence], self.output)

    def test_capture_rejects_preexisting_upstream_artifacts(self):
        self.install()
        with self.assertRaisesRegex(ValueError, "without upstream"):
            self.capture()
        self.assertFalse(self.manifest.exists())

    def test_bind_requires_all_four_upstream_artifacts(self):
        self.capture()
        self.install()
        PAIR.artifact_path(self.repository, f"compileflow-api-{PAIR.VERSION}.jar").unlink()
        with self.assertRaisesRegex(ValueError, "missing required upstream artifacts"):
            PAIR.bind(self.manifest)

    def test_bind_rejects_installed_jar_predating_capture(self):
        captured = self.capture()
        self.install()
        jar = PAIR.artifact_path(self.repository, f"compileflow-api-{PAIR.VERSION}.jar")
        old_ns = captured["capturedAtNs"] - 1_000_000_000
        os.utime(jar, ns=(old_ns, old_ns))
        with self.assertRaisesRegex(ValueError, "predates source capture"):
            PAIR.bind(self.manifest)

    def test_capture_requires_distinct_exact_git_roots(self):
        with self.assertRaisesRegex(ValueError, "distinct Git roots"):
            PAIR.capture(self.root, self.root, self.repository, self.manifest)
        nested = self.root / "nested"
        nested.mkdir()
        with self.assertRaisesRegex(ValueError, "not the Git root"):
            PAIR.capture(nested, self.upstream, self.repository, self.manifest)

    def test_manifest_itself_is_excluded_from_the_source_fingerprint(self):
        self.manifest = self.root / "pair.json"
        self.bind()
        evidence, _ = self.evidence()
        result = PAIR.verify(self.manifest, [evidence], self.output)
        self.assertNotIn("pair.json", result["root"]["files"])

    def test_rebinding_cannot_reset_the_report_freshness_boundary(self):
        self.bind()
        with self.assertRaisesRegex(ValueError, "not previously bound"):
            PAIR.bind(self.manifest)

    def test_cli_accepts_both_evidence_argument_forms(self):
        script = Path(__file__).with_name("verify-paired-sources.py")
        result = subprocess.run(
            [os.sys.executable, str(script), "capture", "--root", str(self.root),
             "--upstream", str(self.upstream), "--repository", str(self.repository),
             "--manifest", str(self.manifest)], capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.install()
        result = subprocess.run([os.sys.executable, str(script), "bind", "--manifest", str(self.manifest)],
                                capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertGreater(json.loads(result.stdout)["reportsNotBefore"], 0)
        first, _ = self.evidence()
        second, _ = self.evidence("second")
        for index, args in enumerate((["--evidence", str(first), str(second)],
                                      ["--evidence", str(first), "--evidence", str(second)])):
            result = subprocess.run([os.sys.executable, str(script), "verify", "--manifest", str(self.manifest),
                                     *args, "--output", str(self.base / f"verified-{index}.json")],
                                    capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)


if __name__ == "__main__":
    unittest.main()
