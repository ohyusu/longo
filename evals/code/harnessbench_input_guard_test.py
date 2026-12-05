"""Exercise guarded benchmark runs with synthetic adapter and verifier processes."""
import argparse
import contextlib
import hashlib
import io
import json
import os
import platform
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import harnessbench as bench
import input_guard as ig
import input_guard_pair_fixture

HERE = Path(__file__).resolve().parent
def setUpModule():
    global EVIDENCE
    directory = tempfile.TemporaryDirectory(prefix="input-guard-")
    unittest.addModuleCleanup(directory.cleanup)
    EVIDENCE = Path(directory.name).resolve()

ADAPTER = r'''import argparse,json,os,sys
from pathlib import Path
p=argparse.ArgumentParser();p.add_argument('--mode');p.add_argument('--source-root');p.add_argument('--arm');p.add_argument('-cp');a=p.parse_args()
r=Path(a.source_root);w=Path(os.environ['HARNESSBENCH_WORKSPACE']);o=w.parent;t=Path(os.environ['HARNESSBENCH_TRAJECTORY_FILE']);rid=os.environ['HARNESSBENCH_RUN_ID']
print('STUB_ADAPTER_STARTED',flush=True)
(w/'artifacts').mkdir()
model=[{'event':event} for i in range(8) for event in ('MODEL_REQUEST','MODEL_RESPONSE')]
tool=[{'event':event} for i in range(4) for event in ('TOOL_STARTED','TOOL_FINISHED')]
for path,rows in [('model-observations.jsonl',model),('tool-invocations.jsonl',tool)]:
 (w/'artifacts'/path).write_text(''.join(json.dumps(x)+'\n' for x in rows))
for path in ('turn-results.json','resource-lifecycle.json'):(w/'artifacts'/path).write_text('{}\n')
rows=[]
def event(kind,**kw):
 n=len(rows)+1;rows.append(dict(schemaVersion=1,runId=rid,sequence=n,timestamp='2026-10-24T00:00:00Z',type=kind,elapsedMs=n,**kw))
event('run.started')
for i in range(8):event('model.response',inputTokens=0,outputTokens=0,inputTokensReported=False,outputTokensReported=False)
for i in range(4):
 event('tool.started',tool='lookup_order',toolCallId=str(i));event('tool.finished',tool='lookup_order',toolCallId=str(i),outcome='SUCCEEDED')
event('usage',inputTokens=0,cachedInputTokens=0,outputTokens=0,reasoningTokens=0,cost='0',inputTokensReported=False,cachedInputTokensReported=False,outputTokensReported=False,reasoningTokensReported=False,costReported=False)
event('run.completed',usageComplete=False,runtimeTerminalElapsedMs=len(rows)+1)
t.write_text(''.join(json.dumps(x)+'\n' for x in rows))
mode=a.mode
if mode=='workspace_oracle':(w/'oracle.py').write_text('print("PASS")\n')
source={'source_oracle':'fixture/oracle.py','source_orders':'fixture/orders.tsv','source_scenario':'fixture/scenario.json','source_prompt':'prompt.md','source_protocol':'protocol.json','source_common':'common.txt','source_metrics':'metrics-copy.py'}
if mode in source:(r/source[mode]).write_text('tampered\n')
if mode=='delete_evidence':(w/'artifacts/turn-results.json').unlink()
if mode=='extra_workspace':(w/'extra.txt').write_text('extra')
if mode=='precreate_oracle':(o/'oracle-result.json').write_text('{"forged":true}')
if mode=='precreate_result':(o/'result.json').write_text('{"forged":true}')
if mode=='precreate_result_array':(o/'result.json').write_bytes(b'[]')
if mode=='precreate_result_null':(o/'result.json').write_bytes(b'null')
if mode=='raw_oversize':(w/'artifacts/turn-results.json').write_bytes(b'x'*(2*1024*1024+1))
if mode=='raw_symlink':
 (w/'artifacts/turn-results.json').unlink();(w/'artifacts/turn-results.json').symlink_to(r/'prompt.md')
if mode=='raw_fifo':
 (w/'artifacts/turn-results.json').unlink();os.mkfifo(w/'artifacts/turn-results.json')
if mode=='nonzero':sys.exit(7)
'''

