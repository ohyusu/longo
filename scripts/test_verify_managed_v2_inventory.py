#!/usr/bin/env python3
"""Regression for source-provenance completeness in the Managed consumer runner."""
from pathlib import Path
import runpy
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
RUNNER = runpy.run_path(str(ROOT / "scripts" / "verify_managed_v2.py"), run_name="inventory_test")


class SourceInventoryTest(unittest.TestCase):
    def test_default_consumer_selection_covers_every_routine_method_once(self):
        source = (ROOT / RUNNER["MODULE"] / "src/test/java/io/github/ohyusu/longo/"
                  "durable/conformance/ManagedV2ConsumerConformanceTest.java").read_text(encoding="utf-8")
        methods = set(re.findall(r"@Test\b.*?\n\s*void\s+(\w+)\s*\(", source, flags=re.DOTALL))
        self.assertIn(RUNNER["RESTORE_DRILL_METHOD"], methods)
        selected = RUNNER["CONSUMER_METHODS"]
        self.assertEqual(len(selected), len(set(selected)))
        self.assertEqual(methods - {RUNNER["RESTORE_DRILL_METHOD"]}, set(selected))

    def test_implementation_packages_named_evidence_are_included(self):
        manifest = RUNNER["sources"]()
        for path in (
            "integrations/compileflow/longo-durable/src/main/java/"
            "io/github/ohyusu/longo/durable/evidence/EvidenceDocuments.java",
            "integrations/compileflow/longo-durable/src/main/java/"
            "io/github/ohyusu/longo/durable/evidence/EvidenceDigests.java",
            "longo-web-search/src/main/java/"
            "io/github/ohyusu/longo/websearch/evidence/WebEvidence.java",
        ):
            with self.subTest(path=path):
                self.assertTrue((ROOT / path).is_file())
                self.assertIn(path, manifest)

    def test_historical_evidence_and_generated_artifacts_are_excluded(self):
        manifest = RUNNER["sources"]()
        self.assertFalse(any(path.startswith("docs/") for path in manifest))
        self.assertFalse(any("/target/" in path for path in manifest))
        self.assertIn("scripts/verify_managed_v2.py", manifest)
        self.assertIn("scripts/verify_managed_package.py", manifest)
        self.assertFalse(any(part in RUNNER["EXCLUDED_GENERATED"]
                             for path in manifest for part in Path(path).parts[:-1]))
        self.assertIn("pom.xml", manifest)


if __name__ == "__main__":
    unittest.main()
