"""Synthetic reports and local files only. No model, collector, release or database."""
import sys
import tempfile
import unittest
from pathlib import Path
import xml.etree.ElementTree as ET

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_conformance_evidence as gate
import verify_skill_promotion as promotion


class ConformanceEvidenceTest(unittest.TestCase):
    def test_metrics_alone_do_not_prove_spans(self):
        metrics = "Metric #0\nDescriptor:\n -> Name: longo.run.duration\nMetric #1\n -> Name: longo.model.duration\n"
        trace = "a" * 32
        run = "Span #0\n Trace ID : " + trace + "\n ID : 0123456789abcdef\n Name : longo.run\n"
        model = "Span #1\n Trace ID : " + trace + "\n Parent ID : 0123456789abcdef\n ID : fedcba9876543210\n Name : longo.model\n"
        gate.collector(metrics + run + model)
        events = "Events:\nSpanEvent #0\n     -> Name: longo.event\n"
        gate.collector(model + run + events + metrics)
        for incomplete in (metrics, run + model, metrics + run, metrics + run + model.replace(trace, "b" * 32),
                           metrics + model + run.replace("longo.run", "other") + events.replace("longo.event", "longo.run"),
                           metrics + run + model.replace("fedcba9876543210", "0123456789abcdef"),
                           metrics + run + model.replace("fedcba9876543210", "0" * 16),
                           metrics + run + model.replace(" ID : fedcba9876543210\n", ""),
                           metrics.replace(" -> Name: longo.model.duration", "Data point attributes:\n -> Name: longo.model.duration")
                           + run + model,
                           metrics + run + model + "collector-output-secret-15f2"):
            with self.assertRaises(ValueError):
                gate.collector(incomplete)

    def test_original_deepseek_boundaries_must_be_fresh_successes(self):
        name = "io.github.ohyusu.longo.producthost.DeepSeekProductLiveIT"
        suite = ET.Element("testsuite", name=name, failures="0", skipped="0", errors="0", tests="2")
        ET.SubElement(ET.SubElement(suite, "properties"), "property", name="longo.live.execution", value="ours")
        for method, boundary in (("liveThinkingTextBoundary", "thinking-text"),
                                 ("liveThinkingToolContinuationBoundary", "thinking-tool-loop")):
            case = ET.SubElement(suite, "testcase", name=method, classname=name)
            ET.SubElement(case, "system-out").text = (
                f"DeepSeek live evidence: provider=deepseek model=fixture boundary={boundary} elapsedMillis=10 "
                "inputTokens=5 cacheReadInputTokens=2 cacheReadInputTokensReported=true outputTokens=4 "
                "reasoningOutputTokens=1 reasoningOutputTokensReported=true streamEvents=3\n")
        with tempfile.TemporaryDirectory() as directory:
            report = Path(directory) / "test.xml"
            original = ET.tostring(suite, encoding="unicode")
            report.write_text(original)
            gate.deepseek(report, "fixture", "ours", 0)
            with self.assertRaisesRegex(ValueError, "stale"):
                gate.deepseek(report, "fixture", "ours", report.stat().st_mtime + 1)
            for invalid in (original.replace("thinking-tool-loop", "thinking-text"),
                            original.replace("ours", "theirs"), original.replace('skipped="0"', 'skipped="1"'),
                            original.replace("cacheReadInputTokens=2", "cacheReadInputTokens=6"),
                            original.replace("liveThinkingTextBoundary", "liveThinkingToolContinuationBoundary")):
                report.write_text(invalid)
                with self.assertRaises(ValueError):
                    gate.deepseek(report, "fixture", "ours", 0)

    def test_skill_after_inventory_includes_new_files_and_excludes_build_only_for_source(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "original").write_bytes(b"a")
            before = promotion.file_facts(root)
            self.assertTrue(promotion.unchanged(root, before))
            (root / "target").mkdir()
            (root / "target" / "artifact").write_bytes(b"b")
            self.assertFalse(promotion.unchanged(root, before))
            self.assertEqual(before, promotion.file_facts(root, skip_build=True))
            (root / "new").write_bytes(b"c")
            self.assertNotEqual(before, promotion.file_facts(root, skip_build=True))
