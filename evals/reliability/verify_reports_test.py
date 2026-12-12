"""Adversarial report fixtures: a green reactor alone is not execution evidence."""

import os
from pathlib import Path
import tempfile
import unittest
import xml.etree.ElementTree as ET

from verify_reports import verify_reports, verify_evidence


class ReliabilityReportEvidenceTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.manifest = {"scenarios": [{
            "status": "AUTOMATED",
            "evidence": [{"module": "sample-module", "test": "ExactTest",
                          "methods": ["complete", "parameterized"]}],
        }]}

    def report(self, names=("complete", "parameterized[1]", "parameterized[2]"),
               module_root=".", failures=0, errors=0, skipped=0):
        module = self.root / module_root / "sample-module"
        module.mkdir(parents=True, exist_ok=True)
        (module / "pom.xml").write_text("<project/>", encoding="utf-8")
        directory = module / "target" / "surefire-reports"
        directory.mkdir(parents=True, exist_ok=True)
        path = directory / "TEST-sample.ExactTest.xml"
        suite = ET.Element("testsuite", name="sample.ExactTest", tests=str(len(names)),
                           failures=str(failures), errors=str(errors), skipped=str(skipped))
        for name in names:
            ET.SubElement(suite, "testcase", name=name, classname="sample.ExactTest")
        ET.ElementTree(suite).write(path, encoding="utf-8", xml_declaration=True)
        return path

    def verify(self):
        return verify_reports(self.root, self.manifest, 10.0)

    def test_accepts_complete_parameterized_evidence_and_deduplicates_contracts(self):
        self.report()
        self.manifest["scenarios"][0]["evidence"].append(
            {"module": "sample-module", "test": "ExactTest", "methods": ["complete"]})
        self.assertEqual((2, 1), self.verify())

    def test_binds_exact_methods_and_xml_digest_to_the_execution(self):
        import hashlib
        path = self.report()
        entries = self.manifest["scenarios"][0]["evidence"]
        suite = ET.parse(path)
        ET.SubElement(ET.SubElement(suite.getroot(), "properties"), "property",
                      name="longo.reliability.execution", value="fixture")
        suite.write(path)
        with self.assertRaisesRegex(ValueError, "different execution"):
            verify_evidence(self.root, entries, 10.0, execution_id="other")
        observed, = verify_evidence(self.root, entries, 10.0, execution_id="fixture")
        self.assertEqual(hashlib.sha256(path.read_bytes()).hexdigest(), observed["xmlSha256"])
        self.assertEqual(["complete", "parameterized"], observed["methods"])

    def test_finds_nested_compileflow_module_without_walking_build_outputs(self):
        self.report(module_root="integrations/compileflow")
        self.assertEqual((2, 1), self.verify())

    def test_rejects_green_report_that_did_not_execute_a_required_method(self):
        self.report(names=("complete",))
        with self.assertRaisesRegex(ValueError, "did not execute"):
            self.verify()

    def test_rejects_missing_report(self):
        path = self.report()
        path.unlink()
        with self.assertRaisesRegex(ValueError, "Missing"):
            self.verify()

    def test_rejects_stale_success(self):
        path = self.report()
        os.utime(path, (1.0, 1.0))
        with self.assertRaisesRegex(ValueError, "stale"):
            self.verify()

    def test_rejects_each_failure_error_or_skip(self):
        for field in ("failures", "errors", "skipped"):
            with self.subTest(field=field):
                self.report(**{field: 1})
                with self.assertRaisesRegex(ValueError, "Failed or skipped"):
                    self.verify()

    def test_rejects_hidden_unsuccessful_case_despite_zero_suite_counters(self):
        for tag in ("failure", "error", "skipped"):
            with self.subTest(tag=tag):
                path = self.report()
                tree = ET.parse(path)
                ET.SubElement(tree.getroot().find("testcase"), tag)
                tree.write(path, encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "Unsuccessful"):
                    self.verify()

    def test_rejects_wrong_classname_even_with_the_same_simple_name(self):
        path = self.report()
        tree = ET.parse(path)
        tree.getroot().find("testcase").set("classname", "another.ExactTest")
        tree.write(path, encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "Testcase identity"):
            self.verify()

    def test_rejects_report_name_or_count_inconsistency(self):
        for attribute, value, message in (("name", "another.ExactTest", "Report identity"),
                                         ("tests", "999", "Invalid test count")):
            with self.subTest(attribute=attribute):
                path = self.report()
                tree = ET.parse(path)
                tree.getroot().set(attribute, value)
                tree.write(path, encoding="utf-8")
                with self.assertRaisesRegex(ValueError, message):
                    self.verify()

    def test_rejects_ambiguous_module_or_report(self):
        path = self.report()
        other = path.with_name("TEST-another.ExactTest.xml")
        other.write_bytes(path.read_bytes())
        with self.assertRaisesRegex(ValueError, "ambiguous"):
            self.verify()
        other.unlink()
        self.report(module_root="product")
        with self.assertRaisesRegex(ValueError, "exactly one module"):
            self.verify()

    def test_rejects_zero_tests_and_empty_contract(self):
        self.report(names=())
        with self.assertRaisesRegex(ValueError, "Invalid test count"):
            self.verify()
        with self.assertRaisesRegex(ValueError, "no required"):
            verify_reports(self.root, {"scenarios": []}, 10.0)

    def test_rejects_non_finite_freshness_boundary(self):
        self.report()
        for cutoff in (float("nan"), float("inf"), -1.0):
            with self.subTest(cutoff=cutoff):
                with self.assertRaisesRegex(ValueError, "finite non-negative"):
                    verify_reports(self.root, self.manifest, cutoff)


if __name__ == "__main__":
    unittest.main()
