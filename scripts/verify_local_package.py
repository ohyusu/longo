#!/usr/bin/env python3
"""Build and consume the same standalone Local scenario over Direct and HTTP, outside checkout."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import zipfile


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def sha(path):
    value = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            value.update(block)
    return value.hexdigest()


def write(path, value):
    path.write_text(json.dumps(value, sort_keys=True, indent=2) + '\n')


def run(command, cwd, env, log, timeout):
    result = subprocess.run(command, cwd=cwd, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout)
    log.write_bytes(result.stdout)
    require(result.returncode == 0, 'COMMAND_FAILED:' + log.name)
    return result.stdout


def check_jars(paths, direct):
    forbidden = ('compileflow-durable', 'longo-durable', 'longo-service', 'compileflow-tbbpm',
                 'compileflow-bpmn', 'compileflow-engine', 'compileflow-runtime', 'spring-', 'postgresql', 'mysql', 'h2-',
                 'flyway', 'junit', 'assertj', 'mockito', 'testkit', 'conformance', '-tests.jar')
    forbidden_classes = ('com/alibaba/compileflow/engine/', 'com/alibaba/compileflow/runtime/', 'org/postgresql/',
                         'com/mysql/', 'org/h2/', 'org/junit/', 'org/assertj/', 'org/mockito/')
    if direct:
        forbidden += ('longo-http', 'longo-client')
        forbidden_classes += ('io/github/ohyusu/longo/http/', 'io/github/ohyusu/longo/client/')
    for path in paths:
        require(path.suffix == '.jar' and path.is_file() and not any(word in path.name for word in forbidden), 'FORBIDDEN_RUNTIME_DEPENDENCY')
        with zipfile.ZipFile(path) as jar:
            names = jar.namelist()
            if 'META-INF/MANIFEST.MF' in names:
                physical = jar.read('META-INF/MANIFEST.MF').decode('utf-8').replace('\r\n', '\n').split('\n')
                unfolded = []
                for line in physical:
                    if line.startswith(' '):
                        require(bool(unfolded), 'INVALID_MANIFEST_CONTINUATION')
                        unfolded[-1] += line[1:]
                    else:
                        unfolded.append(line)
                require(not any(line.partition(':')[0].lower() == 'class-path' and line.partition(':')[2].strip()
                                for line in unfolded), 'IMPLICIT_MANIFEST_CLASSPATH_FORBIDDEN')
            require(not any(name.endswith('.class') and name.startswith(forbidden_classes) for name in names), 'FORBIDDEN_RUNTIME_CLASS')
            require(not any(name.endswith('.class') and name.startswith('com/alibaba/compileflow/')
                            for name in names), 'CF_CLASS_IN_LOCAL_RUNTIME')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--maven', default='mvn')
    parser.add_argument('--pause-only', action='store_true', help='Run only the explicit profile-three Direct/HTTP pause trace')
    parser.add_argument('maven_arguments', nargs=argparse.REMAINDER)
    args = parser.parse_args()
    repo = Path(__file__).resolve().parents[1]
    output = args.output.absolute()
    require(not output.exists() and not output.is_symlink(), 'NEW_OUTPUT_REQUIRED')
    output = output.parent.resolve(strict=True) / output.name
    require(not output.is_relative_to(repo) and ':' not in str(output) and '\n' not in str(output), 'EXTERNAL_OUTPUT_REQUIRED')
    require(shutil.disk_usage(output.parent).free >= 160 * 1024**2, 'INSUFFICIENT_SPACE')
    output.mkdir()
    evidence = output / 'evidence'; evidence.mkdir()
    source = output / 'consumer-source'
    shutil.copytree(repo / 'examples/local-session-standalone', source,
                    ignore=shutil.ignore_patterns('target', '.idea', '.DS_Store'))
    resources = source / 'src/main/resources/META-INF'; resources.mkdir(parents=True, exist_ok=True)
    for name in ('LICENSE', 'NOTICE'):
        shutil.copyfile(repo / name, resources / name)
    source_hashes = {str(p.relative_to(source)): sha(p) for p in sorted(source.rglob('*')) if p.is_file()}
    source_hashes['verifier.py'] = sha(Path(__file__))
    write(evidence / 'source-files.json', source_hashes)
    runtime = output / 'runtime'; (runtime / 'lib').mkdir(parents=True)
    options = args.maven_arguments[1:] if args.maven_arguments[:1] == ['--'] else args.maven_arguments
    require(not any(item.startswith('-DskipTests') for item in options), 'NO_TEST_SKIP_SWITCH')
    command = [args.maven, *options, 'package', 'dependency:copy-dependencies', '-DincludeScope=runtime',
               '-Dmdep.prependGroupId=true', '-DoutputDirectory=' + str(runtime / 'lib')]
    write(evidence / 'build-command.json', {'cwd': str(source), 'command': command})
    # Build uses the caller's explicit Maven settings/repository. Consumer JVMs do not inherit credentials.
    run(command, source, os.environ.copy(), evidence / 'build.log', 300)
    shutil.copyfile(source / 'target/local-session-consumer-1.0.0.jar', runtime / 'lib/io.github.ohyusu.longo.examples.local-session-consumer-1.0.0.jar')
    for name in ('README.md', 'README.zh.md'):
        shutil.copyfile(source / name, runtime / name)
    jars = sorted((runtime / 'lib').glob('*.jar'))
    require(jars and any('longo-http-' in p.name for p in jars) and any('longo-client-' in p.name for p in jars), 'HTTP_ARTIFACTS_MISSING')
    direct = [p for p in jars if 'longo-http-' not in p.name and 'longo-client-' not in p.name]
    check_jars(jars, False); check_jars(direct, True)
    (runtime / 'bin').mkdir()
    for mode, paths, main_class in [('direct', direct, 'example.local.DirectMain'), ('http', jars, 'example.local.HttpMain'),
                                   ('resources', direct, 'example.local.SessionResourceMain'),
                                   ('continuous-direct', direct, 'example.local.ContinuousDirectMain'),
                                   ('continuous-http', jars, 'example.local.ContinuousHttpMain'),
                                   ('pause-direct', direct, 'example.local.PauseMain direct'),
                                   ('pause-http', jars, 'example.local.PauseMain http')]:
        entries = [str(p.relative_to(runtime)) for p in paths]
        (runtime / (mode + '.classpath')).write_text('\n'.join(entries) + '\n')
        launcher = runtime / 'bin' / ('local-' + mode)
        launcher.write_text('#!/bin/sh\nset -eu\nroot=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)\nclasspath=\n'
                            + 'while IFS= read -r item; do\n  [ -n "$item" ] || continue\n  classpath="${classpath:+$classpath:}$root/$item"\n'
                            + 'done < "$root/' + mode + '.classpath"\nexec "${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$classpath" ' + main_class + ' "$@"\n')
        launcher.chmod(0o755)
    manifest = {str(p.relative_to(runtime)): sha(p) for p in sorted(runtime.rglob('*')) if p.is_file()}
    write(runtime / 'package.sha256.json', manifest); write(evidence / 'runtime-files.json', manifest)
    env = {key: value for key, value in os.environ.items() if key in {'PATH', 'JAVA_HOME', 'LANG', 'LC_ALL', 'TZ', 'TMPDIR', 'HOME'}}
    results = {}
    try:
        if args.pause_only:
            pause_results = {}
            for mode in ('pause-direct', 'pause-http'):
                cwd = output / ('run-' + mode); cwd.mkdir()
                result_bytes = run([str(runtime / 'bin' / ('local-' + mode))], cwd, env, evidence / (mode + '.log'), 90)
                lines = [line for line in result_bytes.splitlines() if line.startswith(b'{')]
                require(len(lines) == 1, 'ONE_PAUSE_RESULT_REQUIRED')
                result = json.loads(lines[0]); write(evidence / (mode + '.json'), result)
                require(result.get('passed') is True and result.get('capabilities') == ['SESSION_UPDATES', 'TURN_PAUSE'], 'PAUSE_CONSUMER_DID_NOT_PASS')
                require(result.get('driver') == mode.removeprefix('pause-').upper(), 'PAUSE_DRIVER_MISMATCH')
                if mode == 'pause-http':
                    require(result.get('httpCurrentAuthorityChecked') is True, 'CURRENT_AUTHORITY_NOT_CHECKED')
                pause_results[mode] = {k: v for k, v in result.items() if k not in {'driver', 'httpCurrentAuthorityChecked'}}
            require(pause_results['pause-direct'] == pause_results['pause-http'], 'PAUSE_DRIVER_SEMANTICS_DIFFER')
            require(all(sha(runtime / name) == value for name, value in manifest.items()), 'RUNTIME_BYTES_CHANGED')
            versions = {}
            for jar_path in jars:
                with zipfile.ZipFile(jar_path) as jar:
                    for name in jar.namelist():
                        if name.startswith('META-INF/maven/io.github.ohyusu.longo/') and name.endswith('/pom.properties'):
                            properties = dict(line.split('=', 1) for line in jar.read(name).decode('utf-8').splitlines()
                                              if '=' in line and not line.startswith('#'))
                            versions[properties['artifactId']] = properties['version']
            final = {'passed': True, 'drivers': ['DIRECT', 'HTTP'], 'sameScenario': True,
                     'semanticResultsEqual': True, 'directJars': len(direct), 'httpJars': len(jars),
                     'runtimeBytes': sum(p.stat().st_size for p in jars), 'artifactVersions': versions,
                     'runtimeManifestSha256': sha(runtime / 'package.sha256.json'),
                     'qualification': 'BOUNDED_LOCAL_PAUSE_CONSUMPTION_ONLY', 'pause': pause_results['pause-direct']}
            write(output / 'result.json', final); print(json.dumps(final, sort_keys=True)); return
        for mode in ('direct', 'http'):
            cwd = output / ('run-' + mode); cwd.mkdir()
            output_bytes = run([str(runtime / 'bin' / ('local-' + mode))], cwd, env, evidence / (mode + '.log'), 90)
            lines = [line for line in output_bytes.splitlines() if line.startswith(b'{')]
            require(len(lines) == 1, 'ONE_CONSUMER_RESULT_REQUIRED')
            result = json.loads(lines[0]); write(evidence / (mode + '.json'), result)
            require(result['passed'] is True and result['driver'] == mode.upper(), 'CONSUMER_DID_NOT_PASS')
            results[mode] = {key: value for key, value in result.items() if key != 'driver'}
        require(results['direct'] == results['http'], 'DRIVER_SEMANTICS_DIFFER')
        resource_cwd = output / 'run-resources'; resource_cwd.mkdir()
        resource_bytes = run([str(runtime / 'bin/local-resources')], resource_cwd, env, evidence / 'resources.log', 90)
        resource_lines = [line for line in resource_bytes.splitlines() if line.startswith(b'{')]
        require(len(resource_lines) == 1, 'ONE_RESOURCE_RESULT_REQUIRED')
        resource_result = json.loads(resource_lines[0]); write(evidence / 'resources.json', resource_result)
        require(resource_result.get('passed') is True and resource_result.get('driver') == 'SESSION_RESOURCE_OWNER',
                'RESOURCE_OWNERSHIP_DID_NOT_PASS')
        continuous_results = {}
        for mode in ('continuous-direct', 'continuous-http'):
            cwd = output / ('run-' + mode); cwd.mkdir()
            result_bytes = run([str(runtime / 'bin' / ('local-' + mode))], cwd, env, evidence / (mode + '.log'), 225)
            lines = [line for line in result_bytes.splitlines() if line.startswith(b'{')]
            require(len(lines) == 1, 'ONE_CONTINUOUS_RESULT_REQUIRED')
            result = json.loads(lines[0]); write(evidence / (mode + '.json'), result)
            require(result.get('passed') is True, 'CONTINUOUS_OBSERVATION_DID_NOT_PASS')
            continuous_results[mode] = {key: value for key, value in result.items() if key != 'driver'}
            shutil.copyfile(cwd / 'continuous-evidence.json', evidence / (mode + '-facts.json'))
        require(continuous_results['continuous-direct'] == continuous_results['continuous-http'],
                'CONTINUOUS_DRIVER_SEMANTICS_DIFFER')
        require(all(sha(runtime / name) == value for name, value in manifest.items()), 'RUNTIME_BYTES_CHANGED')
        final = {'passed': True, 'drivers': ['DIRECT', 'HTTP'], 'sameScenario': True, 'semanticResultsEqual': True,
                 'directJars': len(direct), 'httpJars': len(jars), 'runtimeBytes': sum(p.stat().st_size for p in jars),
                 'sourceFiles': len(source_hashes), 'runtimeManifestSha256': sha(runtime / 'package.sha256.json'),
                 'qualification': 'BOUNDED_LOCAL_CONSUMPTION_ONLY', 'sessionResourceClose': 'BOUNDED_OWNER_SCENARIO_PASSED',
                 'streamAdoptionBoundary': results['direct']['streamAdoptionBoundary'],
                 'continuousObservation': continuous_results['continuous-direct']}
        write(output / 'result.json', final)
        print(json.dumps(final, sort_keys=True))
    except BaseException:
        write(output / 'result.json', {'passed': False, 'completedDrivers': list(results), 'qualification': 'NOT_GRANTED'})
        raise


if __name__ == '__main__':
    try:
        main()
    except Exception as failure:
        print('LOCAL_PACKAGE_CONSUMER_FAILED:' + type(failure).__name__, file=sys.stderr)
        sys.exit(1)
