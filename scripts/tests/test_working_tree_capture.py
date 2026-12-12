"""Real Git/archive transport regressions; downstream Maven/SDK gates are synthetic."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parents[1]
HELPER = SCRIPTS / 'capture-working-tree.py'
GIT = shutil.which('git')
TAR = shutil.which('tar')
CALLERS = ('verify-release-reproducibility.sh', 'verify-non-snapshot-release.sh')


class WorkingTreeCaptureTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix='longo-working-tree-capture-')
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.repository = self.root / 'repository'
        self.repository.mkdir()
        self.env = {key: value for key, value in os.environ.items() if not key.startswith('GIT_')}
        self.env.update(GIT_CONFIG_NOSYSTEM='1', GIT_CONFIG_SYSTEM='/dev/null',
                        GIT_CONFIG_GLOBAL='/dev/null', GIT_ATTR_NOSYSTEM='1',
                        GIT_OPTIONAL_LOCKS='0', PYTHONDONTWRITEBYTECODE='1')
        self.run_process([GIT, '-c', 'init.templateDir=', 'init', '--quiet'])
        self.write('.gitignore', b'ignored.txt\n')
        self.write('tracked.txt', b'index bytes\n')
        self.write('deleted.txt', b'deleted index entry\n')
        self.run_process([GIT, 'add', '--all'])
        self.write('tracked.txt', b'working-tree bytes\n')
        (self.repository / 'deleted.txt').unlink()
        self.expected = {
            '.gitignore': b'ignored.txt\n',
            'tracked.txt': b'working-tree bytes\n',
            'untracked.txt': b'new source\n',
            'space name.txt': b'space\n',
            'quote"name.txt': b'quote\n',
            'line\nbreak.txt': b'newline\n',
            'back\\slash.txt': b'backslash\n',
            '中文.txt': b'utf8\n',
            '-literal-option.txt': b'literal filename\n',
            'bin/run': b'#!/bin/sh\nexit 0\n',
        }
        for name, data in self.expected.items():
            self.write(name, data, 0o755 if name == 'bin/run' else 0o644)
        self.write('ignored.txt', b'ignored build output\n')

    def write(self, name, data, mode=0o644):
        destination = self.repository / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_bytes(data)
        destination.chmod(mode)

    def run_process(self, argv, expected=0):
        result = subprocess.run(argv, cwd=self.repository, env=self.env,
                                capture_output=True, timeout=40)
        if expected is not None:
            self.assertEqual(result.returncode, expected,
                             result.stderr.decode(errors='replace') + result.stdout.decode(errors='replace'))
        return result

    def capture(self, archive=None, expected=0):
        archive = archive or self.root / 'source.tar'
        return self.run_process([sys.executable, str(HELPER), '--repository', str(self.repository),
                                 '--archive', str(archive)], expected)

    def test_literal_working_tree_bytes_and_modes_survive_actual_tar_extraction(self):
        (self.repository / 'dangling-link').symlink_to('absent-target')
        (self.repository / 'source-link').symlink_to('tracked.txt')
        self.capture()
        archive = self.root / 'source.tar'
        with tarfile.open(archive) as bundle:
            members = bundle.getmembers()
            self.assertEqual({member.name for member in members},
                             set(self.expected) | {'dangling-link', 'source-link'})
            self.assertEqual(len(members), len(self.expected) + 2)
            self.assertTrue(bundle.getmember('dangling-link').issym())
            self.assertEqual(bundle.getmember('dangling-link').linkname, 'absent-target')
        restored = self.root / 'restored'
        restored.mkdir()
        self.run_process([TAR, '-xf', str(archive), '-C', str(restored)])
        for name, data in self.expected.items():
            self.assertEqual((restored / name).read_bytes(), data)
        self.assertEqual(stat.S_IMODE((restored / 'bin/run').stat().st_mode), 0o755)
        self.assertEqual(os.readlink(restored / 'dangling-link'), 'absent-target')
        self.assertEqual(os.readlink(restored / 'source-link'), 'tracked.txt')

    def test_git_failure_preserves_previous_archive(self):
        archive = self.root / 'source.tar'
        archive.write_bytes(b'previous accepted archive')
        shutil.rmtree(self.repository / '.git')
        result = self.capture(archive, expected=None)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(archive.read_bytes(), b'previous accepted archive')
        self.assertEqual(list(self.root.glob('.source.tar.*')), [])

    def test_gitlink_directory_is_rejected_without_recursive_capture(self):
        blob = self.run_process([GIT, 'hash-object', '-w', '--stdin'], expected=0).stdout.strip().decode()
        self.run_process([GIT, 'update-index', '--add', '--cacheinfo', '160000,' + blob + ',nested'])
        self.write('nested/private.txt', b'must not enter the source archive')
        result = self.capture(expected=None)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(b'Unsupported source entry', result.stderr)
        self.assertFalse((self.root / 'source.tar').exists())
        self.assertEqual(list(self.root.glob('.source.tar.*')), [])

    def test_archive_cannot_be_a_new_working_tree_input(self):
        archive = self.repository / 'source.tar'
        result = self.capture(archive, expected=None)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(b'outside the working tree', result.stderr)
        self.assertFalse(archive.exists())

    def test_tested_artifacts_match_both_rebuilds_before_replacing_staging(self):
        self.write('.gitignore', b'ignored.txt\ntarget/\n')
        self.write('scripts/capture-working-tree.py', HELPER.read_bytes())
        self.write('scripts/verify-release-reproducibility.sh', (SCRIPTS / CALLERS[0]).read_bytes())
        self.write('mvnw', b"""#!/bin/sh