ORACLE = r'''import argparse,hashlib,json,os,signal,sys
from pathlib import Path
p=argparse.ArgumentParser()
for k in ('fixture','workspace','trajectory','output','expected-fixture-sha256','expected-oracle-sha256'):p.add_argument('--'+k,required=True)
a=p.parse_args();f=Path(a.fixture);w=Path(a.workspace);out=Path(a.output)
print('STUB_VERIFIER_STARTED',flush=True)
mode=json.loads((f/'scenario.json').read_text())['oracleMode']
def file_sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()
def fixture_sha(root):
    digest = hashlib.sha256()
    for path in sorted(root.rglob('*'), key=lambda p: p.relative_to(root).as_posix()):
        if path.is_file():
            name = path.relative_to(root).as_posix().encode()
            data = path.read_bytes()
            digest.update(b'F' + len(name).to_bytes(4, 'big') + name + len(data).to_bytes(8, 'big') + data)
    return digest.hexdigest()
tree_hash = fixture_sha(f)
verifier_hash = file_sha(Path(__file__))
checks = [dict(id=key, status='PASS' if actual == expected else 'FAIL', detail=actual)
          for key, actual, expected in [('fixtureTree', tree_hash, a.expected_fixture_sha256),
                                        ('verifierFile', verifier_hash, a.expected_oracle_sha256)]]
verdict = 'PASS' if all(c['status'] == 'PASS' for c in checks) else 'FAIL'
if mode=='timeout':
 while True:signal.pause()
if mode=='tamper-source':(f/'orders.tsv').write_text('changed')
if mode=='tamper-raw':(w/'artifacts/tool-invocations.jsonl').write_text('{"event":"TOOL_STARTED"}\n')
if mode=='tamper-model':(w/'artifacts/model-observations.jsonl').write_text('{}\n')
if mode=='tamper-turns':(w/'artifacts/turn-results.json').write_text('{"changed":true}\n')
if mode=='tamper-resources':(w/'artifacts/resource-lifecycle.json').write_text('{"changed":true}\n')
if mode=='tamper-trajectory':Path(a.trajectory).write_text('not a trajectory\n')
keys=['modelObservations','toolInvocations','turnResults','resourceLifecycle','trajectory']
paths=[w/'artifacts/model-observations.jsonl',w/'artifacts/tool-invocations.jsonl',w/'artifacts/turn-results.json',w/'artifacts/resource-lifecycle.json',Path(a.trajectory)]
if mode=='no-checks':checks=[]
if mode=='missing-check':checks=checks[:-1]
if mode=='duplicate-check':checks[-1]=checks[0]
if mode=='nonobject-check':checks[-1]='malformed'
if mode=='fail-check':checks[-1]['status']='FAIL'
r=dict(schemaVersion=1,contractId='input-guard-pair-v1',trialRunId=os.environ['HARNESSBENCH_RUN_ID'],armId=os.environ['HARNESSBENCH_HARNESS_ID'].removesuffix('-stub'),verdict=verdict,checks=checks,evidenceSha256=dict(zip(keys,map(file_sha,paths))),oracleSha256=verifier_hash,fixtureTreeSha256=tree_hash)
if mode=='wrong-arm':r['armId']='candidate' if r['armId']=='baseline' else 'baseline'
if mode=='wrong-run':r['trialRunId']='wrong-run'
if mode=='wrong-fixture':r['fixtureTreeSha256']='0'*64
if mode=='wrong-verifier':r['oracleSha256']='0'*64
if mode=='bad-hash':r['evidenceSha256']['trajectory']='0'*64
out.write_text(json.dumps(r)+'\n')
if mode=='nonzero':sys.exit(8)
'''


def file_spec(name, path, scope="COMMON", cap=ig.MIB):
    path = Path(path).resolve()
    data = path.read_bytes()
    return {"id": name, "scope": scope, "kind": "FILE", "path": str(path), "sha256": hashlib.sha256(data).hexdigest(), "bytes": len(data), "maxBytes": cap}


def fixture_digest(path):
    # Independently coded reference framing, rather than reading a guard result.
    h = hashlib.sha256()
    for child in sorted(path.rglob('*'), key=lambda x: x.relative_to(path).as_posix()):
        if child.is_file():
            name, data = child.relative_to(path).as_posix().encode('utf-8'), child.read_bytes()
            h.update(b'F');h.update(len(name).to_bytes(4,'big'));h.update(name);h.update(len(data).to_bytes(8,'big'));h.update(data)
    return h.hexdigest()


