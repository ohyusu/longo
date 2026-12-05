#!/usr/bin/env python3
"""Public author/service/client chain; owns its JVMs and peer, never creates or stops PostgreSQL."""
from pathlib import Path
import argparse, base64, copy, hashlib, json, os, re, signal, subprocess, sys, time, zipfile
import xml.etree.ElementTree as ET

HERE=Path(__file__).resolve().parent
HOST='example.managedchild.ManagedChildAuthor'
CLIENT='example.managedchild.ManagedChildClient'
def encoded(value): return (json.dumps(value,ensure_ascii=False,sort_keys=True,indent=2)+'\n').encode()
def write(path,value):
    with path.open('xb') as output: output.write(value if isinstance(value,bytes) else encoded(value))
def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()
def classpath(file,main):
    paths=[Path(value).resolve(strict=True) for value in Path(file).read_text().strip().split(os.pathsep)]
    if not paths or len(set(paths))!=len(paths): raise ValueError('EXACT_JAR_CLASSPATH')
    seen=0
    for path in paths:
        if os.pathsep in str(path): raise ValueError('LITERAL_JAR_CLASSPATH_REQUIRED')
        if not path.is_file() or path.suffix!='.jar' or any(word in path.name.lower() for word in ('junit','testkit','conformance','-tests','overlay')): raise ValueError('JAR_ONLY_RUNTIME')
        with zipfile.ZipFile(path) as archive: seen+=int(main.replace('.','/')+'.class' in archive.namelist())
    if seen!=1: raise ValueError('ONE_ACTUAL_MAIN_CLASS:'+main)
    return os.pathsep.join(map(str,paths)),paths
def stop_owned_process(process, grace_seconds):
    """Bound only this owned direct child; interruption never renews its deadlines."""
    grace_end = time.monotonic() + grace_seconds
    final_end = grace_end + 10
    item = {'pid': process.pid, 'wasRunning': None, 'forced': False,
            'processExited': False, 'exitCode': None, 'stopFailures': []}
    interrupted = None
    def failed(stage, failure):
        nonlocal interrupted
        item['stopFailures'].append({'stage': stage, 'type': type(failure).__name__})
        if interrupted is None and isinstance(failure, (KeyboardInterrupt, SystemExit)):
            interrupted = failure
    def wait_until(deadline):
        while time.monotonic() < deadline:
            try:
                if process.poll() is not None:
                    return True
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    return False
                process.wait(timeout=remaining)
                return time.monotonic() < deadline and process.poll() is not None
            except subprocess.TimeoutExpired:
                return False
            except (KeyboardInterrupt, SystemExit) as failure:
                failed('wait', failure)
            except BaseException as failure:
                failed('wait', failure)
                return False
        return False
    try:
        item['wasRunning'] = process.poll() is None
    except BaseException as failure:
        failed('poll', failure)
    if item['wasRunning'] is not False:
        item['signal'] = 'SIGTERM'
        try:
            process.send_signal(signal.SIGTERM)
        except ProcessLookupError:
            item['signalRace'] = 'PROCESS_ALREADY_EXITED'
        except BaseException as failure:
            failed('signal', failure)
        if not wait_until(grace_end):
            item['forced'] = True
            while time.monotonic() < final_end:
                try:
                    process.kill()
                    break
                except ProcessLookupError:
                    break
                except (KeyboardInterrupt, SystemExit) as failure:
                    failed('kill', failure)
                except BaseException as failure:
                    failed('kill', failure)
                    break
            wait_until(final_end)
    try:
        item['exitCode'] = process.poll()
        item['processExited'] = item['exitCode'] is not None
    except BaseException as failure:
        failed('final-poll', failure)
    return item, interrupted


def restore_interruption(primary, interruptions):
    if isinstance(primary, (KeyboardInterrupt, SystemExit)):
        raise primary
    if interruptions:
        if primary is not None:
            raise interruptions[0] from primary
        raise interruptions[0]


def scenario_passed(result, processes, stops):
    return bool(result.get('trajectoryPassed') and not result.get('firstFailure')
                and not result.get('failure') and result.get('inputsStable')
                and not result.get('cleanupFailures') and not result.get('evidenceFailures')
                and set(processes) == set(stops)
                and {'peer', 'host', 'host-restart'} <= set(stops)
                and all(isinstance(item, dict) and item.get('processExited')
                        and not item.get('forced') and not item.get('stopFailures')
                        and item.get('exitCode') in (0, 143, -signal.SIGTERM)
                        for item in stops.values()))


