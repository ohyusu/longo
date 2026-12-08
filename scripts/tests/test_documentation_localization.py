"""Regression checks for the bilingual documentation contract."""

import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

SPEC = importlib.util.spec_from_file_location(
    "localization", Path(__file__).resolve().parents[1] / "verify-documentation-localization.py"
)
DOC = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(DOC)


class LocalizationTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.data = {"schema": 1, "pairs": {}, "legacy": {}}
        self.write("docs/README.md", "# English\n\nEnglish | [简体中文](README.zh.md)\n\nExample.\n")
        self.write("docs/README.zh.md", "# 中文\n\n[English](README.md) | 简体中文\n\n示例。\n")

    def write(self, path, value):
        file = self.root / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(value, encoding="utf-8")
        return file

    def register(self):
        DOC.record(self.root, self.data, "docs/README.md")

    def test_pair_and_manifest(self):
        self.register()
        self.assertEqual(self.data, DOC.load_manifest(self.root))
        self.assertEqual([], DOC.verify(self.root, self.data, True))

    def test_missing_translation_and_unregistered_pages(self):
        self.register()
        (self.root / "docs/README.zh.md").unlink()
        self.write("docs/new.md", "# New\n")
        errors = DOC.verify(self.root, self.data)
        self.assertTrue(any("registered document is missing" in e for e in errors))
        self.assertTrue(any("unregistered document" in e for e in errors))

    def test_single_language_edit_is_not_reviewed(self):
        self.register()
        self.write("docs/README.md", "# English\n\nEnglish | [简体中文](README.zh.md)\n\nChanged.\n")
        self.assertTrue(any("unreviewed content change (en)" in e for e in DOC.verify(self.root, self.data)))

    def test_reciprocal_language_switch_is_required(self):
        self.write("docs/README.zh.md", "# 中文\n\n错误入口\n\n示例。\n")
        with self.assertRaisesRegex(ValueError, "language switch"):
            self.register()

    def test_fenced_examples_must_match(self):
        self.write("docs/README.md", "# English\n\nEnglish | [简体中文](README.zh.md)\n\n```sh\nrun --exact\n```\n")
        self.write("docs/README.zh.md", "# 中文\n\n[English](README.md) | 简体中文\n\n```sh\nrun --wrong\n```\n")
        with self.assertRaisesRegex(ValueError, "fenced examples differ"):
            self.register()

    def test_legacy_is_visible_and_complete_gate_rejects_it(self):
        self.register()
        self.write("docs/old.md", "# Older English page\n")
        self.data["legacy"]["docs/old.md"] = "en"
        self.assertEqual([], DOC.verify(self.root, self.data, False))
        self.assertTrue(DOC.verify(self.root, self.data))
        self.assertTrue(DOC.verify(self.root, self.data, True))

    def test_record_promotes_existing_legacy_page(self):
        self.data["legacy"]["docs/README.zh.md"] = "zh"
        self.register()
        self.assertEqual({}, self.data["legacy"])
        self.assertEqual([], DOC.verify(self.root, self.data))

    def test_section_structure_must_match(self):
        self.write("docs/README.zh.md", "# 中文\n\n[English](README.md) | 简体中文\n\n## 额外章节\n")
        with self.assertRaisesRegex(ValueError, "section structure"):
            self.register()

    def test_same_language_links_and_translated_anchors(self):
        self.write("docs/README.md", "# English\n\nEnglish | [简体中文](README.zh.md)\n\n[Guide](guide/README.md#details)\n")
        self.write("docs/README.zh.md", "# 中文\n\n[English](README.md) | 简体中文\n\n[指南](guide/README.zh.md#细节)\n")
        self.write("docs/guide/README.md", "# Guide\n\nEnglish | [简体中文](README.zh.md)\n\n## Details\n")
        self.write("docs/guide/README.zh.md", "# 指南\n\n[English](README.md) | 简体中文\n\n## 细节\n")
        self.register()
        DOC.record(self.root, self.data, "docs/guide/README.md")
        self.assertEqual([], DOC.verify(self.root, self.data))
        self.write("docs/README.zh.md", "# 中文\n\n[English](README.md) | 简体中文\n\n[指南](guide/#details)\n")
        self.register()
        self.assertTrue(any("cross-language document link" in e for e in DOC.verify(self.root, self.data)))
        self.write("docs/README.zh.md", "# 中文\n\n[English](README.md) | 简体中文\n\n[指南](guide/README.zh.md#details)\n")
        self.register()
        self.assertTrue(any("missing document heading" in e for e in DOC.verify(self.root, self.data)))

    def test_hosted_current_document_links_require_matching_language_and_anchor(self):
        hosted = "https://github.com/ohyusu/longo/blob/main/docs/guide/"
        self.write("docs/guide/README.md", "# Guide\n\nEnglish | [简体中文](README.zh.md)\n\n## Details\n")
        self.write("docs/guide/README.zh.md", "# 指南\n\n[English](README.md) | 简体中文\n\n## 细节\n")
        DOC.record(self.root, self.data, "docs/guide/README.md")
        for target, error in (("README.md#details", "cross-language document link"),
                              ("README.zh.md#details", "missing document heading"),
                              ("README.zh.md#细节", None)):
            with self.subTest(target=target):
                self.write("docs/README.zh.md", "# 中文\n\n[English](README.md) | 简体中文\n\n"
                           + f"[指南]({hosted}{target})\n")
                self.register()
                errors = DOC.verify(self.root, self.data)
                if error:
                    self.assertTrue(any(error in item for item in errors), errors)
                else:
                    self.assertEqual([], errors)

    def test_hosted_links_do_not_replace_checkout_navigation(self):
        hosted = "https://github.com/ohyusu/longo/blob/main/docs/README"
        self.write("README.md", "# Home\n\nEnglish | [简体中文](README.zh.md)\n\n"
                   + f"[Docs]({hosted}.md)\n")
        self.write("README.zh.md", "# 首页\n\n[English](README.md) | 简体中文\n\n"
                   + f"[文档]({hosted}.zh.md)\n")
        self.register()
        DOC.record(self.root, self.data, "README.md")
        self.assertEqual(["docs/README.md: no navigation path from README.md",
                          "docs/README.zh.md: no navigation path from README.zh.md"],
                         DOC.verify(self.root, self.data))

    def test_literal_links_are_not_navigation(self):
        example = "\n\n" + "`[English](README.md)`" + "\n\n" + "```md\n[English](README.md)\n```\n"
        self.write("docs/README.md", "# English\n\nEnglish | [简体中文](README.zh.md)\n" + example)
        self.write("docs/README.zh.md", "# 中文\n\n[English](README.md) | 简体中文\n示例。" + example)
        self.register()
        self.assertEqual([], DOC.verify(self.root, self.data))

    def test_each_language_has_a_reader_facing_navigation_path(self):
        self.write("README.md", "# Home\n\nEnglish | [简体中文](README.zh.md)\n\n[Docs](docs/README.md)\n")
        self.write("README.zh.md", "# 首页\n\n[English](README.md) | 简体中文\n\n[文档](docs/README.zh.md)\n")
        self.write("docs/new.md", "# New\n\nEnglish | [简体中文](new.zh.md)\n\n[Docs](README.md)\n")
        self.write("docs/new.zh.md", "# 新页面\n\n[English](new.md) | 简体中文\n\n[文档](README.zh.md)\n")
        for path in ("README.md", "docs/README.md", "docs/new.md"):
            DOC.record(self.root, self.data, path)
        self.assertEqual(
            ["docs/new.md: no navigation path from README.md",
             "docs/new.zh.md: no navigation path from README.zh.md"],
            DOC.verify(self.root, self.data),
        )
        english = self.root / "docs/README.md"
        chinese = self.root / "docs/README.zh.md"
        english.write_text(english.read_text() + "\n[New](new.md)\n")
        chinese.write_text(chinese.read_text() + "\n`[新页面](new.zh.md)`\n")
        self.register()
        self.assertEqual(["docs/new.zh.md: no navigation path from README.zh.md"],
                         DOC.verify(self.root, self.data))
        chinese.write_text(chinese.read_text() + "\n[新页面](new.zh.md)\n")
        self.register()
        self.assertEqual([], DOC.verify(self.root, self.data))

    def test_manifest_rejects_noncanonical_paths(self):
        for path in ('/outside.md', '../outside.md', 'docs/../README.md',
                     'docs/./README.md', 'docs//README.md', 'docs\\README.md'):
            with self.subTest(path=path):
                manifest = {"schema": 1, "pairs": {path: {"en": "0"*64, "zh": "0"*64}}, "legacy": {}}
                self.write("docs/localization.json", json.dumps(manifest))
                with self.assertRaisesRegex(ValueError, "invalid pair entry"):
                    DOC.load_manifest(self.root)

    def test_manifest_rejects_duplicate_keys_and_boolean_schema(self):
        for value in ('{"schema":1,"pairs":{},"pairs":{},"legacy":{}}',
                      '{"schema":true,"pairs":{},"legacy":{}}',
                      '{"schema":1,"pairs":{},"legacy":{"docs/old.md":"en","docs/old.md":"zh"}}'):
            with self.subTest(value=value):
                self.write("docs/localization.json", value)
                with self.assertRaises(ValueError):
                    DOC.load_manifest(self.root)

    def test_shared_non_documentation_inputs_are_not_translated(self):
        for path in ("packaging/licenses/vendor/LICENSE.md", "testing/fixtures/fixture/README.md",
                     "module/src/test/fixtures/README.md", "evals/code/corpus/task.md",
                     "examples/skills/one/SKILL.md", ".github/pull_request_template.md",
                     "product/node-licenses/license.md"):
            self.write(path, "# Shared input\n")
            self.assertNotIn(path, DOC.inventory(self.root))
        self.register()
        self.assertEqual([], DOC.verify(self.root, self.data, True))


if __name__ == "__main__":
    unittest.main()
