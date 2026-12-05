"""Actual final verifier publication fragment on an owned temporary filesystem.

The occupied target models a writer claiming the name after the verifier's early
check. No Maven, Bun, Java, package build, Provider or complete verifier runs.
"""
import os
from pathlib import Path
import stat
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
VERIFIER = ROOT / "scripts/verify-terminal-product-distribution.sh"
MARKER = 'if [ -n "$verified_output" ]; then\n'


def fragment_from_source(source):
    _, marker, tail = source.rpartition(MARKER)
    if not marker or not tail.rstrip().endswith("fi"):
        raise AssertionError("Original final verifier publication block is required")
    return "set -eu\nbundle=$1\nverified_output=$2\nproject_root=$3\n" + marker + tail


def promotion_fragment():
    return fragment_from_source(VERIFIER.read_text(encoding="utf-8"))


def tree(root):
    return [(str(p.relative_to(root)), p.lstat().st_ino,
             stat.S_IMODE(p.lstat().st_mode), p.read_bytes() if p.is_file() else None)
            for p in sorted(root.rglob("*"))]


@unittest.skipUnless(sys.platform in ("darwin", "linux"), "POSIX distribution platforms")
class TerminalDistributionPromotionTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="longo-directory-promotion-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.source = self.root / "longo-code"
        self.destination = self.root / "verified-output"
        (self.source / "bin").mkdir(parents=True)
        (self.source / "bin/longo").write_bytes(b"owned verified executable\n")
        (self.source / "bin/longo").chmod(0o755)
        (self.source / ".verified-manifest").write_bytes(b"owned manifest\n")
        self.before = tree(self.source)
        self.source_inode = self.source.stat().st_ino

    def invoke(self):
        result = subprocess.run(
            ["/bin/sh", "-c", promotion_fragment(), "terminal-promotion",
             str(self.source), str(self.destination), str(ROOT)],
            env={"PATH": os.defpath, "PYTHONDONTWRITEBYTECODE": "1"},
            capture_output=True, text=True, timeout=10,
        )
        self.publication_observation = {
            "exit_code": result.returncode, "source_exists": self.source.exists(),
            "destination_is_symlink": self.destination.is_symlink(),
            "destination_children": sorted(p.name for p in self.destination.iterdir())
                if self.destination.is_dir() else None,
            "stdout": result.stdout, "stderr": result.stderr,
        }
        return result

    def assert_refused(self):
        result = self.invoke()
        self.assertNotEqual(result.returncode, 0, "An occupied publication target was accepted")
        self.assertNotIn("Verified product bundle promoted", result.stdout)
        self.assertTrue(self.source.is_dir())
        self.assertEqual(self.source.stat().st_ino, self.source_inode)
        self.assertEqual(tree(self.source), self.before)

    def test_new_target_receives_original_directory_and_file_modes(self):
        result = self.invoke()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(self.source.exists())
        self.assertEqual(self.destination.stat().st_ino, self.source_inode)
        self.assertEqual(tree(self.destination), self.before)

    def test_concurrent_regular_file_is_preserved(self):
        self.destination.write_bytes(b"foreign report\n")
        inode = self.destination.stat().st_ino
        self.assert_refused()
        self.assertEqual(self.destination.stat().st_ino, inode)
        self.assertEqual(self.destination.read_bytes(), b"foreign report\n")

    def test_concurrent_empty_directory_is_not_populated(self):
        self.destination.mkdir()
        inode = self.destination.stat().st_ino
        self.assert_refused()
        self.assertEqual(self.destination.stat().st_ino, inode)
        self.assertEqual(list(self.destination.iterdir()), [])

    def test_concurrent_nonempty_directory_is_not_populated(self):
        self.destination.mkdir()
        (self.destination / "foreign.txt").write_bytes(b"foreign entry\n")
        before = tree(self.destination)
        self.assert_refused()
        self.assertEqual(tree(self.destination), before)

    def test_concurrent_directory_link_and_target_are_preserved(self):
        foreign = self.root / "foreign-directory"
        foreign.mkdir()
        (foreign / "foreign.txt").write_bytes(b"foreign entry\n")
        self.destination.symlink_to(foreign, target_is_directory=True)
        inode, before = self.destination.lstat().st_ino, tree(foreign)
        self.assert_refused()
        self.assertTrue(self.destination.is_symlink())
        self.assertEqual(self.destination.lstat().st_ino, inode)
        self.assertEqual(self.destination.readlink(), foreign)
        self.assertEqual(tree(foreign), before)

    def test_concurrent_dangling_link_is_not_replaced_or_followed(self):
        target = self.root / "foreign-missing"
        self.destination.symlink_to(target, target_is_directory=True)
        inode = self.destination.lstat().st_ino
        self.assert_refused()
        self.assertTrue(self.destination.is_symlink())
        self.assertEqual(self.destination.lstat().st_ino, inode)
        self.assertEqual(self.destination.readlink(), target)
        self.assertFalse(target.exists())


if __name__ == "__main__":
    unittest.main(verbosity=2)