def main(config_file,directory):
    c=json.loads(config_file.read_bytes())
    if set(c)!={'schema','java','hostClasspathFile','clientClasspathFile','jdbcUrl','jdbcUser','jdbcPasswordFile'} or c['schema']!='example.managed-child-run/1': raise ValueError('RUN_CONFIG')
    match=re.fullmatch(r'jdbc:postgresql://127\.0\.0\.1:([0-9]+)/[A-Za-z0-9_-]+',c['jdbcUrl'])
    if not match: raise ValueError('EXPLICIT_OWNED_CHILD_DATABASE')
    host_cp,host_jars=classpath(c['hostClasspathFile'],HOST);client_cp,client_jars=classpath(c['clientClasspathFile'],CLIENT)
    java=str(Path(c['java']).resolve(strict=True));password=Path(c['jdbcPasswordFile']).resolve(strict=True)
    directory.mkdir();controls=directory/'controls';controls.mkdir();bundles=directory/'bundles';bundles.mkdir();secrets=directory/'secrets';secrets.mkdir(mode=0o700)
    for name in ('business-token','model-token','material-key','inbox-key'):
        write(secrets/name,base64.b64encode(os.urandom(32)) if name.endswith('-key') else os.urandom(24).hex().encode());(secrets/name).chmod(0o600)
    inputs=set(host_jars+client_jars+[Path(java),config_file,Path(__file__),HERE/'child_model_peer.py',HERE.parent/'config/initialize.template.json'])
    before={str(path):sha(path) for path in sorted(inputs)};write(directory/'inputs-before.json',before)
    write(directory/'classpath-bindings.json',{'host':[{'path':str(p),'sha256':sha(p)} for p in host_jars],'client':[{'path':str(p),'sha256':sha(p)} for p in client_jars]})
    processes={};logs={};commands=[];stops={};result={'passed':False,'scope':'PUBLIC_AUTHOR_SERVICE_HTTP_AND_ORIGINAL_IDENTITY_RESTART','phases':{},'controlledProtocolOnly':True,'managedServiceMainQualification':False,'fullChildQualification':False}
    primary_error = None; interruptions = []
    def record(name,argv):
        commands.append({'stage':name,'argv':argv});(directory/'commands.json').write_bytes(encoded(commands))
    def execute(name,argv,timeout=120):
        record(name,argv)
        with (directory/(name+'.log')).open('wb') as output: completed=subprocess.run(argv,stdout=output,stderr=subprocess.STDOUT,timeout=timeout)
        if completed.returncode: raise RuntimeError(name+'_EXIT_'+str(completed.returncode))
    def start(name,argv):
        record(name,argv);logs[name]=(directory/(name+'.log')).open('wb');processes[name]=subprocess.Popen(argv,stdout=logs[name],stderr=subprocess.STDOUT);result[name+'Pid']=processes[name].pid
    def wait_file(name,file,seconds):
        end=time.monotonic()+seconds
        while not file.is_file():
            if processes[name].poll() is not None: raise RuntimeError(name+'_EXIT_BEFORE_READY')
            if time.monotonic()>=end: raise RuntimeError(name+'_READY_TIMEOUT')
            time.sleep(.03)
        return json.loads(file.read_bytes())
    def ready(name):
        end=time.monotonic()+45
        while time.monotonic()<end:
            for line in (directory/(name+'.log')).read_text(errors='replace').splitlines():
                if line.startswith('READY '):
                    uri=line[6:]
                    if not uri.startswith('http://127.0.0.1:'): raise RuntimeError('HOST_ACTUAL_LOOPBACK_URI')
                    return uri
            if processes[name].poll() is not None: raise RuntimeError(name+'_EXIT_BEFORE_READY')
            time.sleep(.03)
        raise RuntimeError(name+'_READY_TIMEOUT')
    def stop(name,required=True):
        if name in stops:return stops[name]
        item, interrupted = stop_owned_process(processes[name], 35)
        stops[name] = item
        if interrupted is not None:interruptions.append(interrupted)
        write(directory/(name+'-stop.json'),item)
        if interrupted is not None:raise interrupted
        if item['stopFailures'] or (required and (not item['processExited'] or item['forced']
                or item['exitCode'] not in (0,143,-signal.SIGTERM))):
            raise RuntimeError(name+'_STOP_UNCONFIRMED')
        return item
    try:
        peer_config=directory/'peer-config.json';write(peer_config,{'schema':'example.child-model-peer/1','port':0,'credentialFile':str(secrets/'model-token'),'controlDirectory':str(controls),'evidenceDirectory':str(directory/'peer-evidence')})
        start('peer',[sys.executable,str(HERE/'child_model_peer.py'),str(peer_config)])
        peer=wait_file('peer',directory/'peer-evidence/ready.json',10)
        if peer.get('schema')!='example.child-peer-ready/1' or peer.get('pid')!=processes['peer'].pid:raise RuntimeError('EXACT_PEER_READY')
        for role in ('parent','target'):write(directory/(role+'-definition.json'),{'schema':'example.managed-child-definition/1','role':role,'endpoint':peer['endpoint']})
        execute('prepare-parent',[java,'-Xmx384m','-cp',host_cp,HOST,str(controls),'prepare-children',str(directory/'parent-definition.json'),str(bundles/'parent')])
        execute('prepare-target',[java,'-Xmx384m','-cp',host_cp,HOST,str(controls),'prepare',str(directory/'target-definition.json'),str(bundles/'target')])
        def release(stage):
            values=[json.loads(line) for line in (directory/(stage+'.log')).read_text().splitlines() if line.startswith('{')]
            ref=values[-1]['releaseRef']
            if not re.fullmatch(r'sha256:[0-9a-f]{64}',ref):raise RuntimeError('ORIGINAL_PREPARED_RELEASE_REQUIRED')
            return ref
        host=json.loads((HERE.parent/'config/initialize.template.json').read_bytes())
        host['source']={'url':c['jdbcUrl'],'user':c['jdbcUser'],'password':{'file':str(password)}}
        host['inboxKey']={'file':str(secrets/'inbox-key')};host['material']['keys'][0]['secret']={'file':str(secrets/'material-key')}
        for role,entry in zip(('parent','target'),host['releases']):
            entry['bundle']=str(bundles/role);entry['credentials'][0]['secret']={'file':str(secrets/'model-token')}
        host['defaultReleaseRef']=release('prepare-parent');host['children']['targets'][0]['releaseRef']=release('prepare-target')
        host['auth']['business'][0]['tokens']=[{'file':str(secrets/'business-token')}]
        host['children']['state']['path']=str(directory/'child-target-state.json')
        host_config=directory/'host-initialize.json';write(host_config,host)
        restored=copy.deepcopy(host);restored['children']['state']['mode']='RESTORE';restore_config=directory/'host-restore.json';write(restore_config,restored)
        install=directory/'install-config.json';write(install,{'schema':'cfa.managed-read-install/v1','source':host['source']})
        execute('install',[java,'-Xmx384m','-cp',host_cp,HOST,str(controls),'admin-install',str(install)])
        start('host',[java,'-Xmx384m','-cp',host_cp,HOST,str(controls),'serve-children',str(host_config)]);uri=ready('host')
        client_config=directory/'client-config.json';client={'schema':'example.managed-child-http/1','sessionBaseUri':uri,'credentialFile':str(secrets/'business-token'),'issuerId':'child-consumer','subjectId':'child-owner','commandPrefix':'original-child','controlDirectory':str(controls),'targetStateFile':str(directory/'child-target-state.json'),'targetId':'controlled-child'};write(client_config,client)
        execute('exercise',[java,'-Xmx384m','-cp',client_cp,CLIENT,'exercise',str(client_config),str(directory/'exercise')],160)
        parent_receipt=json.loads((directory/'exercise/create-parent-receipt.json').read_bytes())
        parent_profile=parent_receipt['effectiveProfile']['value'];parent_limits=parent_profile['limits']['session']
        if (parent_profile['capabilities']!=['CHILD_SESSIONS'] or parent_limits['maxSessionUpdates']!='0'
                or parent_limits['maxSessionPauseCauses']!='0'):raise RuntimeError('EXACT_CHILD_ONLY_PARENT_PROFILE')
        result['parentProfile']={'digest':parent_receipt['effectiveProfile']['digest'],'capabilities':parent_profile['capabilities'],
                                 'maxSessionUpdates':parent_limits['maxSessionUpdates'],'maxSessionPauseCauses':parent_limits['maxSessionPauseCauses']}
        result['phases']['exercise']=json.loads((directory/'exercise/result.json').read_bytes());stop('host')
        original_descriptor=sha(directory/'child-target-state.json');start('host-restart',[java,'-Xmx384m','-cp',host_cp,HOST,str(controls),'serve-children',str(restore_config)]);client['sessionBaseUri']=ready('host-restart');restart=directory/'client-restart-config.json';write(restart,client)
        execute('verify',[java,'-Xmx384m','-cp',client_cp,CLIENT,'verify',str(restart),str(directory/'exercise'),str(directory/'verify-result.json')],60)
        result['phases']['restart']=json.loads((directory/'verify-result.json').read_bytes());result['originalTargetStateStable']=original_descriptor==sha(directory/'child-target-state.json');stop('host-restart');stop('peer')
        result['peer']=json.loads((directory/'peer-evidence/result.json').read_bytes());result['trajectoryPassed']=result['originalTargetStateStable'] and all(value.get('passed') for value in result['phases'].values()) and result['peer']['passed']
    except BaseException as failure:
        primary_error = failure
        result['firstFailure'] = {'stage': 'execution', 'type': type(failure).__name__, 'reason': str(failure)}
    finally:
        cleanup_failures = []
        def evidence(label, action):
            nonlocal primary_error
            try:
                return action()
            except BaseException as failure:
                result.setdefault('evidenceFailures', []).append({'stage': label, 'type': type(failure).__name__})
                if primary_error is None:
                    primary_error = failure
                if isinstance(failure, (KeyboardInterrupt, SystemExit)):
                    interruptions.append(failure)
                return None
        for name in reversed(processes):
            try:
                stop(name, False)
            except BaseException as failure:
                cleanup_failures.append({'process': name, 'pid': processes[name].pid, 'type': type(failure).__name__})
                if primary_error is None:
                    primary_error = failure
                if isinstance(failure, (KeyboardInterrupt, SystemExit)):
                    interruptions.append(failure)
        for name, output in logs.items():
            try:
                output.close()
            except BaseException as failure:
                cleanup_failures.append({'process': name, 'resource': 'log', 'type': type(failure).__name__})
                if primary_error is None:
                    primary_error = failure
                if isinstance(failure, (KeyboardInterrupt, SystemExit)):
                    interruptions.append(failure)
        result['cleanupFailures'] = cleanup_failures
        if 'firstFailure' in result:
            original = result['firstFailure']
            result['failure'] = original['type'] + ':' + original['reason']
        after = evidence('input-hashes', lambda: {path:sha(Path(path)) for path in before})
        if after is not None:
            result['inputsStable'] = before == after
            evidence('inputs-after', lambda: write(directory/'inputs-after.json',after))
        result['stops'] = stops
        result['passed'] = scenario_passed(result, processes, stops)
        def report():
            suite=ET.Element('testsuite',name='managed-child-original-http',tests='1',failures='0' if result['passed'] else '1',skipped='0')
            case=ET.SubElement(suite,'testcase',name='new-session-follow-up-and-original-restart',classname=CLIENT)
            if not result['passed']:ET.SubElement(case,'failure',message=result.get('failure','oracle or cleanup failed')).text=json.dumps(result,ensure_ascii=False)
            write(directory/'execution-report.xml',ET.tostring(suite,encoding='utf-8',xml_declaration=True))
        # A passing JUnit requires a written result; both artifacts and exit status remain required.
        result_written = evidence('result', lambda: (write(directory/'result.json',result), True)[1])
        result['passed'] = scenario_passed(result, processes, stops)
        report_written = evidence('execution-report', lambda: (report(), True)[1])
        result['passed'] = scenario_passed(result, processes, stops)
        if result_written and report_written is not True:
            # Invalidate only the result this invocation successfully created.
            evidence('result-after-report-failure', lambda: (directory/'result.json').write_bytes(encoded(result)))
            result['passed'] = scenario_passed(result, processes, stops)
    restore_interruption(primary_error, interruptions)
    print(json.dumps({'passed':result['passed'],'failure':result.get('failure'),'ownedPids':[p.pid for p in processes.values()]}),flush=True)
    return 0 if result['passed'] else 1
if __name__=='__main__':
    parser=argparse.ArgumentParser();parser.add_argument('config',type=Path);parser.add_argument('new_directory',type=Path);args=parser.parse_args();raise SystemExit(main(args.config.resolve(),args.new_directory.resolve()))
