import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

import harnessbench


HERE = Path(__file__).resolve().parent


class CandidateWorkspaceTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        corpus = self.root / "corpus"
        shutil.copytree(HERE / "corpus/smoke-v1", corpus)
        self.manifest_path = corpus / "manifest.json"
        self.manifest = json.loads(self.manifest_path.read_bytes())
        self.task = self.manifest["tasks"][0]
        self.output = self.root / "trial"

    def run_trial(self, adapter_mode):
        self.manifest_path.write_text(json.dumps(self.manifest), encoding="utf-8")
        process = subprocess.run([
            sys.executable, str(HERE / "harnessbench.py"), "run",
            "--manifest", str(self.manifest_path), "--task", self.task["id"],
            "--output", str(self.output), "--harness", "deterministic-smoke",
            "--harness-revision", "fixture", "--variant", adapter_mode,
            "--model", "no-model", "--provider-fingerprint", "offline",
            "--execution-profile", "host-selftest", "--network-policy", "none",
            "--toolchain-fingerprint", "jdk-selftest", "--adapter-argv",
            json.dumps([sys.executable, str(HERE / "smoke_adapter.py"), "--mode", adapter_mode]),
        ], capture_output=True, text=True, timeout=60)
        self.assertIn(process.returncode, (0, 1), process.stderr)
        return json.loads((self.output / "result.json").read_bytes())

    def test_verifier_build_output_does_not_count_as_candidate_edits(self):
        compile_command, test_command = self.task["verification"]["commands"]
        compile_command["argv"][4] = "build"
        test_command["argv"][2] = "build"
        self.task["verification"]["commands"].append({
            "argv": ["{python}", "-c",
                     "import os,sys; from pathlib import Path; "
                     "assert Path(os.environ['HARNESSBENCH_WORKSPACE']) == Path.cwd(); "
                     "trajectory = Path(os.environ['HARNESSBENCH_TRAJECTORY_FILE']); "
                     "assert trajectory == Path(sys.argv[1]); "
                     "assert 'run.completed' in trajectory.read_text(); "
                     "trajectory.write_text('verifier copy'); "
                     "Path('build/result.json').write_text('[]')", "{trajectory}"],
            "timeoutSeconds": 15,
        })
        result = self.run_trial("success")

        self.assertTrue(result["verification"]["passed"], result["verification"])
        self.assertEqual(["src/Calculator.java"], result["change"]["paths"])
        self.assertTrue(result["verifiedTaskSuccess"])
        self.assertFalse((self.output / "workspace/build").exists())
        self.assertIn("run.completed", (self.output / "trajectory.jsonl").read_text())
        self.assertEqual(result["change"]["finalTreeSha256"],
                         harnessbench.tree_snapshot(self.output / "workspace")[0])
        self.assertEqual([result], list(harnessbench.collect_results(self.output).values()))
        legacy_build = self.output / "verification-workspace" / "build"
        legacy_build.mkdir(parents=True)
        (legacy_build / "result.json").write_text("[]", encoding="utf-8")
        self.assertEqual([result], list(harnessbench.collect_results(self.output).values()))

    def test_verifier_regenerating_test_file_cannot_hide_candidate_edit(self):
        test_file = "test/CalculatorTest.java"
        self.task["verification"]["commands"].insert(0, {
            "argv": ["{python}", "-c",
                     "import shutil,sys; shutil.copyfile(sys.argv[1], sys.argv[2])",
                     "{fixture}/" + test_file, "{workspace}/" + test_file],
            "timeoutSeconds": 15,
        })
        result = self.run_trial("out-of-scope")

        self.assertTrue(result["verification"]["passed"])
        self.assertEqual([test_file], result["change"]["pathPolicy"]["forbidden"])
        self.assertFalse(result["verifiedTaskSuccess"])
        self.assertIn("unauthorized benchmark edit",
                      (self.output / "workspace" / test_file).read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