class Case:
    def __init__(self, name, mode="healthy", oracle="healthy", missing_executable=False, extra_inputs=0):
        self.root = EVIDENCE/name
        self.root.mkdir()
        f = self.root/'fixture';f.mkdir()
        (f/'orders.tsv').write_text('orderId\tstatus\tamountMinor\tledgerToken\nA-101\tPAID\t12500\tledger-alpha\n')
        (f/'scenario.json').write_text(json.dumps({'oracleMode':oracle}))
        (f/'oracle.py').write_text(ORACLE)
        (self.root/'prompt.md').write_text('Fixed exact prompt.\n')
        (self.root/'protocol.json').write_text('{"contractId":"input-guard-pair-v1","stubOnly":true}\n')
        (self.root/'common.txt').write_text('frozen common source leaf\n')
        (self.root/'metrics-copy.py').write_bytes((HERE/'efficiency_metrics.py').read_bytes())
        (self.root/'adapter.py').write_text(ADAPTER)
        (self.root/'common.jar').write_bytes(b'classpath-order-test-placeholder-not-a-real-jar')
        self.fixture_sha=fixture_digest(f)
        verify=['{python}','{fixture}/oracle.py','--fixture','{fixture}','--workspace','{workspace}','--trajectory','{trajectory}',
                '--output','{output}/oracle-result.json','--expected-fixture-sha256',self.fixture_sha,'--expected-oracle-sha256',hashlib.sha256(ORACLE.encode()).hexdigest()]
        if missing_executable:verify[0]='/definitely-missing-guard-test-executable'
        task={'id':'order-two-session-two-turn','taskType':'synthetic-mechanism','language':'java','buildSystem':'python-stub',
              'repository':{'fixture':'fixture','revision':'stub-frozen-v1','treeSha256':self.fixture_sha},'promptFile':'prompt.md',
              'budgets':{'wallClockSeconds':30,'maxCapturedOutputBytes':65536,'maxTrajectoryBytes':ig.MIB},
              'verification':{'commands':[{'argv':verify,'timeoutSeconds':1 if oracle=='timeout' else 15}], 'requiredChangedPaths':list(ig.RAW),'allowedChangedGlobs':list(ig.RAW),'forbiddenChangedGlobs':['oracle.py','orders.tsv','scenario.json']},
              'contamination':{'origin':'synthetic','trainingRisk':'control-plane-only','benchmarkEligible':False}}
        manifest={'schemaVersion':1,'corpusId':'order-guard-stub-v1','purpose':'infrastructure-self-test','tasks':[task]}
        (self.root/'manifest.json').write_text(json.dumps(manifest)+'\n')
        common=[file_spec('manifest',self.root/'manifest.json'),file_spec('prompt',self.root/'prompt.md',cap=262144),
                {'id':'fixture','scope':'COMMON','kind':'TREE','path':str(f),'treeSha256':self.fixture_sha,'fileCount':3,'bytes':sum(x.stat().st_size for x in f.iterdir()),'maxFileBytes':ig.MIB,'maxBytes':8*ig.MIB,'maxFiles':64},
                file_spec('oracle',f/'oracle.py'),file_spec('protocol',self.root/'protocol.json'),file_spec('common-source',self.root/'common.txt'),file_spec('metrics-copy',self.root/'metrics-copy.py'),file_spec('common-jar',self.root/'common.jar',cap=128*ig.MIB)]
        common += [file_spec(name,HERE/name) for name in ('harnessbench.py','input_guard.py','input_guard_pair_fixture.py','efficiency_metrics.py','process_lifecycle.py')]
        common += [file_spec('python',Path(sys.executable).resolve(),cap=256*ig.MIB)]
        for index in range(extra_inputs):
            name=f'extra-source-{index:02d}';path=self.root/name;path.write_bytes(b'frozen extra source\n');common.append(file_spec(name,path))
        self.locks={};self.hashes={};self.args={};self.commands={}
        for arm in input_guard_pair_fixture.ARMS:
            jar=self.root/(arm+'.jar');jar.write_bytes(('different-'+arm).encode())
            inputs=common+[file_spec('adapter',self.root/'adapter.py','ARM'),file_spec('sdk-jar',jar,'ARM',128*ig.MIB)]
            adapter=[str(Path(sys.executable).resolve()),str(self.root/'adapter.py'),'--mode',mode,'--source-root',str(self.root),'--arm',arm,'-cp',os.pathsep.join([str(self.root/'common.jar'),str(jar)])]
            c={'schemaVersion':1,'corpusId':manifest['corpusId'],'taskId':task['id'],'taskContractSha256':ig.sha(ig.canonical(task)),
               'fixtureTreeSha256':self.fixture_sha,'promptSha256':ig.sha((self.root/'prompt.md').read_bytes()),'modelId':'scripted-order-v1',
               'providerFingerprint':'request-driven-frozen-stub-v1','toolchainFingerprint':'pending','seed':0,'budgets':task['budgets'],
               'executionProfile':'guard-standard-library-stub','networkPolicy':'none','host':{'system':platform.system(),'release':platform.release(),'machine':platform.machine(),'python':platform.python_version()}}
            b={'manifestInput':'manifest','promptInput':'prompt','fixtureInput':'fixture','oracleInput':'oracle','protocolInputs':['protocol'],
               'expectedComparisonInput':c,'harness':{'id':arm+'-stub','revision':'pending','variant':'stub'},'adapterArgv':adapter,'verificationArgv':[verify],
               'allowedEnvironmentNames':[],'inheritedEnvironment':{k:os.environ.get(k) for k in ig.BASE_ENV},'classpathInputIds':['common-jar','sdk-jar']}
            lock={'schemaVersion':1,'contractId':input_guard_pair_fixture.CONTRACT,'armId':arm,'binding':b,'inputs':inputs,
                  'workspace':{'fixtureInput':'fixture','allowedNewFiles':list(ig.RAW)},
                  'evidence':{'files':[{'id':i,'base':'WORKSPACE','relativePath':p,'maxBytes':2*ig.MIB} for i,p in zip(ig.EVIDENCE_IDS,ig.RAW)]+[{'id':'trajectory','base':'OUTPUT','relativePath':'trajectory.jsonl','maxBytes':ig.MIB}],
                              'oracleOutput':{'id':'oracleResult','base':'OUTPUT','relativePath':'oracle-result.json','maxBytes':ig.MIB}}}
            # Freeze once during test preparation, before any actor starts.
            c['toolchainFingerprint']=ig.common_fingerprint(lock);b['harness']['revision']=ig.arm_fingerprint(lock)
            path=self.root/(arm+'-arm-lock.json');path.write_bytes(ig.canonical(lock)+b'\n')
            self.locks[arm]=path;self.hashes[arm]=ig.sha(path.read_bytes())
            args=argparse.Namespace(input_guard_lock=str(path),expected_input_guard_sha256=self.hashes[arm],output=str(self.root/(arm+'-run')),manifest=str(self.root/'manifest.json'),task=task['id'],
                harness=b['harness']['id'],harness_revision=b['harness']['revision'],variant='stub',model=c['modelId'],provider_fingerprint=c['providerFingerprint'],seed=0,
                execution_profile=c['executionProfile'],network_policy='none',toolchain_fingerprint=c['toolchainFingerprint'],allow_env=[],adapter_argv=json.dumps(adapter),
                experiment_id=None,experiment_variable=None,experiment_arm=None)
            self.args[arm]=args
            self.commands[arm]=input_guard_pair_fixture.runner_argv(ig.Guard(path,self.hashes[arm],Path(args.output)),Path(args.output))

    def run(self,arm='baseline',guarded=True):
        args=self.args[arm]
        argv=list(self.commands[arm])
        if not guarded:argv=argv[:-4]
        proc=subprocess.run(argv,cwd=HERE,env={**os.environ,'PYTHONDONTWRITEBYTECODE':'1'},capture_output=True,timeout=60)
        result_path=Path(args.output)/'result.json'
        value=json.loads(result_path.read_bytes()) if result_path.exists() else None
        return proc.returncode,value

    def pair(self,hook=None):
        args=argparse.Namespace(output=str(self.root/'pair'),baseline_lock=str(self.locks['baseline']),expected_baseline_lock_sha256=self.hashes['baseline'],
                               candidate_lock=str(self.locks['candidate']),expected_candidate_lock_sha256=self.hashes['candidate'])
        original=bench.run_process
        def invoke(*a,**kw):
            result=original(*a,**kw)
            if hook:hook(a[-1],Path(args.output),self)
            return result
        with contextlib.redirect_stdout(io.StringIO()),patch.object(bench,'run_process',side_effect=invoke):
            code=input_guard_pair_fixture.main_run(args)
        return code,json.loads((Path(args.output)/'pair-verdict.json').read_bytes())

    def pair_cli(self):
        argv=[str(Path(sys.executable).resolve()),str(HERE/'input_guard_pair_fixture.py'),'--output',str(self.root/'pair')]
        for arm in input_guard_pair_fixture.ARMS:
            argv.extend(['--'+arm+'-lock',str(self.locks[arm]),'--expected-'+arm+'-lock-sha256',self.hashes[arm]])
        proc=subprocess.run(argv,cwd=HERE,env={**os.environ,'PYTHONDONTWRITEBYTECODE':'1'},capture_output=True,timeout=120)
        self.pair_stderr = proc.stderr
        return proc.returncode,json.loads((self.root/'pair/pair-verdict.json').read_bytes())


