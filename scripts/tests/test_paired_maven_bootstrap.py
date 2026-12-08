"""Exercise the CI Maven fallback without using remote network or user caches."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "ci/run-paired-maven.sh"
VERSION = "3.10.0"
RELATIVE = f"org/apache/maven/apache-maven/{VERSION}/apache-maven-{VERSION}-bin.zip"
URL = f"https://repo.maven.apache.org/maven2/{RELATIVE}"
ARCHIVE = f"https://archive.apache.org/dist/maven/maven-3/{VERSION}/binaries/apache-maven-{VERSION}-bin.zip"
PAYLOAD = b"exact pinned distribution bytes"


class PairedMavenBootstrapTest(unittest.TestCase):
    def setUp(self):
        fixture = tempfile.TemporaryDirectory(prefix="longo-paired-bootstrap-")
        self.addCleanup(fixture.cleanup)
        self.root = Path(fixture.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.events = self.root / "events"
        self.properties = self.root / ".mvn/wrapper/maven-wrapper.properties"
        self.properties.parent.mkdir(parents=True)
        self.properties.write_text(f"distributionUrl={URL}\ndistributionSha256Sum={hashlib.sha256(PAYLOAD).hexdigest()}\n")
        (self.root / "archive").write_bytes(PAYLOAD)
        self.executable(self.root / "mvnw", r"""#!/usr/bin/env python3
import json,os,sys
from pathlib import Path
root=Path.cwd()
with (root/"events").open("a") as f:
    f.write(json.dumps(["mvnw",sys.argv[1:],os.environ.get("MVNW_REPOURL")])+"\n")
if sys.argv[1:]==["--version"]:
    if os.environ["PROBE_STATUS"]=="0":sys.exit(0)
    print(os.environ["PROBE_ERROR"],file=sys.stderr)
    sys.exit(int(os.environ["PROBE_STATUS"]))
if os.environ.get("MVNW_REPOURL"):
    archive=Path(os.environ["MVNW_REPOURL"].removeprefix("file://")) / os.environ["RELATIVE"]
    assert archive.read_bytes()==(root/"archive").read_bytes()
sys.exit(int(os.environ["BUILD_STATUS"]))
""")
        self.executable(self.bin / "curl", r"""#!/usr/bin/env python3
import json,sys,shutil
from pathlib import Path
root=Path.cwd()
with (root/"events").open("a") as f:f.write(json.dumps(["curl",sys.argv[1:]])+"\n")
shutil.copyfile(root/"archive",sys.argv[sys.argv.index("--output")+1])
""")
        # A BSD checksum command need not support GNU --check --strict.
        self.executable(self.bin / "sha256sum", "#!/bin/sh\nexit 64\n")

    def executable(self, path, content):
        path.write_text(content)
        path.chmod(0o700)

    def run_case(self, **overrides):
        env = dict(os.environ, PATH=str(self.bin)+os.pathsep+os.environ["PATH"],
                   PROBE_STATUS="1", PROBE_ERROR="Server returned HTTP response code: 429 for URL: "+URL,
                   BUILD_STATUS="0", RELATIVE=RELATIVE)
        env.pop("MVNW_REPOURL", None)
        env.update(overrides)
        self.events.unlink(missing_ok=True)
        result = subprocess.run(["bash", str(SCRIPT), "-B", "-Dtest=one,two", "verify"],
                                cwd=self.root, env=env, capture_output=True, text=True, timeout=15)
        events = [json.loads(line) for line in self.events.read_text().splitlines()]
        return result, events

    def test_exact_checksum_fallback_uses_original_arguments_and_retires_mirror(self):
        result, events = self.run_case()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual([event[0] for event in events], ["mvnw", "curl", "mvnw"])
        self.assertEqual(events[1][1][-1], ARCHIVE)
        self.assertEqual(events[2][1], ["-B", "-Dtest=one,two", "verify"])
        mirror = Path(events[2][2].removeprefix("file://"))
        self.assertFalse(mirror.exists())

    def test_corrupted_download_never_starts_build(self):
        (self.root / "archive").write_bytes(b"wrong distribution")
        result, events = self.run_case()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual([event[0] for event in events], ["mvnw", "curl"])
        self.assertIn("checksum mismatch", result.stderr)

    def test_normal_wrapper_path_runs_build_once_even_when_build_fails(self):
        result, events = self.run_case(PROBE_STATUS="0", BUILD_STATUS="42")
        self.assertEqual(result.returncode, 42, result.stderr)
        self.assertEqual([event[0] for event in events], ["mvnw", "mvnw"])

    def test_other_failures_do_not_fetch_or_build(self):
        for error in ("ordinary failure", "Server returned HTTP response code: 429 for URL: https://example.invalid/other.zip"):
            result, events = self.run_case(PROBE_ERROR=error, PROBE_STATUS="23")
            self.assertEqual(result.returncode, 23, result.stderr)
            self.assertEqual([event[0] for event in events], ["mvnw"])

    def test_invalid_committed_checksum_does_not_fetch(self):
        self.properties.write_text(f"distributionUrl={URL}\ndistributionSha256Sum=invalid\n")
        result, events = self.run_case()
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual([event[0] for event in events], ["mvnw"])
