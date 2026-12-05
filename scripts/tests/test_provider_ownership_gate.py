"""Public Provider ownership CLI checks with real repository sources and real ripgrep.

Only private copied source trees are removed to exercise scanner I/O failures.
This tests the ownership gate, without compiling or executing Provider code.
"""
from pathlib import Path
import os
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
MODULES = (
    "longo-api",
    "longo-core",
    "longo-harness",
    "product/longo-product-host",
    "models/longo-spring-ai",
    "models/longo-openai",
    "product/provider-packs/longo-product-provider-anthropic",
    "product/provider-packs/longo-product-provider-openai",
    "product/provider-packs/longo-product-provider-zhipu",
)


class ProviderOwnershipGateTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        executable = os.environ.get("LONGO_PROVIDER_GATE_RG") or shutil.which("rg")
        if executable is None:
            raise RuntimeError("The real ripgrep executable is required")
        cls.rg = Path(executable).resolve(strict=True)

    def invoke(self, missing_tree=None):
        with tempfile.TemporaryDirectory(prefix="longo-provider-source-gate-") as temporary:
            root = Path(temporary)
            (root / "scripts").mkdir()
            shutil.copy2(ROOT / "scripts/verify-provider-ownership.sh",
                         root / "scripts/verify-provider-ownership.sh")
            for module in MODULES:
                destination = root / module
                destination.mkdir(parents=True)
                shutil.copy2(ROOT / module / "pom.xml", destination / "pom.xml")
                shutil.copytree(ROOT / module / "src/main", destination / "src/main")
            if missing_tree is not None:
                shutil.rmtree(root / missing_tree)
            tool_bin = root / "tools"
            tool_bin.mkdir()
            (tool_bin / "rg").symlink_to(self.rg)
            result = subprocess.run(
                ["/bin/sh", str(root / "scripts/verify-provider-ownership.sh")],
                cwd=root,
                env={"PATH": str(tool_bin) + os.pathsep + "/usr/bin:/bin",
                     "LC_ALL": "C", "LANG": "C"},
                capture_output=True, text=True, timeout=30,
            )
            return result

    def assert_missing_tree_is_rejected(self, path):
        result = self.invoke(path)
        self.assertNotEqual(0, result.returncode,
                            "A source read error cannot verify ownership.\n"
                            + result.stdout + result.stderr)
        self.assertNotIn("Provider ownership verified:", result.stdout)

    def test_complete_actual_sources_still_pass(self):
        result = self.invoke()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("Provider ownership verified:", result.stdout)

    def test_missing_spring_ai_sources_do_not_count_as_no_matches(self):
        self.assert_missing_tree_is_rejected("models/longo-spring-ai/src/main")

    def test_missing_openai_sources_do_not_count_as_no_matches(self):
        self.assert_missing_tree_is_rejected("models/longo-openai/src/main")

    def test_missing_anthropic_sources_do_not_count_as_no_matches(self):
        self.assert_missing_tree_is_rejected(
            "product/provider-packs/longo-product-provider-anthropic/src/main")


if __name__ == "__main__":
    unittest.main(verbosity=2)
