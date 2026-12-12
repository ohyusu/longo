"""Run the real archive entry point with private inert bundles; no Java qualification."""
import hashlib
import json
import os
from pathlib import Path
import shlex
import subprocess
import tarfile
import tempfile
import time
import unittest

ROOT = Path(__file__).resolve().parents[2]
PACKAGER = Path(os.environ.get("LONGO_TERMINAL_PACKAGER", ROOT / "scripts/package-terminal-product-release.sh"))


class TerminalProductArchiveTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="longo-terminal-archive-test-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.bundle = self.root / "verified bundle"
        self.bundle.mkdir()
        self.output = self.root / "release archive.tar.gz"
        self.checksum = Path(str(self.output) + ".sha256")
        self.ready = self.root / "help-ready"
        self.release = self.root / "help-release"
        self.environment = dict(os.environ)
        self.environment["TMPDIR"] = str(self.root)
        for name in ("longo", "runtime/bin/longo-app-server",
                     "runtime/bin/longo-web", "runtime/jre/bin/java"):
            path = self.bundle / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
            path.chmod(0o755)
        for name in ("LICENSE", "NOTICE"):
            (self.bundle / name).write_bytes((ROOT / name).read_bytes())
        self.node_legal = self.bundle / "node-licenses/licenses/synthetic-contract%401/LICENSE"
        self.node_legal.parent.mkdir(parents=True)
        self.node_legal.write_bytes(b"SYNTHETIC contract fixture; not a dependency license claim.\n")
        node_inventory = {"schema": "longo.node-license-notices/1", "components": [
            {"name": "synthetic-contract", "version": "1", "files": [{
                "path": "licenses/synthetic-contract%401/LICENSE", "origin": "installed-package-file",
                "source": "synthetic-test-fixture", "sha256": hashlib.sha256(self.node_legal.read_bytes()).hexdigest()}]}]}
        (self.bundle / "node-licenses/inventory.json").write_text(json.dumps(node_inventory))
        (self.bundle / "node-licenses/NOTICE.txt").write_text("SYNTHETIC archive contract fixture.\n")
        runtime = self.bundle / "bun-runtime-licenses"
        runtime.mkdir()
        pinned = ROOT / "packaging/licenses/bun-1.3.14/sources.json"
        (runtime / "sources.json").write_bytes(pinned.read_bytes())
        for entry in json.loads(pinned.read_bytes())["files"]:
            target = runtime / entry["name"]
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes((ROOT / entry["path"]).read_bytes())
        self.manifest()

    def manifest(self):
        files = sorted(p for p in self.bundle.rglob("*") if p.is_file() and p.name != "SHA256SUMS")
        (self.bundle / "SHA256SUMS").write_text("".join(
            hashlib.sha256(p.read_bytes()).hexdigest() + "  " + p.relative_to(self.bundle).as_posix() + "\n"
            for p in files), encoding="utf-8")

    def invoke(self):
        return subprocess.run(["/bin/sh", str(PACKAGER), str(self.bundle), str(self.output)],
                              env=self.environment, capture_output=True, text=True, timeout=15)

    def gate_help(self):
        (self.bundle / "longo").write_text(
            "#!/bin/sh\n: > " + shlex.quote(str(self.ready)) + "\n"
            "while [ ! -e " + shlex.quote(str(self.release)) + " ]; do sleep 0.01; done\nexit 0\n",
            encoding="utf-8")
        self.manifest()

    def start(self):
        return subprocess.Popen(["/bin/sh", str(PACKAGER), str(self.bundle), str(self.output)],
                                env=self.environment, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)

    def await_ready(self, process):
        deadline = time.monotonic() + 10
        while not self.ready.exists() and process.poll() is None and time.monotonic() < deadline:
            time.sleep(0.01)
        self.assertTrue(self.ready.exists(), "Real packager never reached extracted --help")

    def finish(self, process):
        self.release.touch()
        stdout, stderr = process.communicate(timeout=10)
        return subprocess.CompletedProcess(process.args, process.returncode, stdout, stderr)

    def cleanup_process(self, process):
        self.release.touch()
        if process.poll() is None:
            try:
                process.communicate(timeout=3)
            except subprocess.TimeoutExpired:
                process.kill()
                process.communicate()

    def assert_rejected(self, result):
        self.assertNotEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertNotIn("Verified terminal product archive:", result.stdout)

    def test_rejects_unlisted_files_and_duplicate_manifest_rows(self):
        extra = self.bundle / "unexpected.txt"
        extra.write_text("unlisted")
        self.assert_rejected(self.invoke())
        extra.unlink()
        manifest = self.bundle / "SHA256SUMS"
        manifest.write_text(manifest.read_text() * 2)
        self.assert_rejected(self.invoke())

    def test_fresh_archive_and_checksum_match_extracted_verified_payload(self):
        result = self.invoke()
        self.assertEqual(0, result.returncode, result.stderr)
        digest = hashlib.sha256(self.output.read_bytes()).hexdigest()
        self.assertEqual(digest + "  " + self.output.name + "\n", self.checksum.read_text())
        self.assertIn("sha256=" + digest, result.stdout)
        with tarfile.open(self.output) as archive:
            actual = {m.name.rstrip("/") for m in archive.getmembers() if m.isfile()}
            expected = {self.bundle.name + "/" + p.relative_to(self.bundle).as_posix()
                        for p in self.bundle.rglob("*") if p.is_file()}
            self.assertEqual(expected, actual)
            for p in self.bundle.rglob("*"):
                if p.is_file():
                    self.assertEqual(p.read_bytes(), archive.extractfile(
                        self.bundle.name + "/" + p.relative_to(self.bundle).as_posix()).read())

    def test_missing_dependency_notice_fails_even_with_recomputed_checksums(self):
        self.node_legal.unlink()
        self.manifest()
        self.assert_rejected(self.invoke())
        self.assertFalse(self.output.exists())
        self.assertFalse(self.checksum.exists())

    def test_changed_runtime_notice_fails_even_with_recomputed_checksums(self):
        (self.bundle / "bun-runtime-licenses/UPSTREAM-NOTICE.txt").write_text("SYNTHETIC replacement")
        self.manifest()
        result = self.invoke()
        self.assert_rejected(result)
        self.assertIn("Bun runtime licensing bytes differ", result.stderr)
        self.assertFalse(self.output.exists())

    def test_missing_native_runtime_license_fails_with_recomputed_checksums(self):
        (self.bundle / "bun-runtime-licenses/native/boringssl/LICENSE").unlink()
        self.manifest()
        result = self.invoke()
        self.assert_rejected(result)
        self.assertIn("boringssl/LICENSE", result.stderr)
        self.assertFalse(self.output.exists())
        self.assertFalse(self.checksum.exists())

    def test_undeclared_dependency_material_is_rejected(self):
        (self.bundle / "node-licenses/private-note.txt").write_text("SYNTHETIC unintended material")
        self.manifest()
        result = self.invoke()
        self.assert_rejected(result)
        self.assertIn("tree differs from its inventory", result.stderr)
        self.assertFalse(self.output.exists())

    def test_existing_archive_is_preserved(self):
        self.output.write_bytes(b"foreign archive")
        result = self.invoke()
        self.assert_rejected(result)
        self.assertEqual(b"foreign archive", self.output.read_bytes())
        self.assertFalse(self.checksum.exists())

    def assert_dangling_is_preserved(self, target):
        missing = self.root / "absent target"
        target.symlink_to(missing)
        result = self.invoke()
        self.assertTrue(target.is_symlink())
        self.assertEqual(str(missing), os.readlink(target))
        self.assertFalse(missing.exists())
        other = self.checksum if target == self.output else self.output
        self.assertFalse(other.exists())
        self.assert_rejected(result)

    def test_dangling_archive_link_is_preserved(self):
        self.assert_dangling_is_preserved(self.output)

    def test_dangling_checksum_link_is_preserved(self):
        self.assert_dangling_is_preserved(self.checksum)

    def assert_late_competitor_is_preserved(self, target, directory=False):
        self.gate_help()
        process = self.start()
        self.addCleanup(self.cleanup_process, process)
        self.await_ready(process)
        if directory:
            target.mkdir()
            (target / "sentinel").write_bytes(b"foreign directory")
        else:
            target.write_bytes(b"foreign output")
        result = self.finish(process)
        if directory:
            self.assertEqual(["sentinel"], sorted(p.name for p in target.iterdir()))
            self.assertEqual(b"foreign directory", (target / "sentinel").read_bytes())
        else:
            self.assertEqual(b"foreign output", target.read_bytes())
        other = self.checksum if target == self.output else self.output
        self.assertFalse(other.exists(), "Failed publication must remove only its own partial pair")
        self.assert_rejected(result)

    def test_archive_created_during_verification_is_preserved(self):
        self.assert_late_competitor_is_preserved(self.output)

    def test_checksum_created_during_verification_is_preserved(self):
        self.assert_late_competitor_is_preserved(self.checksum)

    def test_archive_directory_created_during_verification_is_preserved(self):
        self.assert_late_competitor_is_preserved(self.output, directory=True)

    def test_checksum_directory_created_during_verification_is_preserved(self):
        self.assert_late_competitor_is_preserved(self.checksum, directory=True)


if __name__ == "__main__":
    unittest.main()
