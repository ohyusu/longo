"""Offline contracts for the complete Maven Wrapper with controlled tool boundaries."""
from pathlib import Path
import gzip
import hashlib
import io
import json
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile


ROOT = Path(__file__).resolve().parents[2]


class MavenWrapperBootstrap(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if os.name != "posix":
            raise RuntimeError("These shell-wrapper contracts require a POSIX host")
        cls.python = str(Path(sys.executable).resolve())
        if any(char.isspace() for char in cls.python):
            raise RuntimeError("The fixture interpreter path must support a direct shebang")
        cls.real_tools = {}
        for name in ("sh", "uname", "dirname", "basename", "tr", "mktemp",
                     "mkdir", "mv", "rm", "ls", "unzip", "tar"):
            found = shutil.which(name)
            if not found:
                raise RuntimeError("Required local fixture tool is missing: " + name)
            cls.real_tools[name] = str(Path(found).resolve())
        cls.checksum_tool = next(
            (name for name in ("sha256sum", "shasum") if shutil.which(name)), None
        )
        if not cls.checksum_tool:
            raise RuntimeError("A real sha256sum or shasum is required")
        cls.real_tools[cls.checksum_tool] = str(
            Path(shutil.which(cls.checksum_tool)).resolve()
        )
        if "HOME" not in os.environ:
            raise RuntimeError("The parent HOME value must be preserved")
        print(json.dumps({
            "fixture_tools": cls.real_tools,
            "python": cls.python,
            "source_sha256": hashlib.sha256((ROOT / "mvnw").read_bytes()).hexdigest(),
            "network": "No real downloader is present in the child PATH",
        }, sort_keys=True), flush=True)

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="mvnw-contract-")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.project = self.root / "project"
        self.project.mkdir()
        self.wrapper = self.project / "mvnw"
        self.wrapper.write_bytes((ROOT / "mvnw").read_bytes())
        self.cache = self.root / "maven-user-home"
        self.temp = self.root / "download-temp"
        self.temp.mkdir()
        self.events_path = self.root / "events.jsonl"
        self.events_path.touch()
        self.url = (
            "https://wrapper-fixture.invalid/org/apache/maven/apache-maven/"
            "fixture/apache-maven-fixture-bin.zip"
        )
        self.zip_path = self.root / "fixture.zip"
        self.tar_path = self.root / "fixture.tar.gz"
        fake_maven = (
            "#!" + self.python + "\n"
            "import json, os, pathlib, sys\n"
            "event = {'kind': 'mvn', 'argv': sys.argv[1:], 'executable': sys.argv[0]}\n"
            "with pathlib.Path(os.environ['WRAPPER_FIXTURE_EVENTS']).open('a') as out:\n"
            "    out.write(json.dumps(event, sort_keys=True) + '\\n')\n"
            "print('fixture-mvn:' + json.dumps(sys.argv[1:]))\n"
        ).encode("utf-8")
        entry_name = "apache-maven-fixture/bin/mvn"
        entry = zipfile.ZipInfo(entry_name, date_time=(2020, 1, 1, 0, 0, 0))
        entry.create_system = 3
        entry.external_attr = 0o100755 << 16
        with zipfile.ZipFile(self.zip_path, "w") as archive:
            archive.writestr(entry, fake_maven)
        with self.tar_path.open("wb") as raw:
            with gzip.GzipFile(filename="", fileobj=raw, mode="wb", mtime=0) as zipped:
                with tarfile.open(fileobj=zipped, mode="w") as archive:
                    entry = tarfile.TarInfo(entry_name)
                    entry.mode = 0o755
                    entry.mtime = 0
                    entry.size = len(fake_maven)
                    archive.addfile(entry, io.BytesIO(fake_maven))
        self.zip_sha256 = hashlib.sha256(self.zip_path.read_bytes()).hexdigest()
        self.tar_sha256 = hashlib.sha256(self.tar_path.read_bytes()).hexdigest()
        self.assertNotEqual(self.zip_sha256, self.tar_sha256)
        self.properties = self.project / ".mvn/wrapper/maven-wrapper.properties"
        self.properties.parent.mkdir(parents=True)
        self._configure(self.zip_sha256)

    def _configure(self, digest):
        self.properties.write_text(
            "wrapperVersion=3.3.4\n"
            "distributionType=only-script\n"
            "distributionUrl=" + self.url + "\n"
            "distributionSha256Sum=" + digest + "\n",
            encoding="utf-8",
        )

    def _tool_path(self, with_unzip):
        directory = self.root / ("tools-with-unzip" if with_unzip else "tools-no-unzip")
        if directory.exists():
            return directory
        directory.mkdir()
        for name in ("uname", "dirname", "basename", "tr",
                     "mkdir", "mv", "rm", "ls"):
            (directory / name).symlink_to(self.real_tools[name])
        shim = (
            "#!" + self.python + "\n"
            "import json, os, pathlib, shutil, subprocess, sys\n"
            "tools = " + repr(self.real_tools) + "\n"
            "name = pathlib.Path(sys.argv[0]).name\n"
            "args = sys.argv[1:]\n"
            "def record(event):\n"
            "    with pathlib.Path(os.environ['WRAPPER_FIXTURE_EVENTS']).open('a') as out:\n"
            "        out.write(json.dumps(event, sort_keys=True) + '\\n')\n"
            "if name == 'mktemp':\n"
            "    if args != ['-d']:\n"
            "        raise SystemExit('Unexpected controlled mktemp arguments')\n"
            "    template = str(pathlib.Path(os.environ['TMPDIR']) / 'mvnw.XXXXXXXXXX')\n"
            "    result = subprocess.run([tools[name], '-d', template],\n"
            "                            text=True, capture_output=True, timeout=5)\n"
            "    if result.returncode == 0:\n"
            "        record({'kind': 'temporary-directory', 'path': result.stdout.strip()})\n"
            "    sys.stdout.write(result.stdout)\n"
            "    sys.stderr.write(result.stderr)\n"
            "    raise SystemExit(result.returncode)\n"
            "elif name == 'wget':\n"
            "    if args[:1] == ['--quiet']:\n"
            "        args = args[1:]\n"
            "    if len(args) != 3 or args[1] != '-O':\n"
            "        raise SystemExit('Unexpected controlled wget arguments')\n"
            "    url = os.environ['WRAPPER_FIXTURE_URL']\n"
            "    candidates = {url: os.environ['WRAPPER_FIXTURE_ZIP'],\n"
            "                  url[:-4] + '.tar.gz': os.environ['WRAPPER_FIXTURE_TAR']}\n"
            "    if args[0] not in candidates:\n"
            "        raise SystemExit('Unexpected controlled distribution URL')\n"
            "    source = candidates[args[0]]\n"
            "    record({'kind': 'download', 'url': args[0], 'source': source})\n"
            "    shutil.copyfile(source, args[2])\n"
            "else:\n"
            "    kind = 'extract' if name in ('unzip', 'tar') else 'checksum'\n"
            "    record({'kind': kind, 'tool': name, 'argv': args})\n"
            "    os.execv(tools[name], [tools[name], *args])\n"
        )
        for name in ("mktemp", "wget", "tar", self.checksum_tool, *(("unzip",) if with_unzip else ())):
            path = directory / name
            path.write_text(shim, encoding="utf-8")
            path.chmod(0o755)
        return directory

    def _events(self):
        return [json.loads(line) for line in self.events_path.read_text().splitlines()]

    def _run(self, label, with_unzip, args):
        previous_count = len(self._events())
        environment = {
            "PATH": str(self._tool_path(with_unzip)),
            "PYTHONNOUSERSITE": "1",
            "PYTHONDONTWRITEBYTECODE": "1",
            "HOME": os.environ["HOME"],
            "MAVEN_USER_HOME": str(self.cache),
            "TMPDIR": str(self.temp),
            "WRAPPER_FIXTURE_EVENTS": str(self.events_path),
            "WRAPPER_FIXTURE_URL": self.url,
            "WRAPPER_FIXTURE_ZIP": str(self.zip_path),
            "WRAPPER_FIXTURE_TAR": str(self.tar_path),
        }
        result = subprocess.run(
            [self.real_tools["sh"], str(self.wrapper), *args],
            cwd=self.project, env=environment, text=True, capture_output=True, timeout=15,
        )
        events = self._events()[previous_count:]
        remaining = sorted(path.name for path in self.temp.iterdir())
        print(json.dumps({
            "case": self._testMethodName, "phase": label,
            "with_unzip": with_unzip, "returncode": result.returncode,
            "stdout": result.stdout, "stderr": result.stderr, "events": events,
            "fixture_zip_sha256": self.zip_sha256,
            "fixture_tar_sha256": self.tar_sha256,
            "download_temp_remaining": remaining,
        }, sort_keys=True), flush=True)
        for event in events:
            if event["kind"] == "temporary-directory":
                self.assertEqual(Path(event["path"]).resolve().parent, self.temp.resolve())
        self.assertEqual(remaining, [], "Wrapper must clean its owned download directory")
        return result, events

    def test_missing_unzip_rejects_before_any_download(self):
        result, events = self._run("cold-no-unzip", False, ["--version"])
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn("unzip", result.stderr.lower())
        self.assertIn("required", result.stderr.lower())
        self.assertNotIn("compromised", result.stderr.lower())
        self.assertEqual(events, [], "Missing extraction tool must fail before download")

    def test_existing_cache_preserves_arguments_without_unzip(self):
        warm, warm_events = self._run("prepare-real-fixture-cache", True, ["--version"])
        self.assertEqual(warm.returncode, 0, warm.stderr)
        self.assertEqual(
            [event["kind"] for event in warm_events],
            ["temporary-directory", "download", "checksum", "extract", "mvn"],
        )
        args = ["-B", "value with spaces", "", "$literal;*"]
        result, events = self._run("existing-cache-no-unzip", False, args)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual([event["kind"] for event in events], ["mvn"])
        self.assertEqual(events[0]["argv"], args)
        self.assertEqual(events[0]["executable"], warm_events[-1]["executable"])

    def test_valid_pinned_zip_installs_and_executes_fixture_maven(self):
        args = ["--version", "one two", ""]
        result, events = self._run("valid-zip", True, args)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(
            [event["kind"] for event in events],
            ["temporary-directory", "download", "checksum", "extract", "mvn"],
        )
        self.assertEqual(events[1]["url"], self.url)
        self.assertEqual(events[3]["tool"], "unzip")
        self.assertEqual(events[4]["argv"], args)
        self.assertEqual(result.stdout.strip(), "fixture-mvn:" + json.dumps(args))

    def test_invalid_zip_digest_rejects_before_extract_or_exec(self):
        self._configure("0" * 64)
        result, events = self._run("bad-zip-digest", True, ["--version"])
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn("SHA-256", result.stderr)
        self.assertEqual(
            [event["kind"] for event in events], ["temporary-directory", "download", "checksum"]
        )
        self.assertEqual(events[1]["url"], self.url)


if __name__ == "__main__":
    unittest.main()
