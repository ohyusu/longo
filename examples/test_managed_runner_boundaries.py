#!/usr/bin/env python3
"""Controlled runner regressions: no subprocess, JVM, database, model, or sleep."""
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import signal
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock
import zipfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent
SPECS = (
    ('child', 'managed-child-standalone/host/tools/run_example.py', 35),
    ('context', 'managed-context-standalone/host/tools/run_independent.py', 30),
    ('summary', 'managed-summary-standalone/host/tools/run_summary.py', 30),
)
MODULES = []
for name, relative, grace in SPECS:
    spec = importlib.util.spec_from_file_location('controlled_runner_' + name, ROOT / relative)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    MODULES.append((name, module, grace))


class Clock:
    def __init__(self):
        self.now = 0.0
    def __call__(self):
        return self.now


class Child:
    def __init__(self, clock, pid=1001, actions=(), on_exit=lambda child: None):
        self.clock, self.pid, self.actions = clock, pid, list(actions)
        self.on_exit = on_exit
        self.returncode = None
        self.waits, self.signals, self.kills = [], [], 0
        self.kill_actions = []
    def poll(self):
        return self.returncode
    def send_signal(self, value):
        self.signals.append(value)
    def kill(self):
        self.kills += 1
        if self.kill_actions:
            delay, failure = self.kill_actions.pop(0)
            self.clock.now += delay
            raise failure
    def wait(self, timeout):
        self.waits.append(timeout)
        if self.actions:
            delay, outcome = self.actions.pop(0)
            self.clock.now += delay
            if outcome == 'timeout':
                raise subprocess.TimeoutExpired('controlled-child', timeout)
            if isinstance(outcome, BaseException):
                raise outcome
        else:
            self.clock.now += min(1, timeout / 2)
        self.returncode = 0 if not self.kills else -signal.SIGKILL
        self.on_exit(self)
        return self.returncode


