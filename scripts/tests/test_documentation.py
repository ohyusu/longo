"""Regression checks for current documentation contracts."""

import importlib.util
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch


SPEC = importlib.util.spec_from_file_location(
    "documentation", Path(__file__).resolve().parents[1] / "verify-documentation.py"
)
DOC = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(DOC)


class DocumentationLinksTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name).resolve()
        self.source = self.write("docs/current.md", "")
        self.target = self.write("docs/target.txt", "first\nsecond\nthird\n")
        root_patch = patch.object(DOC, "ROOT", self.root)
        root_patch.start()
        self.addCleanup(root_patch.stop)
        for name in ("README.md", "CONTRIBUTING.md", "SECURITY.md", "SUPPORT.md", "CHANGELOG.md"):
            self.write(name, "")

    def write(self, name, value):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(value, encoding="utf-8")
        return path

    def failures(self, reference):
        self.source.write_text(f"[target]({reference})\n", encoding="utf-8")
        return DOC.local_link_failures()

    def test_relative_links_and_source_positions(self):
        for ref in ("target.txt", "target.txt:2", "target.txt:1-3", "target.txt#L2-L3", "#L1",
                    "../README.md", "https://example.org", "mailto:team@example.org"):
            with self.subTest(ref=ref):
                self.assertEqual([], self.failures(ref))

    def test_missing_invalid_or_nonportable_links_are_rejected(self):
        for ref in ("missing.txt", "target.txt:0", "target.txt:4", "target.txt:3-2",
                    "target.txt:2#L2", ".:1", "../../outside.txt", str(self.target)):
            with self.subTest(ref=ref):
                self.assertTrue(self.failures(ref))

    def test_archive_records_do_not_supply_aliases_or_current_claims(self):
        self.write("docs/research/record.md", "[missing](old.txt)\n")
        self.write("docs/greenfield/record.md", "[missing](/old/checkout/Foo.java)\n")
        self.write("docs/documentation-origins.json", "{not a current input")
        self.assertEqual([], self.failures("target.txt"))
        self.assertTrue(self.failures("old.txt"))
        self.assertNotIn(self.root / "docs/research/record.md", DOC.maintained_markdown())
        self.assertTrue(self.failures("research/record.md"))
        self.assertTrue(self.failures("greenfield/record.md"))

    def test_module_readmes_are_maintained_documents(self):
        module = self.write("examples/consumer/README.md", "[missing](absent.md)")
        self.assertIn(module, DOC.maintained_markdown())
        self.assertTrue(any("examples/consumer/README.md" in error for error in DOC.local_link_failures()))

    def test_standalone_readme_links_work_outside_the_checkout(self):
        package = "product/clients/typescript/"
        readme = self.write(package + "README.md", "[other edition](README.zh.md)")
        self.write(package + "README.zh.md", "中文")
        self.assertEqual([], DOC.local_link_failures())
        readme.write_text("[reference](../../../docs/target.txt)")
        self.assertTrue(DOC.local_link_failures())
        hosted = "https://github.com/ohyusu/longo/blob/main/docs/"
        readme.write_text(f"[reference]({hosted}target.txt#L2)")
        self.assertEqual([], DOC.local_link_failures())
        readme.write_text(f"[reference]({hosted}missing.txt)")
        self.assertTrue(DOC.local_link_failures())

    def test_current_repository_absolute_links_are_checked_outside_packages(self):
        hosted = "https://github.com/ohyusu/longo/blob/main/docs/"
        self.assertEqual([], self.failures(hosted + "target.txt#L2"))
        self.assertTrue(self.failures(hosted + "missing.txt"))
        self.assertTrue(self.failures(hosted + "target.txt#L9"))
        self.assertEqual([], self.failures("https://github.com/ohyusu/longo/blob/v0.1/docs/missing.txt"))

    def test_current_terminology(self):
        self.source.write_text("CodeTaskFactory")
        self.assertTrue(DOC.terminology_failures())
        self.source.write_text("CodeProductHost")
        self.assertEqual([], DOC.terminology_failures())


if __name__ == "__main__":
    unittest.main()