class InputGuardMutationTest(unittest.TestCase):
    def fail_before_verifier(self,case):
        code,result=case.run();self.assertNotEqual(0,code);self.assertFalse(result['verifiedTaskSuccess'])
        self.assertTrue(result['verification']['commands'][0]['skipped'])
        self.assertFalse((Path(case.args['baseline'].output)/'verification-01.stdout.log').exists())
        self.assertEqual(['PRE_ADAPTER','PRE_VERIFIER','POST_VERIFIER'],[x['stage'] for x in result['inputGuard']['checkpoints']])
        adapter_log=Path(case.args['baseline'].output)/'adapter.stdout.log'
        if result['adapter'].get('skipped',False):self.assertFalse(adapter_log.exists())
        else:self.assertEqual(1,adapter_log.read_text().count('STUB_ADAPTER_STARTED'))
        return result

    def test_G01_healthy_and_independent_framing(self):
        f=EVIDENCE/'G01-vector';f.mkdir();(f/'中.txt').write_bytes(b'A\x00B');(f/'empty').mkdir()
        expected=hashlib.sha256(b'F'+(7).to_bytes(4,'big')+'中.txt'.encode()+(3).to_bytes(8,'big')+b'A\x00B').hexdigest()
        self.assertEqual(expected,ig.tree(f)['fact']['sha256']);self.assertEqual(expected,bench.tree_snapshot(f)[0])
        case=Case('G01-healthy');code,result=case.run();self.assertEqual(0,code);self.assertTrue(result['inputGuard']['passed'])
        for name,marker in [('adapter','STUB_ADAPTER_STARTED'),('verification-01','STUB_VERIFIER_STARTED')]:
            self.assertEqual(1,(Path(case.args['baseline'].output)/(name+'.stdout.log')).read_text().count(marker))
        self.assertEqual(8,result['metrics']['modelCalls']);self.assertFalse(result['metrics']['usage']['costReported'])
        pair=Case('G01-pair');code,verdict=pair.pair();self.assertEqual(0,code,verdict);self.assertEqual('PASS',verdict['verdict'])
        pair=Case('G01-pair-cli');code,verdict=pair.pair_cli();self.assertEqual(0,code,verdict);self.assertEqual('PASS',verdict['verdict'])

    def test_G02_invalid_flags_locks_empty_inputs(self):
        case=Case('G02-wrong-sha');args=case.args['baseline'];args.expected_input_guard_sha256='0'*64
        with contextlib.redirect_stdout(io.StringIO()):code=bench.run_benchmark(args)
        self.assertEqual(1,code);r=json.loads((Path(args.output)/'result.json').read_bytes());self.assertFalse(r['verifiedTaskSuccess']);self.assertIsNotNone(r['inputGuard']['actualLockSha256'])
        args=argparse.Namespace(input_guard_lock='x',expected_input_guard_sha256=None)
        with self.assertRaises(ig.GuardError):bench.run_benchmark(args)
        for change in ('empty','missing-id','bool-seed'):
            case=Case('G02-'+change);lock=json.loads(case.locks['baseline'].read_bytes())
            if change=='empty':lock['inputs']=[]
            elif change=='missing-id':lock['binding']['fixtureInput']='missing'
            else:lock['binding']['expectedComparisonInput']['seed']=False
            raw=ig.canonical(lock);case.locks['baseline'].write_bytes(raw)
            with self.assertRaises(ig.GuardError):ig.Guard(case.locks['baseline'],ig.sha(raw),case.root/'unused')

    def test_lifecycle_helper_must_be_a_frozen_common_leaf(self):
        case=Case('G02-missing-lifecycle')
        guard=ig.Guard(case.locks['baseline'],case.hashes['baseline'],case.root/'unused')
        input_guard_pair_fixture.lane_lock(guard,'baseline')
        guard.lock['inputs']=[item for item in guard.lock['inputs'] if item['id']!='process_lifecycle.py']
        with self.assertRaisesRegex(ig.GuardError,'process_lifecycle.py'):
            input_guard_pair_fixture.lane_lock(guard,'baseline')

    def test_G03_guardless_and_incomplete_records(self):
        unguarded=Case('G03-real-guardless');code,plain=unguarded.run(guarded=False);self.assertEqual(0,code);self.assertNotIn('inputGuard',plain)
        with self.assertRaises(ig.GuardError):
            input_guard_pair_fixture.record_integrity(ig.Guard(unguarded.locks['baseline'],unguarded.hashes['baseline'],Path(unguarded.args['baseline'].output)),plain)
        case=Case('G03');code,result=case.run();self.assertEqual(0,code)
        guard=ig.Guard(case.locks['baseline'],case.hashes['baseline'],Path(case.args['baseline'].output))
        self.assertTrue(ig.guarded_success(result['inputGuard']));self.assertTrue(input_guard_pair_fixture.record_integrity(guard,result))
        for nonobject in ([],None,False,''):
            with self.subTest(result=nonobject),self.assertRaises(ig.GuardError):input_guard_pair_fixture.record_integrity(guard,nonobject)
        mutations=['absent','empty','remove','duplicate','reorder','missing-observation','malformed-stage','malformed-observation']
        for mode in mutations:
            with self.subTest(mode=mode):
                altered=json.loads(json.dumps(result))
                if mode=='absent':del altered['inputGuard']
                elif mode=='empty':altered['inputGuard']['checkpoints']=[]
                elif mode=='remove':altered['inputGuard']['checkpoints'].pop()
                elif mode=='duplicate':altered['inputGuard']['checkpoints'][2]=altered['inputGuard']['checkpoints'][1]
                elif mode=='reorder':altered['inputGuard']['checkpoints'].reverse()
                elif mode=='missing-observation':altered['inputGuard']['checkpoints'][0]['observations'].pop()
                elif mode=='malformed-stage':altered['inputGuard']['checkpoints'][0]='malformed'
                else:altered['inputGuard']['checkpoints'][0]['observations'][0]='malformed'
                with self.assertRaises((ig.GuardError,TypeError)):input_guard_pair_fixture.record_integrity(guard,altered)
        for errors in (None,False,'',{},['unexpected']):
            with self.subTest(errors=errors):
                altered=json.loads(json.dumps(result));altered['inputGuard']['checkpoints'][0]['errors']=errors
                self.assertFalse(ig.guarded_success(altered['inputGuard']))
                with self.assertRaises(ig.GuardError):input_guard_pair_fixture.record_integrity(guard,altered)
        altered=json.loads(json.dumps(result));del altered['inputGuard']['checkpoints'][0]['errors']
        self.assertFalse(ig.guarded_success(altered['inputGuard']))
        with self.assertRaises(ig.GuardError):input_guard_pair_fixture.record_integrity(guard,altered)
        case=Case('G03-controller-errors-null');triggered=[]
        def mutate(label,out,current):
            if label!='runner-baseline':return
            path=out/'arms/baseline/result.json';value=json.loads(path.read_bytes());value['inputGuard']['checkpoints'][0]['errors']=None
            path.write_bytes(ig.canonical(value));triggered.append(label)
        code,verdict=case.pair(mutate);self.assertEqual(['runner-baseline'],triggered);self.assertEqual(1,code)
        self.assertEqual('FAIL',verdict['verdict']);self.assertEqual('FAIL',verdict['checks'][0]['status'])
        report=json.loads((case.root/'pair/controller-integrity.json').read_bytes())
        self.assertEqual(['C_PRE_ARMS','C_POST_ARMS_PRE_COMPARE','C_POST_COMPARE'],[x['stage'] for x in report['checkpoints']])
        self.assertIsNone(json.loads((case.root/'pair/arms/baseline/result.json').read_bytes())['inputGuard']['checkpoints'][0]['errors'])

    def test_G04_workspace_oracle(self):
        case=Case('G04',mode='workspace_oracle');r=self.fail_before_verifier(case)
        self.assertEqual('FAIL',r['inputGuard']['checkpoints'][1]['status'])
        self.assertEqual(ORACLE,(case.root/'fixture/oracle.py').read_text())
        self.assertNotEqual(r['change']['initialTreeSha256'],r['change']['finalTreeSha256'])
        self.assertIn('oracle.py',r['change']['paths'])

    def test_G05_source_leaves_and_prompt_fingerprint(self):
        for mode in ('source_oracle','source_orders','source_scenario','source_prompt','source_protocol','source_common','source_metrics'):
            with self.subTest(mode=mode):
                case=Case('G05-'+mode,mode=mode);before=json.loads(case.locks['baseline'].read_bytes())['binding']['expectedComparisonInput']['promptSha256']
                r=self.fail_before_verifier(case);self.assertEqual(before,r['comparisonInput']['promptSha256']);self.assertEqual('FAIL',r['inputGuard']['checkpoints'][1]['status'])

    def test_G06_missing_special_and_bounds(self):
        case=Case('G06-missing');shutil.rmtree(case.root/'fixture');r=self.fail_before_verifier(case);self.assertTrue(r['preparationFailed']);self.assertTrue(r['inputGuard']['checkpoints'][0]['errors'])
        for mode in ('raw_oversize','raw_symlink','raw_fifo'):
            with self.subTest(mode=mode):self.fail_before_verifier(Case('G06-'+mode,mode=mode))
        for special in ('fifo','symlink'):
            case=Case('G06-source-'+special);p=case.root/'common.txt';p.unlink()
            if special=='fifo':os.mkfifo(p)
            else:p.symlink_to(case.root/'prompt.md')
            r=self.fail_before_verifier(case);self.assertTrue(r['adapter']['skipped'])
        f=EVIDENCE/'G06-bounds';f.mkdir();(f/'data').write_bytes(b'12345')
        with self.assertRaises(ig.GuardError):ig.regular(f/'data',4)
        with self.assertRaises(ig.GuardError):ig.tree(f,max_files=1,max_file_bytes=4)
        (f/'second').write_bytes(b'x')
        with self.assertRaises(ig.GuardError):ig.tree(f,max_files=1)
        nodes=EVIDENCE/'G06-nodes';nodes.mkdir()
        for i in range(3):(nodes/str(i)).mkdir()
        with self.assertRaises(ig.GuardError):ig.tree(nodes,max_files=1)
        # Grow after open/fstat, deterministically at the first os.read boundary.
        (f/'growth').write_bytes(b'ab');original=os.read;trigger=[False];requested=[];received=[]
        def read(fd,size):
            if not trigger[0]:trigger[0]=True;(f/'growth').write_bytes(b'abcd')
            requested.append(size);data=original(fd,size);received.append(len(data));return data
        with patch.object(os,'read',side_effect=read),self.assertRaises(ig.GuardError):ig.regular(f/'growth',3)
        self.assertLessEqual(max(requested),4);self.assertLessEqual(sum(received),4)
        # An unstable read still spends the shared budget before its final fstat fails.
        (f/'charged').write_bytes(b'ab');budget=ig.ReadBudget(max_bytes=3,max_files=3);trigger=[False]
        def unstable(fd,size):
            data=original(fd,size)
            if not trigger[0]:trigger[0]=True;(f/'charged').write_bytes(b'abc')
            return data
        with patch.object(os,'read',side_effect=unstable),self.assertRaises(ig.GuardError):ig.regular(f/'charged',3,budget=budget)
        self.assertEqual(3,budget.bytes)
        with self.assertRaises(ig.GuardError):ig.regular(f/'second',1,budget=budget)
        self.assertEqual(3,budget.bytes)
        # Real changed leaves exercise all three diagnostic truncation paths.
        case=Case('G06-error-overflow',extra_inputs=33)
        for index in range(33):(case.root/f'extra-source-{index:02d}').write_bytes(b'changed\n')
        r=self.fail_before_verifier(case)
        lock=json.loads(case.locks['baseline'].read_bytes());count=len(lock['inputs'])
        def check_overflow(checkpoint,total,first,observation_count):
            self.assertEqual('FAIL',checkpoint['status']);self.assertEqual(32,len(checkpoint['errors']))
            self.assertEqual(first,checkpoint['errors'][0]['objectId']);self.assertEqual('DIGEST_MISMATCH',checkpoint['errors'][0]['code'])
            self.assertEqual({'objectId':'preparation','code':'LIMIT_EXCEEDED','exceptionType':None,
                             'message':f'diagnostic error limit exceeded: omitted {total-31} error(s)'},checkpoint['errors'][-1])
            self.assertEqual(total,sum(x['status']=='FAIL' for x in checkpoint['observations']))
            self.assertEqual(observation_count,len(checkpoint['observations']))
        check_overflow(r['inputGuard']['checkpoints'][0],33,'extra-source-00',count+1)
        output=case.root/'checkpoint';shutil.copytree(case.root/'fixture',output/'workspace')
        guard=ig.Guard(case.locks['baseline'],case.hashes['baseline'],output);guard.initial=ig.tree(case.root/'fixture',keep=True)
        self.assertFalse(guard.checkpoint('PRE_ADAPTER'))
        check_overflow(guard.record['checkpoints'][0],33,'extra-source-00',count+9)
        code,verdict=case.pair_cli();self.assertEqual(1,code);self.assertEqual('FAIL',verdict['verdict'])
        report=json.loads((case.root/'pair/controller-integrity.json').read_bytes())
        check_overflow(report['checkpoints'][0],66,'baseline:extra-source-00',2*(count+1))
        self.assertEqual(['FAIL','SKIPPED','SKIPPED'],[x['status'] for x in report['checkpoints']])
        self.assertTrue(all(x['skipped'] for x in report['runnerProcesses'].values()));self.assertTrue(report['compareProcess']['skipped'])

    def test_G07_reserved_and_missing_raw_outputs(self):
        for mode in ('delete_evidence','extra_workspace','precreate_oracle'):
            with self.subTest(mode=mode):self.fail_before_verifier(Case('G07-'+mode,mode=mode))
        case=Case('G07-precreate-result',mode='precreate_result');code,result=case.run();self.assertNotEqual(0,code);self.assertEqual({'forged':True},result)
        self.assertFalse((Path(case.args['baseline'].output)/'verification-01.stdout.log').exists())
        for label,payload in [('array',b'[]'),('null',b'null')]:
            with self.subTest(result=label):
                case=Case('G07-precreate-result-'+label,mode='precreate_result_'+label)
                code,verdict=case.pair_cli();self.assertNotEqual(0,code);self.assertEqual('FAIL',verdict['verdict'])
                self.assertEqual('FAIL',verdict['checks'][0]['status']);self.assertIn('runner result must be an object',verdict['checks'][0]['detail'])
                report=json.loads((case.root/'pair/controller-integrity.json').read_bytes())
                self.assertEqual(['C_PRE_ARMS','C_POST_ARMS_PRE_COMPARE','C_POST_COMPARE'],[x['stage'] for x in report['checkpoints']])
                self.assertEqual('PASS',report['checkpoints'][0]['status'])
                self.assertTrue(all(x['status']=='FAIL' for x in report['checkpoints'][1:]))
                self.assertTrue(report['compareProcess']['skipped']);self.assertEqual('UNPAIRABLE_RESULT',report['compareProcess']['skipReason'])
                self.assertIsNone(report['compareProcess']['exitCode']);self.assertFalse((case.root/'pair/comparison.json').exists())
                self.assertNotIn(b'AttributeError',case.pair_stderr)
                for arm in input_guard_pair_fixture.ARMS:
                    out=case.root/'pair/arms'/arm
                    self.assertEqual(payload,(out/'result.json').read_bytes())
                    self.assertEqual({'state':'OBSERVED','value':ig.sha(payload)},verdict['arms'][arm]['runnerResultSha256'])
                    self.assertEqual({'state':'UNAVAILABLE','value':None},verdict['arms'][arm]['trialRunId'])
                    self.assertNotEqual(0,report['runnerProcesses'][arm]['exitCode']);self.assertFalse(report['runnerProcesses'][arm].get('skipped',False))
                    self.assertEqual(1,(out/'adapter.stdout.log').read_text().count('STUB_ADAPTER_STARTED'))
                    self.assertFalse((out/'verification-01.stdout.log').exists());self.assertFalse((out/'oracle-result.json').exists())

    def test_G08_verifier_changes_fail_and_stats_use_captured_bytes(self):
        for mode in ('tamper-source','tamper-raw','tamper-model','tamper-turns','tamper-resources','tamper-trajectory'):
            with self.subTest(mode=mode):
                case=Case('G08-'+mode,oracle=mode);code,r=case.run();self.assertNotEqual(0,code);self.assertEqual(0,r['verification']['commands'][0]['exitCode'])
                self.assertEqual('FAIL',r['inputGuard']['checkpoints'][2]['status']);self.assertFalse(r['verifiedTaskSuccess'])
                self.assertEqual(8,r['metrics']['modelCalls']);self.assertEqual('PASS',json.loads((Path(case.args['baseline'].output)/'oracle-result.json').read_bytes())['verdict'])
                # The adapter wrote 16 model events, 8 tool events and 2 one-line JSON files.
                self.assertEqual(26, r['change']['lineChanges']['added'])

    def test_G09_restore_does_not_clear_prior_failure(self):
        case=Case('G09',mode='source_prompt');original=(case.root/'prompt.md').read_bytes();r=self.fail_before_verifier(case)
        (case.root/'prompt.md').write_bytes(original)
        with self.assertRaises(ig.GuardError):input_guard_pair_fixture.record_integrity(ig.Guard(case.locks['baseline'],case.hashes['baseline'],Path(case.args['baseline'].output)),r)
        with contextlib.redirect_stdout(io.StringIO()),self.assertRaises(FileExistsError):bench.run_benchmark(case.args['baseline'])

    def test_G10_process_failure_facts_and_no_vacuous_success(self):
        self.assertFalse(ig.process_ok({'exitCode':False,'timedOut':False,'startError':None}))
        for mode,oracle,missing in [('nonzero','healthy',False),('healthy','nonzero',False),('healthy','timeout',False),('healthy','healthy',True)]:
            name=mode+'-'+oracle+'-'+str(missing)
            with self.subTest(mode=name):
                case=Case('G10-'+name,mode=mode,oracle=oracle,missing_executable=missing);code,r=case.run();self.assertNotEqual(0,code);self.assertFalse(r['verifiedTaskSuccess'])
                self.assertEqual(1,len(r['verification']['commands']));self.assertFalse(r['verification']['commands'][0].get('skipped',False))
                if mode=='nonzero':self.assertEqual(7,r['adapter']['exitCode']);self.assertEqual(0,r['verification']['commands'][0]['exitCode'])
                if oracle=='timeout':self.assertTrue(r['verification']['commands'][0]['timedOut'])
                if missing:self.assertIsNotNone(r['verification']['commands'][0]['startError'])

    def test_process_observation_error_preserves_attempted_dispatch_as_unknown(self):
        for label in ("adapter", "verification-01"):
            with self.subTest(label=label):
                case=Case("G10-unknown-"+label)
                original=bench.run_process
                def lose_observation(*args,**kwargs):
                    result=original(*args,**kwargs)
                    if args[-1]==label:
                        raise bench.BenchError("injected completion observation loss")
                    return result
                with contextlib.redirect_stdout(io.StringIO()),patch.object(bench,"run_process",side_effect=lose_observation):
                    self.assertEqual(1,bench.run_benchmark(case.args["baseline"]))
                result=json.loads((Path(case.args["baseline"].output)/"result.json").read_bytes())
                process=result["adapter"] if label=="adapter" else result["verification"]["commands"][0]
                self.assertFalse(process["skipped"])
                self.assertTrue(process["dispatchAttempted"])
                self.assertEqual("UNKNOWN",process["completionState"])
                self.assertIsNone(process["exitCode"])
                self.assertIsNone(process["timedOut"])
                self.assertFalse(ig.process_ok(process))
                self.assertFalse(result["verifiedTaskSuccess"])
                self.assertNotEqual("not-executed",result["agentDurationSource"])
                self.assertEqual(label,result["executionError"]["objectId"])
                self.assertFalse(result["inputGuard"]["passed"])

    def test_G11_oracle_exit_zero_is_not_qualification(self):
        for mode in ('no-checks','missing-check','duplicate-check','nonobject-check','fail-check','wrong-arm','wrong-run','wrong-fixture','wrong-verifier','bad-hash'):
            with self.subTest(mode=mode):
                case=Case('G11-'+mode,oracle=mode);code,v=case.pair();self.assertEqual(1,code);self.assertEqual('FAIL',next(x for x in v['checks'] if x['id']=='C03_ORACLE_RESULTS')['status'])
                for arm in input_guard_pair_fixture.ARMS:
                    r=json.loads((case.root/'pair/arms'/arm/'result.json').read_bytes());self.assertTrue(r['verifiedTaskSuccess']);self.assertEqual(0,r['verification']['commands'][0]['exitCode'])

    def test_G12_arm_jar_and_classpath_binding(self):
        case=Case('G12-distinct');a,b=[json.loads(case.locks[x].read_bytes()) for x in input_guard_pair_fixture.ARMS]
        self.assertEqual(a['binding']['expectedComparisonInput']['toolchainFingerprint'],b['binding']['expectedComparisonInput']['toolchainFingerprint'])
        self.assertNotEqual(a['binding']['harness']['revision'],b['binding']['harness']['revision'])
        (case.root/'baseline.jar').write_bytes(b'changed');self.fail_before_verifier(case)
        case=Case('G12-cp');lock=json.loads(case.locks['baseline'].read_bytes());lock['binding']['adapterArgv'][-1]=os.pathsep.join(reversed(lock['binding']['adapterArgv'][-1].split(os.pathsep)))
        raw=ig.canonical(lock);case.locks['baseline'].write_bytes(raw)
        guard=ig.Guard(case.locks['baseline'],ig.sha(raw),case.root/'unused')
        with self.assertRaises(ig.GuardError):input_guard_pair_fixture.lane_lock(guard,'baseline')

    def test_G13_post_runner_and_post_compare_continuity(self):
        for stage,target in [(stage,target) for stage in ('runner-candidate','compare') for target in ('source','model','tool','turns','resources','result','oracle','trajectory')]:
            with self.subTest(stage=stage,target=target):
                case=Case('G13-'+stage+'-'+target)
                triggered=[]
                def mutate(label,out,current):
                    if label!=stage:return
                    triggered.append(label)
                    path={'source':current.root/'common.txt','model':out/'arms/baseline/workspace/artifacts/model-observations.jsonl',
                          'tool':out/'arms/baseline/workspace/artifacts/tool-invocations.jsonl','turns':out/'arms/baseline/workspace/artifacts/turn-results.json',
                          'resources':out/'arms/baseline/workspace/artifacts/resource-lifecycle.json','result':out/'arms/baseline/result.json',
                          'oracle':out/'arms/baseline/oracle-result.json','trajectory':out/'arms/baseline/trajectory.jsonl'}[target]
                    path.write_bytes(path.read_bytes()+b' ')
                code,v=case.pair(mutate);self.assertEqual([stage],triggered);self.assertEqual(1,code);self.assertEqual('FAIL',next(x for x in v['checks'] if x['id']=='C01_POST_INPUT_INTEGRITY')['status'])

    def test_smoke_fixture_hash_and_captured_trajectory(self):
        fixture=HERE/'corpus/smoke-v1/fixtures/java-calculator';self.assertEqual(bench.tree_snapshot(fixture)[0],json.loads((HERE/'corpus/smoke-v1/manifest.json').read_bytes())['tasks'][0]['repository']['treeSha256'])
        path=EVIDENCE/'never-created-trajectory.jsonl'
        data=b'{"schemaVersion":1,"runId":"x","sequence":1,"timestamp":"t","type":"run.started"}\n{"schemaVersion":1,"runId":"x","sequence":2,"timestamp":"t","type":"run.completed","usageComplete":false}\n'
        validation,events=bench.validate_trajectory(path,'x',4096,data=data);self.assertTrue(validation['valid']);self.assertEqual(2,len(events));self.assertFalse(path.exists())


if __name__=='__main__':unittest.main()