case "$*" in
  -v) echo 'Java version: 17.0.1, vendor: test fixture' ;;
  *org.apache.maven.plugins:maven-help-plugin:evaluate*) echo '1.0' ;;
esac
""", 0o755)
        self.write('scripts/verify-release-candidate.sh', b"""#!/bin/sh
set -eu
[ "$ALLOW_SNAPSHOT_RELEASE" = "$EXPECTED_SNAPSHOT" ]
mkdir -p target/release-staging
checksum="$REBUILT_SHA"
if [ "$(pwd -P)" = "$TESTED_ROOT" ]; then checksum="$TESTED_SHA"; fi
echo "$checksum  protocol-javadoc.jar" > target/release-staging/SHA256SUMS
""")
        self.write('scripts/release_artifacts.py', b"""from pathlib import Path
Path('target/release-staging').mkdir(parents=True, exist_ok=True)
""")
        # The fixture compares against pwd -P; macOS temporary roots may have a
        # /var -> /private/var alias. Compare physical identities on every host.
        self.env.update(RUNNER_TEMP=str(self.root), TESTED_ROOT=str(self.repository.resolve()), TESTED_SHA='a' * 64)
        manifest = self.repository / 'target/release-staging/SHA256SUMS'
        for allowed in (None, '0', '1'):
            for rebuilt, status in (('a', 0), ('b', 1)):
                with self.subTest(allowed=allowed, rebuilt=rebuilt):
                    if allowed is None:
                        self.env.pop('ALLOW_SNAPSHOT_RELEASE', None)
                    else:
                        self.env['ALLOW_SNAPSHOT_RELEASE'] = allowed
                    self.env.update(EXPECTED_SNAPSHOT=allowed or '0', REBUILT_SHA=rebuilt * 64)
                    result = self.run_process(['/bin/sh', 'scripts/' + CALLERS[0], '--compare-tested-candidate'],
                                              expected=status)
                    self.assertEqual(manifest.read_text(), 'a' * 64 + '  protocol-javadoc.jar\n')
                    if status:
                        self.assertIn(b'protocol-javadoc.jar', result.stdout)
                        self.assertNotIn(b'Release reproducibility verified:', result.stdout)

    def test_public_release_callers_preserve_literal_working_tree_inputs(self):
        expected = {name: hashlib.sha256(data).hexdigest() for name, data in self.expected.items()}
        oracle = """import hashlib,json,os,pathlib,stat
root=pathlib.Path.cwd()
expected=json.loads(pathlib.Path(os.environ['CAPTURE_EXPECTED']).read_text())
for name,digest in expected.items():
    assert hashlib.sha256((root/name).read_bytes()).hexdigest()==digest,name
assert not (root/'deleted.txt').exists()
assert not (root/'ignored.txt').exists()
assert stat.S_IMODE((root/'bin/run').stat().st_mode)==0o755
stage=root/'target/release-staging';stage.mkdir(parents=True,exist_ok=True)
(stage/'SHA256SUMS').write_text('synthetic source-capture downstream gate\\n')
receipts=root/'target/release-evidence';receipts.mkdir(parents=True,exist_ok=True)
(receipts/'artifact-inventory.json').write_text('[{"synthetic":true}]\\n')
with pathlib.Path(os.environ['CAPTURE_GATE_LOG']).open('a') as log:
    log.write('source-inputs-verified\\n')
"""
        self.write('scripts/source-capture-oracle.py', oracle.encode())
        self.write('mvnw', b"""#!/bin/sh
