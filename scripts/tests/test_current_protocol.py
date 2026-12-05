import importlib.util
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "verify-current-protocol.py"
SPEC = importlib.util.spec_from_file_location("current_protocol", SCRIPT)
guard = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(guard)


class CurrentProtocolTest(unittest.TestCase):
    def test_release_inputs_and_exact_rejection_path(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(["git", "init", "-q"], cwd=root, check=True)
            def write(name, data):
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(data)
            write(guard.EFFECT_REJECTION_TEST, b"__cf_effect_id")
            write("docs/example.md", b"__cf_effect_id")
            write("docs/research/scratch.md", b"__cf_effect_id")
            write("src/Old.java", b"io.github.ohyusu.longo.harness.session.CommandReceipt")
            write("src/main/resources/schema.sql", b"LEGACY_RAW")
            write("src/OldReason.java", b"SESSION_CLOSED")
            errors = list(guard.violations(root))
            self.assertEqual(4, len(errors))
            self.assertTrue(any("docs/example.md" in error for error in errors))
            self.assertTrue(any("src/Old.java" in error for error in errors))
            self.assertTrue(any("src/main/resources/schema.sql" in error for error in errors))
            self.assertTrue(any("src/OldReason.java" in error for error in errors))
            subprocess.run(["git", "add", "docs/research/scratch.md"], cwd=root, check=True)
            self.assertTrue(any("docs/research/scratch.md" in error for error in guard.violations(root)))

    def test_tracked_archive_is_rejected_even_without_retired_protocol_spelling(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(["git", "init", "-q"], cwd=root, check=True)
            archive = root / "docs/research/record.md"
            archive.parent.mkdir(parents=True)
            archive.write_text("Local research.")
            self.assertEqual([], list(guard.violations(root)))
            subprocess.run(["git", "add", str(archive)], cwd=root, check=True)
            self.assertEqual(
                ["docs/research/record.md: local development or review material is not a release source"],
                list(guard.violations(root)),
            )

    def test_local_tool_state_cannot_enter_release(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(["git", "init", "-q"], cwd=root, check=True)
            metadata = root / ".local-tool/state.json"
            metadata.parent.mkdir()
            metadata.write_text("{}")
            self.assertEqual([], list(guard.violations(root)))
            subprocess.run(["git", "add", str(metadata)], cwd=root, check=True)
            self.assertEqual(
                [".local-tool/state.json: local development or review material is not a release source"],
                list(guard.violations(root)),
            )

    def test_retired_domain_protocols_cannot_return_as_release_inputs(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(["git", "init", "-q"], cwd=root, check=True)
            for term in (
                b"cfa.child-adoption/2",
                b"compileflow-agent.prepared-call/v2",
                b"compileflow-agent.prepared-call-view/v2",
                b"compileflow-agent.management-command-receipt/v2",
                b"PreparedWorkspaceViewReaderV2",
                b"UnsupportedReceiptVersionException",
            ):
                with self.subTest(term=term):
                    source = root / "Current.java"
                    source.write_bytes(term)
                    self.assertEqual(1, len(list(guard.violations(root))))

    def test_only_current_spelling_is_valid_in_product_sources(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(["git", "init", "-q"], cwd=root, check=True)
            (root / "Current.java").write_text("io.github.ohyusu.longo.api.session.CommandReceipt")
            self.assertEqual([], list(guard.violations(root)))


if __name__ == "__main__":
    unittest.main()