class Trajectory:
    """Creates only temporary evidence; every command/process is controlled in memory."""
    def __init__(self, root, name, module, grace, primary=None, cleanup_mode=None):
        self.root, self.name, self.module, self.grace = root, name, module, grace
        self.primary, self.cleanup_mode = primary, cleanup_mode
        self.clock, self.children = Clock(), {}
        self.out = root / 'run'
        self.java = root / 'java'
        self.java.write_bytes(b'controlled executable identity only')
        password = root / 'password'
        password.write_text('controlled-only')
        host = root / 'host.jar'
        client = root / 'client.jar'
        for path, main in ((host, module.HOST), (client, module.CLIENT)):
            with zipfile.ZipFile(path, 'w') as archive:
                archive.writestr(main.replace('.', '/') + '.class', b'controlled')
        host_cp, client_cp = root / 'host.cp', root / 'client.cp'
        host_cp.write_text(str(host)); client_cp.write_text(str(client))
        schema = 'example.managed-child-run/1' if name == 'child' else 'example.' + name + '-independent-run/1'
        self.config = root / 'config.json'
        self.config.write_text(json.dumps(dict(schema=schema, java=str(self.java),
            hostClasspathFile=str(host_cp), clientClasspathFile=str(client_cp),
            jdbcUrl='jdbc:postgresql://127.0.0.1:54321/cfa_' + name + '_public_controlled',
            jdbcUser='controlled', jdbcPasswordFile=str(password))))
    def exited(self, stage, child):
        if stage == 'peer':
            (self.out/'peer-evidence/result.json').write_text(json.dumps({'passed': True}))
        elif stage.startswith('host') and not child.kills and self.name != 'child':
            (self.out/'controls'/('host-resources-closed-' + str(child.pid) + '.json')).write_text(json.dumps(
                dict(schema='example.managed-' + self.name + '-stop/1', pid=child.pid,
                     startedAt='controlled-start', closedAt='controlled-close')))
    def popen(self, argv, stdout, stderr):
        stage = Path(stdout.name).stem
        child = Child(self.clock, 1000 + len(self.children), on_exit=lambda c: self.exited(stage, c))
        if stage == 'host-restart' and self.cleanup_mode == 'interrupt':
            child.actions = [(self.grace / 2, KeyboardInterrupt('cleanup-one')),
                             (self.grace / 2, KeyboardInterrupt('cleanup-two'))]
        if stage == 'host-restart' and self.cleanup_mode == 'failure':
            child.actions = [(0, OSError('wait failed')), (10 + self.grace, 'timeout')]
            child.kill_actions = [(0, PermissionError('kill failed'))]
        self.children[stage] = child
        if stage == 'peer':
            peer = self.out/'peer-evidence'
            peer.mkdir()
            (peer/'ready.json').write_text(json.dumps(dict(schema='example.child-peer-ready/1',
                pid=child.pid, endpoint='http://127.0.0.1:54320/generate')))
            stdout.write(b'READY http://127.0.0.1:54320/model\n'); stdout.flush()
        else:
            controls = self.out/'controls'
            if self.name == 'child':
                target = self.out/'child-target-state.json'
                if not target.exists(): target.write_text('{}')
            elif self.name == 'context':
                probe = controls/'probe.json'
                if not probe.exists(): probe.write_text('{"providerEntries":3,"toolEntries":0,"sourceReads":1,"rankerEntries":1}')
            else:
                entries = controls/'provider-entries'
                entries.mkdir(exist_ok=True)
                if not list(entries.iterdir()): (entries/'request-000001.json').write_text('{}')
            stdout.write(b'READY http://127.0.0.1:54322\n'); stdout.flush()
        return child
    def command(self, argv, stdout, stderr, timeout):
        stage = Path(stdout.name).stem
        if stage.startswith('prepare'):
            Path(argv[-1]).mkdir(exist_ok=True) if self.name == 'child' else (self.out/'bundle').mkdir(exist_ok=True)
            if self.name == 'child':
                stdout.write((json.dumps({'releaseRef':'sha256:' + '1'*64}) + '\n').encode())
        if stage == 'exercise':
            evidence = self.out/('exercise' if self.name == 'child' else 'client-evidence')
            evidence.mkdir()
            (evidence/'result.json').write_text('{"passed":true}')
            if self.name == 'child':
                (evidence/'create-parent-receipt.json').write_text(json.dumps({'effectiveProfile':{'digest':'sha256:'+'1'*64,'value':{
                    'capabilities':['CHILD_SESSIONS'],'limits':{'session':{
                    'maxSessionUpdates':'0','maxSessionPauseCauses':'0'}}}}}))
        if stage in ('verify', 'restart-verify'):
            if self.primary is not None: raise self.primary
            Path(argv[-1]).write_text('{"passed":true}')
        return SimpleNamespace(returncode=0)
    def run(self, evidence_failure=None):
        writer_name = 'write' if self.name == 'child' else 'write_new'
        original_writer = getattr(self.module, writer_name)
        def writer(path, value):
            if evidence_failure and path.name == evidence_failure:
                raise OSError('controlled evidence failure')
            return original_writer(path, value)
        with mock.patch.object(self.module.subprocess, 'Popen', side_effect=self.popen), \
             mock.patch.object(self.module.subprocess, 'run', side_effect=self.command), \
             mock.patch.object(self.module.time, 'monotonic', side_effect=self.clock), \
             mock.patch.object(self.module.time, 'sleep', side_effect=AssertionError('No sleep allowed')), \
             mock.patch.object(self.module, writer_name, side_effect=writer), \
             contextlib.redirect_stdout(io.StringIO()):
            method = self.module.main if self.name == 'child' else self.module.run
            return method(self.config, self.out)


