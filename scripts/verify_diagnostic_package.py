#!/usr/bin/env python3
"""Exercise already built, exact JAR inputs in distinct recording/offline JVMs. No build or download."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time


def digest(path):
    value = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(65536), b''):
            value.update(block)
    return 'sha256:' + value.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--java', required=True, type=Path)
    parser.add_argument('--classpath-file', required=True, type=Path)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    listing = args.classpath_file.resolve(strict=True)
    jars = [(listing.parent / line).resolve(strict=True) for line in listing.read_text().splitlines() if line]
    if not jars or len(jars) != len(set(jars)) or any(not p.is_file() or p.suffix != '.jar' for p in jars):
        raise ValueError('Exact unique JAR-only classpath required')
    forbidden = ('longo-durable', 'longo-service', 'longo-http',
                 'longo-harness', 'longo-conformance', 'postgresql', 'junit',
                 'longo-openai', 'longo-deepseek', 'longo-testkit')
    if any(any(word in p.name for word in forbidden) for p in jars):
        raise ValueError('Independent Core plus optional diagnostics runtime required')
    requested = args.output.absolute()
    output = requested.parent.resolve(strict=True) / requested.name
    output.mkdir(mode=0o700)
    before = {str(p): {'digest': digest(p), 'bytes': p.stat().st_size} for p in jars}
    (output / 'jars-before.json').write_text(json.dumps(before, indent=2) + '\n')
    commands = []
    environment = {key: os.environ[key] for key in ('PATH', 'HOME', 'TMPDIR', 'LANG', 'LC_ALL', 'JAVA_HOME') if key in os.environ}
    classpath = os.pathsep.join(map(str, jars))
    result = {'validationPassed': False, 'scope': 'controlled-provider-reduction-replay', 'productionQualification': False}

    def run(label, main_class, *arguments, accepted=0):
        command = [str(args.java), '-Xmx128m', '-cp', classpath, main_class, *map(str, arguments)]
        started = time.time()
        process = subprocess.run(command, env=environment, cwd=output, text=True, capture_output=True, timeout=120)
        commands.append({'label': label, 'argv': command, 'startedEpoch': started, 'exitCode': process.returncode})
        (output / (label + '.log')).write_text(process.stdout + process.stderr)
        if process.returncode != accepted:
            raise RuntimeError(label + ' had unexpected exit status')
        return process.stdout

    try:
        run('record', 'example.diagnostics.RecordFailureMain', output)
        recording = json.loads((output / 'recording.json').read_text())
        entries = (output / 'entries.log').read_bytes()
        if entries.decode().splitlines().count('MODEL') != 4 or entries.decode().splitlines().count('TOOL') != 2:
            raise ValueError('Original model/tool entry oracle failed')
        share = (output / 'share.json').read_text()
        if (json.loads(share).get('schema') != 'longo.diagnostic-bundle/v1'
                or 'PRIVATE-LOCAL-PROMPT-AND-TOOL-RESULT' in share or 'PROVIDER_REDUCTION' not in share):
            raise ValueError('Share redaction/diagnosis failed')
        replay = json.loads(run('replay', 'io.github.ohyusu.longo.diagnostics.OfflineReplayMain',
                                output / 'sensitive.json', recording['replayDigest']))
        if (replay.get('schema') != 'longo.provider-replay-report/v1'
                or replay.get('observations') != '2' or replay.get('rejected') != '1' or replay.get('toolBatches') != '1'):
            raise ValueError('Original two-reduction replay oracle failed')
        if replay.get('externalEffectsDispatched') is not False or replay.get('provenance') != 'NOT_AUTHENTICATED':
            raise ValueError('Replay scope declaration failed')
        run('wrong-digest', 'io.github.ohyusu.longo.diagnostics.OfflineReplayMain',
            output / 'sensitive.json', 'sha256:' + '0' * 64, accepted=1)
        refusal = (output / 'wrong-digest.log').read_text()
        if 'java.lang.IllegalArgumentException: Invalid diagnostic material' not in refusal:
            raise ValueError('Wrong digest did not reach the material refusal boundary')
        if (output / 'entries.log').read_bytes() != entries:
            raise ValueError('Offline process changed original provider/tool entry evidence')
        result.update(validationPassed=True, recordedProviderCalls=2, recordedToolCalls=1,
                      comparisonProviderCalls=2, comparisonToolCalls=1, replay=replay,
                      entriesUnchanged=True, runtimeKind='exact-supplied-jars',
                      limitations=['No model quality assessment', 'No full Run/control/target replay',
                                   'Imported historical provenance is not authenticated'])
    finally:
        after = {str(p): {'digest': digest(p), 'bytes': p.stat().st_size} for p in jars}
        result['jarsUnchanged'] = before == after
        result['validationPassed'] = result['validationPassed'] and before == after
        (output / 'jars-after.json').write_text(json.dumps(after, indent=2) + '\n')
        (output / 'commands.json').write_text(json.dumps(commands, indent=2) + '\n')
        (output / 'result.json').write_text(json.dumps(result, indent=2) + '\n')
    if not result['validationPassed']:
        raise RuntimeError('Diagnostic package verification failed')
    print(json.dumps(result, separators=(',', ':')))


if __name__ == '__main__':
    main()