if [ "$*" != -v ]; then
  launcher_root=$(CDPATH= cd -- "$(dirname "$0")" && pwd -P)
  if [ "$launcher_root" != "$(pwd -P)" ]; then
    echo "Build launcher is outside the frozen source directory" >&2
    exit 41
  fi
fi
case "$*" in
  -v) printf 'Java version: 17.0.1, vendor: SYNTHETIC infrastructure fixture\\n' ;;
  *org.apache.maven.plugins:maven-help-plugin:evaluate*) printf '0.0.0-release-smoke\\n' ;;
  *) exit 0 ;;
esac
""", 0o755)
        self.write('scripts/verify-release-candidate.sh',
                   b'#!/bin/sh\nexec python3 scripts/source-capture-oracle.py\n')
        self.write('scripts/verify-release-consumer.sh', b"""#!/bin/sh
if [ "${CAPTURE_CONSUMER_MODE:-}" = missing-receipt ]; then exit 0; fi
if [ "${CAPTURE_CONSUMER_MODE:-}" = failed-consumer ]; then status=7; else status=0; fi
mkdir -p target/release-evidence/consumer/run-synthetic
printf '{"schema":"cfa.consumer-evidence/1","version":"%s","archiveState":"COMPLETE","consumerExitCode":%s,"files":[{"synthetic":true}]}\\n' "$1" "$status" > target/release-evidence/consumer/run-synthetic/archive.json
exit "$status"
""")
        self.write('scripts/capture-working-tree.py', HELPER.read_bytes())
        for name in ('release_artifacts.py', 'release-modules.txt', 'release-artifact-variants.json'):
            self.write('scripts/' + name, (SCRIPTS / name).read_bytes())
        expected_file = self.root / 'expected.json'
        expected_file.write_text(json.dumps(expected, ensure_ascii=False))
        self.env['CAPTURE_EXPECTED'] = str(expected_file)
        for caller in CALLERS:
            with self.subTest(caller=caller):
                self.write('scripts/' + caller, (SCRIPTS / caller).read_bytes())
                log = self.root / (caller + '.gate.log')
                self.env['CAPTURE_GATE_LOG'] = str(log)
                result = self.run_process(['/bin/sh', str(self.repository / 'scripts' / caller)])
                self.assertEqual(len(log.read_text().splitlines()),
                                 2 if 'reproducibility' in caller else 1)
                shutil.rmtree(self.repository / 'target', ignore_errors=True)
                if 'non-snapshot' in caller:
                    self.assert_retained_evidence(result, 0)

        # The outer gate must preserve the original failure exit, and cannot
        # claim a pass merely because the nested process returned zero.
        for mode, status in [('failed-consumer', 7), ('missing-receipt', 1)]:
            with self.subTest(mode=mode):
                self.env['CAPTURE_CONSUMER_MODE'] = mode
                result = self.run_process(['/bin/sh', str(self.repository / 'scripts' / CALLERS[1])],
                                          expected=status)
                self.assert_retained_evidence(result, status, has_consumer=mode != 'missing-receipt')
                self.assertNotIn(b'Non-SNAPSHOT release path verified:', result.stdout)

    def assert_retained_evidence(self, result, status, *, has_consumer=True):
        prefix = b'Synthetic release evidence retained: '
        paths = [Path(os.fsdecode(line[len(prefix):])) for line in result.stdout.splitlines()
                 if line.startswith(prefix)]
        self.assertEqual(len(paths), 1)
        evidence = paths[0]
        self.assertEqual(evidence.parent, Path('/tmp'))
        self.assertTrue(evidence.name.startswith('longo-non-snapshot.'))
        self.addCleanup(shutil.rmtree, evidence, ignore_errors=True)
        self.assertEqual((evidence/'exit-code').read_text().strip(), str(status))
        self.assertRegex((evidence/'source-archive.sha256').read_text().strip(), r'^[0-9a-f]{64}$')
        self.assertEqual((evidence/'version').read_text().strip(), '0.0.0-release-smoke')
        self.assertEqual((evidence/'receipts/artifact-inventory.json').read_text().strip(),
                         '[{"synthetic":true}]')
        self.assertTrue((evidence/'staging-SHA256SUMS').is_file())
        consumer = evidence/'receipts/consumer/run-synthetic/archive.json'
        if has_consumer:
            self.assertEqual(json.loads(consumer.read_text())['consumerExitCode'], status)
            self.assertFalse((evidence/'source').exists())
            self.assertFalse((evidence/'source.tar').exists())
        else:
            self.assertFalse(consumer.exists())
            self.assertTrue((evidence/'source').is_dir(), "Preserve inputs if evidence export is incomplete")


if __name__ == '__main__':
    unittest.main()