class RunnerBoundaries(unittest.TestCase):
    def test_resolved_separator_is_rejected_before_side_effects(self):
        for name, module, grace in MODULES:
            with self.subTest(runner=name), tempfile.TemporaryDirectory() as directory:
                root = Path(directory).resolve()
                fixture = Trajectory(root, name, module, grace)
                target = root/('actual' + os.pathsep + 'entry.jar')
                with zipfile.ZipFile(target, 'w') as archive:
                    archive.writestr(module.HOST.replace('.', '/') + '.class', b'controlled')
                alias = root/'safe-alias.jar'; alias.symlink_to(target)
                cp = root/'host.cp'; cp.write_text(str(alias))
                with mock.patch.object(module.subprocess, 'Popen') as popen, mock.patch.object(module.subprocess, 'run') as run:
                    method = module.main if name == 'child' else module.run
                    with self.assertRaisesRegex(ValueError, 'LITERAL_JAR_CLASSPATH_REQUIRED'):
                        method(fixture.config, fixture.out)
                    popen.assert_not_called(); run.assert_not_called()
                self.assertFalse(fixture.out.exists())

    def test_prejoined_separator_and_spaces_remain_valid(self):
        for name, module, _ in MODULES:
            with self.subTest(runner=name), tempfile.TemporaryDirectory() as directory:
                root = Path(directory).resolve()
                paths = [root/'application with spaces.jar', root/'dependency.jar']
                for index, path in enumerate(paths):
                    with zipfile.ZipFile(path, 'w') as archive:
                        archive.writestr((module.HOST.replace('.', '/') + '.class') if index == 0 else 'other.class', b'controlled')
                cp = root/'classpath'; cp.write_text(os.pathsep.join(map(str, paths)))
                actual, entries = module.classpath(cp, module.HOST) if name == 'child' else module.classpath(cp)
                self.assertEqual(actual, os.pathsep.join(map(str, paths)))
                self.assertEqual(entries, paths)

    def test_repeated_interrupts_share_original_deadlines_and_reap(self):
        for name, module, grace in MODULES:
            with self.subTest(runner=name):
                clock = Clock(); first = KeyboardInterrupt('original wait interruption')
                child = Child(clock, actions=[(grace/2, first), (grace/2, KeyboardInterrupt('again')),
                                              (1, KeyboardInterrupt('reap interruption'))])
                child.kill_actions = [(1, KeyboardInterrupt('kill interruption'))]
                with mock.patch.object(module.time, 'monotonic', side_effect=clock):
                    item, interrupted = module.stop_owned_process(child, grace)
                self.assertIs(interrupted, first)
                self.assertTrue(item['processExited']); self.assertTrue(item['forced'])
                self.assertEqual(child.kills, 2); self.assertEqual(len(child.waits), 4)
                self.assertEqual(child.waits[:2], [grace, grace/2])
                self.assertLessEqual(clock.now, grace + 10)
                self.assertEqual(child.signals, [signal.SIGTERM])

    def test_original_control_exception_survives_all_cleanup_and_evidence(self):
        for name, module, grace in MODULES:
            for primary in (KeyboardInterrupt('original command'), SystemExit(23)):
                with self.subTest(runner=name, exception=type(primary).__name__), tempfile.TemporaryDirectory() as directory:
                    fixture = Trajectory(Path(directory).resolve(), name, module, grace, primary, 'interrupt')
                    with self.assertRaises(type(primary)) as raised:
                        fixture.run()
                    self.assertIs(raised.exception, primary)
                    self.assertEqual(set(fixture.children), {'peer','host','host-restart'})
                    self.assertTrue(all(c.returncode is not None for c in fixture.children.values()))
                    self.assertEqual(fixture.children['host-restart'].kills, 1)
                    result = json.loads((fixture.out/'result.json').read_bytes())
                    self.assertFalse(result['passed'])
                    self.assertEqual(result['firstFailure']['type'], type(primary).__name__)
                    self.assertTrue(result['cleanupFailures'])

    def test_failed_handle_does_not_skip_other_owned_handles(self):
        for name, module, grace in MODULES:
            with self.subTest(runner=name), tempfile.TemporaryDirectory() as directory:
                fixture = Trajectory(Path(directory).resolve(), name, module, grace, cleanup_mode='failure')
                returned = fixture.run()
                self.assertEqual(returned, 1 if name == 'child' else False)
                self.assertIsNone(fixture.children['host-restart'].returncode)
                self.assertEqual(fixture.children['peer'].returncode, 0)
                result = json.loads((fixture.out/'result.json').read_bytes())
                self.assertFalse(result['passed'])
                stops = result['stops'] if name == 'child' else result['processStops']
                self.assertEqual(set(stops), set(fixture.children))
                self.assertFalse(stops['host-restart']['processExited'])

    def test_evidence_failure_prevents_success_and_preserves_primary_interrupt(self):
        for name, module, grace in MODULES:
            with self.subTest(runner=name), tempfile.TemporaryDirectory() as directory:
                original = KeyboardInterrupt('original command')
                fixture = Trajectory(Path(directory).resolve(), name, module, grace, original)
                with self.assertRaises(KeyboardInterrupt) as raised:
                    fixture.run('inputs-after.json')
                self.assertIs(raised.exception, original)
                result = json.loads((fixture.out/'result.json').read_bytes())
                self.assertFalse(result['passed'])
                self.assertEqual(result['evidenceFailures'][0]['stage'], 'inputs-after')
                self.assertTrue(all(c.returncode is not None for c in fixture.children.values()))

    def test_success_gates_reject_prior_failure_missing_stop_and_missing_evidence(self):
        for name, module, _ in MODULES:
            with self.subTest(runner=name):
                processes = dict.fromkeys(('peer','host','host-restart'))
                stops = {key:dict(processExited=True,forced=False,stopFailures=[],wasRunning=True,exitCode=0) for key in processes}
                base = dict(trajectoryPassed=True, exerciseAndRestartRecoveryPassed=True, peer={'passed':True},
                            inputsStable=True,hostResourcesClosed=True,workerFaultLogCount=0,allEntryCountsStableSinceExercise=True)
                self.assertTrue(module.scenario_passed(base, processes, stops))
                for field in ('firstFailure','cleanupFailures','evidenceFailures'):
                    self.assertFalse(module.scenario_passed(dict(base, **{field:['original failure']}), processes, stops))
                self.assertFalse(module.scenario_passed(base, processes, {k:v for k,v in stops.items() if k != 'peer'}))
                self.assertFalse(module.scenario_passed(dict(base, inputsStable=False), processes, stops))

    def test_terminal_report_faults_do_not_leave_a_passing_junit(self):
        for name, module, grace in MODULES:
            faults = ('result.json',) if name == 'context' else ('result.json', 'execution-report.xml')
            for fault in faults:
                with self.subTest(runner=name, failure=fault), tempfile.TemporaryDirectory() as directory:
                    fixture = Trajectory(Path(directory).resolve(), name, module, grace)
                    returned = fixture.run(fault)
                    self.assertEqual(returned, 1 if name == 'child' else False)
                    self.assertTrue(all(c.returncode == 0 for c in fixture.children.values()))
                    result_path, xml_path = fixture.out/'result.json', fixture.out/'execution-report.xml'
                    if fault == 'result.json':
                        self.assertFalse(result_path.exists())
                        if name != 'context':
                            self.assertEqual(ET.parse(xml_path).getroot().get('failures'), '1')
                    else:
                        self.assertFalse(xml_path.exists())
                        saved = json.loads(result_path.read_bytes())
                        self.assertFalse(saved['passed'])
                        self.assertEqual(saved['evidenceFailures'][-1]['stage'], 'execution-report')

    def test_original_success_trajectory_still_requires_all_owned_stops(self):
        for name, module, grace in MODULES:
            with self.subTest(runner=name), tempfile.TemporaryDirectory() as directory:
                fixture = Trajectory(Path(directory).resolve(), name, module, grace)
                returned = fixture.run()
                self.assertEqual(returned, 0 if name == 'child' else True)
                result = json.loads((fixture.out/'result.json').read_bytes())
                self.assertTrue(result['passed'])
                self.assertTrue(all(c.returncode == 0 and c.waits for c in fixture.children.values()))


if __name__ == '__main__':
    unittest.main()
