"""Run the four real controlled example adapters with fresh compiled dependencies and owned loopback peers."""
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
import zipfile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--cfa-build-root', type=Path, required=True)
parser.add_argument('--cf-api-classes', type=Path, required=True)
parser.add_argument('--external-classpath-file', type=Path, required=True)
parser.add_argument('--java-home', type=Path, action='append', required=True)
parser.add_argument('--javac-home', type=Path)
args = parser.parse_args()
root = Path(__file__).resolve().parents[7]
target = root / 'target'
target.mkdir(exist_ok=True)
owned = Path(tempfile.mkdtemp(prefix='controlled-provider-probe-', dir=target))
print('Owned probe output: ' + str(owned), flush=True)
modules = ['longo-api', 'longo-protocol', 'longo-core',
           'longo-harness', 'integrations/compileflow/longo-durable']
model_sources = [
    'examples/managed-child-standalone/host/src/main/java/example/managedchild/ControlledChildModel.java',
    'examples/managed-context-standalone/host/src/main/java/example/managedcontext/ContextApplicationFactory.java',
    'examples/managed-memory-standalone/host/src/main/java/example/managedmemory/ControlledMemoryModel.java',
    'examples/managed-summary-standalone/host/src/main/java/example/managedsummary/ControlledSummaryModel.java',
    'services/longo-service/src/main/java/io/github/ohyusu/longo/service/application/ManagedApplicationFactory.java',
]
probe_path = str(Path(__file__).resolve().parent.relative_to(root) / 'src/main/java/example/managedcontext/ControlledModelDeadlineProbe.java')
model_sources.append(probe_path)

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def files(path):
    return {str(file.relative_to(path)): sha(file) for file in sorted(path.rglob('*')) if file.is_file()}

inputs, classpath = [], []
for index, source in enumerate([args.cfa_build_root / module / 'target/classes' for module in modules]
                               + [args.cf_api_classes]):
    before = files(source)
    if not before:
        raise RuntimeError('Missing fresh compiled classes: ' + str(source))
    destination = owned / f'input-classes-{index}'
    shutil.copytree(source, destination)
    if files(source) != before or files(destination) != before:
        raise RuntimeError('Compiled dependency changed while being captured')
    classpath.append(str(destination))
    inputs.extend({'source': str(source / name), 'owned': str(destination / name), 'sha256': digest}
                  for name, digest in before.items())
external = args.external_classpath_file.read_text().strip().split(os.pathsep)
for index, name in enumerate(external):
    source = Path(name)
    if not source.is_file() or source.suffix != '.jar':
        raise RuntimeError('External classpath must contain existing JARs only')
    with zipfile.ZipFile(source) as archive:
        if any(name.startswith(('io/github/ohyusu/longo/', 'com/alibaba/compileflow/')) for name in archive.namelist()):
            raise RuntimeError('CF/Longo dependencies must use the supplied fresh class directories')
    destination = owned / f'external-{index}-{source.name}'
    digest = sha(source)
    shutil.copyfile(source, destination)
    if sha(source) != digest or sha(destination) != digest:
        raise RuntimeError('External dependency changed while being captured')
    classpath.append(str(destination))
    inputs.append({'source': str(source), 'owned': str(destination), 'sha256': digest})

source_before, compile_sources = {}, []
for name in model_sources:
    source = root / name
    destination = owned / 'src' / name
    destination.parent.mkdir(parents=True, exist_ok=True)
    source_before[name] = sha(source)
    shutil.copyfile(source, destination)
    if sha(destination) != source_before[name]:
        raise RuntimeError('Source changed while being captured')
    compile_sources.append(str(destination))
    inputs.append({'source': str(source), 'owned': str(destination), 'sha256': source_before[name]})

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

classes = owned / 'classes'
classes.mkdir()
compiler = args.javac_home or args.java_home[0]
compiled = run([str(compiler / 'bin/javac'), '--release', '17', '-cp', os.pathsep.join(classpath),
                '-d', str(classes), *compile_sources], 30)
runs = []
deadline = time.monotonic() + 120 * len(args.java_home)
if compiled['exitCode'] == 0 and not compiled['hardDeadlineExceeded']:
    for java_home in args.java_home:
        for model in ['child', 'context', 'memory', 'summary']:
            scenarios = ['complete', 'limit-exact', 'overflow', 'headers-deadline', 'body-deadline',
                         'token-cancel', 'future-cancel', 'close']
            if model == 'child':
                scenarios += ['body-deadline-callback', 'token-cancel-callback', 'future-cancel-callback']
            for scenario in scenarios:
                remaining = deadline - time.monotonic()
                if remaining < 4:
                    raise RuntimeError('Whole owned probe deadline exhausted')
                case = owned / 'cases' / str(len(runs))
                result = run([str(java_home / 'bin/java'), '-cp', os.pathsep.join([str(classes), *classpath]),
                              'example.managedcontext.ControlledModelDeadlineProbe', model, scenario, str(case)],
                             min(10, remaining - 3))
                result.update(javaHome=str(java_home), model=model, scenario=scenario)
                if (case / 'result.json').exists():
                    result['observation'] = json.loads((case / 'result.json').read_text())
                runs.append(result)
                print(json.dumps({key: value for key, value in result.items()
                                  if key in ('javaHome', 'model', 'scenario', 'exitCode', 'hardDeadlineExceeded')}), flush=True)

stable = source_before == {name: sha(root / name) for name in model_sources} and all(
    sha(Path(item['owned'])) == item['sha256'] for item in inputs)
counts = {str(home): {'expected': 35, 'executed': sum(run['javaHome'] == str(home) for run in runs),
                     'passed': sum(run['javaHome'] == str(home) and run['exitCode'] == 0
                                   and not run['hardDeadlineExceeded'] for run in runs)}
          for home in args.java_home}
summary = {'ownedDirectory': str(owned), 'scope': 'Four actual controlled model adapters; no CF runtime or PG',
           'sourceBefore': source_before, 'inputsStable': stable, 'compile': compiled, 'runtimeCounts': counts, 'runs': runs}
(owned / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
(owned / 'input-manifest.jsonl').write_text(''.join(json.dumps(item, sort_keys=True) + '\n' for item in inputs))
print(json.dumps({'inputsStable': stable, 'runtimeCounts': counts}, indent=2))
if (not stable or compiled['exitCode'] != 0 or compiled['hardDeadlineExceeded']
        or len(runs) != 35 * len(args.java_home)
        or any(run['exitCode'] != 0 or run['hardDeadlineExceeded'] for run in runs)):
    raise SystemExit(1)
