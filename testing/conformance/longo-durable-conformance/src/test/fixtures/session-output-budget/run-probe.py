"""Compile the current Product Host sources and probe retained output-budget semantics against owned loopback peers."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET
import zipfile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--cfa-build-root', type=Path, required=True)
parser.add_argument('--cf-build-root', type=Path, required=True)
parser.add_argument('--host-source-root', type=Path)
parser.add_argument('--java-home', type=Path, required=True)
parser.add_argument('--javac-home', type=Path)
args = parser.parse_args()
repository = Path(__file__).resolve().parents[7]
source_root = args.host_source_root or repository
target = repository / 'target'
target.mkdir(exist_ok=True)
owned = Path(tempfile.mkdtemp(prefix='session-output-budget-', dir=target))
print('Owned probe output: ' + str(owned), flush=True)
host = Path('product/longo-product-host')
reports = sorted((args.cfa_build_root / host / 'target/surefire-reports').glob('TEST-*.xml'))
if not reports:
    raise RuntimeError('A current Host Maven classpath report is required')
properties = ET.parse(reports[0]).findall('./properties/property')
classpath_evidence = next(item.attrib['value'] for item in properties if item.attrib['name'] == 'java.class.path')
directories = {}
for build in [args.cfa_build_root, args.cf_build_root]:
    for directory in build.glob('**/target/classes'):
        if directory.is_dir():
            artifact = directory.parent.parent.name
            if artifact in directories and directories[artifact] != directory:
                raise RuntimeError('Ambiguous compiled artifact: ' + artifact)
            directories[artifact] = directory

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def tree_hash(path):
    return {str(file.relative_to(path)): sha(file) for file in sorted(path.rglob('*')) if file.is_file()}

inputs, classpath, selected = [], [], set()
for name in classpath_evidence.split(os.pathsep):
    if not name:
        continue
    path = Path(name)
    if path.is_dir():
        if path.name == 'test-classes':
            continue
        if path.name != 'classes':
            raise RuntimeError('Unexpected dependency directory: ' + name)
        artifact, source = path.parent.parent.name, path
    elif any(prefix in path.as_posix() for prefix in ('/io/github/ohyusu/longo/', '/com/alibaba/compileflow/')):
        artifact = path.parent.parent.name
        source = directories.get(artifact)
        if source is None:
            raise RuntimeError('Missing fresh internal classes: ' + artifact)
    else:
        if path.suffix != '.jar' or not path.is_file():
            raise RuntimeError('External dependencies must be existing JARs')
        with zipfile.ZipFile(path) as archive:
            if any(entry.startswith(('io/github/ohyusu/longo/', 'com/alibaba/compileflow/')) for entry in archive.namelist()):
                raise RuntimeError('Internal classes must not come from cached JARs')
        destination = owned / 'external' / path.name
        destination.parent.mkdir(exist_ok=True)
        if destination.exists():
            raise RuntimeError('Duplicate external dependency name')
        digest = sha(path)
        shutil.copyfile(path, destination)
        if sha(path) != digest or sha(destination) != digest:
            raise RuntimeError('External input changed during capture')
        inputs.append({'source': str(path), 'owned': str(destination), 'sha256': digest})
        classpath.append(str(destination))
        continue
    if artifact in selected:
        continue
    selected.add(artifact)
    before = tree_hash(source)
    if not before:
        raise RuntimeError('Empty fresh internal classes: ' + artifact)
    destination = owned / 'input-classes' / artifact
    destination.parent.mkdir(exist_ok=True)
    shutil.copytree(source, destination)
    if tree_hash(source) != before or tree_hash(destination) != before:
        raise RuntimeError('Compiled dependency changed during capture')
    inputs.extend({'source': str(source / name), 'owned': str(destination / name), 'sha256': digest}
                  for name, digest in before.items())
    classpath.append(str(destination))

sources = sorted((source_root / host / 'src/main/java').rglob('*.java'))
if not sources:
    raise RuntimeError('Current Product Host production sources are required')
sources.append(Path(__file__).parent / 'src/main/java/example/outputbudget/SessionOutputBudgetProbe.java')
compile_sources = []
for index, source in enumerate(sources):
    destination = owned / 'sources' / str(index) / source.name
    destination.parent.mkdir(parents=True)
    digest = sha(source)
    shutil.copyfile(source, destination)
    inputs.append({'source': str(source), 'owned': str(destination), 'sha256': digest})
    compile_sources.append(str(destination))
classes = owned / 'classes'
classes.mkdir()
resources = source_root / host / 'src/main/resources'
if resources.exists():
    for source in sorted(resources.rglob('*')):
        if source.is_file():
            destination = classes / source.relative_to(resources)
            destination.parent.mkdir(parents=True, exist_ok=True)
            digest = sha(source)
            shutil.copyfile(source, destination)
            inputs.append({'source': str(source), 'owned': str(destination), 'sha256': digest})

def run(argv, timeout):
    started = time.monotonic()
    process = subprocess.Popen(argv, cwd=owned, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                               text=True, start_new_session=os.name != 'nt')
    expired = False
    try:
        output, error = process.communicate(timeout=timeout)
    except subprocess.TimeoutExpired:
        expired = True
        if os.name == 'nt':
            process.kill()
        else:
            os.killpg(process.pid, signal.SIGKILL)
        output, error = process.communicate(timeout=3)
    return {'argv': argv, 'exitCode': process.returncode, 'hardDeadlineExceeded': expired,
            'elapsedSeconds': round(time.monotonic() - started, 3), 'stdout': output, 'stderr': error}

compiler = args.javac_home or args.java_home
compiled = run([str(compiler / 'bin/javac'), '--release', '17', '-cp', os.pathsep.join(classpath),
                '-d', str(classes), *compile_sources], 45)
observed = None
if compiled['exitCode'] == 0 and not compiled['hardDeadlineExceeded']:
    observed = run([str(args.java_home / 'bin/java'), '-Duser.home=' + str(owned / 'user-home'),
                    '-cp', os.pathsep.join([str(classes), *classpath]),
                    'example.outputbudget.SessionOutputBudgetProbe', str(owned / 'cases')], 40)
stable = all(sha(Path(item['source'])) == item['sha256'] and sha(Path(item['owned'])) == item['sha256'] for item in inputs)
summary = {'ownedDirectory': str(owned), 'scope': 'Current Host source + real catalog reopen + adapter loopback; no live Host or paid Provider',
           'classpathEvidence': str(reports[0]), 'inputs': len(inputs), 'inputsStable': stable,
           'compile': compiled, 'run': observed}
if (owned / 'cases/result.json').is_file():
    summary['observation'] = json.loads((owned / 'cases/result.json').read_text())
(owned / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
(owned / 'input-manifest.jsonl').write_text(''.join(json.dumps(item, sort_keys=True) + '\n' for item in inputs))
print(json.dumps({'inputsStable': stable, 'compileExitCode': compiled['exitCode'],
                  'runExitCode': observed['exitCode'] if observed else None,
                  'observation': summary.get('observation')}, indent=2))
if (not stable or compiled['exitCode'] != 0 or compiled['hardDeadlineExceeded']
        or observed is None or observed['exitCode'] != 0 or observed['hardDeadlineExceeded']):
    raise SystemExit(1)
