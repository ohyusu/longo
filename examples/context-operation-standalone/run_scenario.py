#!/usr/bin/env python3
"""Run an owned Local Context scenario against exact supplied installed JARs; never builds or installs."""
from __future__ import annotations
import argparse, hashlib, json, os, subprocess, sys, time
from pathlib import Path
BASE=Path(__file__).resolve().parent
TRACES={'normal':{'seed':2,'origin':1,'summary':1,'suffix':1,'adopt':1},'baseline':{'seed':2,'origin':1,'suffix':1,'adopt':1},'retrieval':{'seed':2,'origin':1,'retrieval':1},'retrieval-revoke':{'seed':2,'origin':1},'budget':{'seed':2,'origin':1},'cancel':{'seed':2,'origin':1,'summary':1},'deadline':{'seed':2,'origin':1,'summary':1},'ack':{'seed':2,'origin':1,'summary':1},'revoke-final':{'seed':2,'origin':1,'late-final':1},'revoke-tool':{'seed':2,'origin':1,'late-tool':1}}
def require(ok,code):
    if not ok:raise RuntimeError(code)
def write(path,value):
    with path.open('x') as stream:json.dump(value,stream,indent=2)
def hashes(paths):
    result={}
    for path in paths:
        require(path.exists() and '*' not in str(path),'EXACT_INPUT_REQUIRED')
        for source in sorted(path.rglob('*.class')) if path.is_dir() else [path]:result[str(source)]=hashlib.sha256(source.read_bytes()).hexdigest()
    return result
def consumer_finished(process, deadline, outcome):
    code = process.poll()
    if time.monotonic() >= deadline:
        outcome['consumerTimedOut'] = True
        raise RuntimeError('CONSUMER_100_SECOND_BOUND')
    if code is None:
        return False
    outcome['consumerExitCode'] = code
    outcome['executionCompleted'] = True
    return True

def stop(process, outcome, label):
    """Bound cleanup of this owned child; do not infer the state of descendants."""
    if process is None:
        return []
    failures = []
    outcome[label + 'Reaped'] = False

    def failed(error):
        failures.append(error)
        outcome.setdefault('cleanupFailures', []).append(
            {'process': label, 'type': type(error).__name__, 'message': str(error)})

    graceful_deadline = time.monotonic() + 8
    final_deadline = graceful_deadline + 5
    for action, deadline, forced in (
            (process.terminate, graceful_deadline, False),
            (process.kill, final_deadline, True)):
        signalled = False
        while True:
            try:
                if time.monotonic() >= deadline:
                    break
                code = process.poll()
                if code is not None:
                    outcome[label + 'ExitCode'] = code
                    outcome[label + 'Reaped'] = True
                    return failures
                if not signalled:
                    if forced:
                        outcome['forced' + label.title() + 'Kill'] = True
                    action()
                    signalled = True
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                outcome[label + 'ExitCode'] = process.wait(timeout=remaining)
                outcome[label + 'Reaped'] = True
                return failures
            except subprocess.TimeoutExpired:
                break
            except KeyboardInterrupt as interrupted:
                failed(interrupted)
            except BaseException as failure:
                failed(failure)
                break
    try:
        code = process.poll()
        outcome[label + 'ExitCode'] = code
        outcome[label + 'Reaped'] = code is not None
    except BaseException as failure:
        failed(failure)
    if not outcome[label + 'Reaped']:
        outcome[label + 'CleanupTimeout'] = True
        failed(RuntimeError('OWNED_PROCESS_NOT_REAPED'))
    return failures

def stop_all(owned, outcome):
    failures = []
    for label, process in owned:
        try:
            failures.extend(stop(process, outcome, label))
        except BaseException as failure:
            failures.append(failure)
            outcome.setdefault('cleanupFailures', []).append(
                {'process': label, 'type': type(failure).__name__, 'message': str(failure)})
    outcome['cleanupCompleted'] = all(
        process is None or outcome.get(label + 'Reaped') for label, process in owned)
    return failures

def scenario_passed(outcome, scenario):
    return (outcome.get('executionCompleted') and not outcome.get('consumerTimedOut')
            and not outcome.get('failureType') and not outcome.get('cleanupFailures')
            and not outcome.get('evidenceFailureType') and outcome.get('cleanupCompleted')
            and outcome.get('consumerExitCode') == 0 and outcome.get('peerExitCode') == 0
            and outcome.get('inputsStable') and outcome.get('ownedPeerStopped')
            and not outcome.get('peerFailures') and outcome.get('exactPeerTrace')
            and not any(key.startswith('forced') for key in outcome)
            and (scenario != 'ack' or outcome.get('proxyPassed')))

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--java',type=Path,required=True);p.add_argument('--classpath-file',type=Path,required=True);p.add_argument('--output',type=Path,required=True);p.add_argument('--driver',choices=['direct','http'],required=True);p.add_argument('--scenario',choices=[*TRACES,'cas'],default='normal');a=p.parse_args()
    require(a.scenario!='ack' or a.driver=='http','ACK_REQUIRES_HTTP')
    java=a.java.resolve();require(java.is_file() and os.access(java,os.X_OK),'EXECUTABLE_JAVA_REQUIRED')
    output=a.output.resolve();output.mkdir(parents=True,exist_ok=False);output.chmod(0o700)
    cp=a.classpath_file.read_text().strip();paths=[Path(x) for x in cp.split(os.pathsep)];require(all(x.is_absolute() and x.is_file() and x.suffix=='.jar' for x in paths),'EXACT_ABSOLUTE_INSTALLED_JARS_REQUIRED')
    inputs=paths+[BASE/'controlled_provider.py',BASE/'controlled_transport.py',BASE/'run_scenario.py']+sorted((BASE/'src').rglob('*.java'))+[BASE/'pom.xml',java]
    before=hashes(inputs);write(output/'inputs-before.json',before)
    env={k:v for k,v in os.environ.items() if k in {'PATH','HOME','TMPDIR','LANG','LC_ALL'}}
    peer_command=[sys.executable,str(BASE/'controlled_provider.py'),'--output',str(output/'peer'),'--mode',('retrieval' if a.scenario=='retrieval-revoke' else 'cancel' if a.scenario=='deadline' else a.scenario)]
    consumer_command=[str(java),'-Xmx192m','-cp',cp,'example.contextoperation.ContextHostMain',str(output/'config.json'),str(output/'result.json')]
    commands={'peer':peer_command,'consumer':consumer_command,'buildOrInstall':False,'scope':'INSTALLED_ARTIFACT_LOCAL_CONSUMER'}
    outcome={'consumerExitCode':None,'peerExitCode':None,'inputsStable':False,'scope':'INSTALLED_ARTIFACT_LOCAL_CONSUMER','formalArtifacts':'SUPPLIED_INSTALLED_JARS'}
    peer=consumer=proxy=None
    failures=[]
    try:
        with (output/'peer.log').open('xb') as peer_log,(output/'consumer.log').open('xb') as consumer_log,(output/'proxy.log').open('xb') as proxy_log:
            peer=subprocess.Popen(peer_command,stdout=peer_log,stderr=subprocess.STDOUT,env=env,cwd=output)
            until=time.monotonic()+10;ready=output/'peer/ready.json'
            while True:
                ready_seen=ready.is_file()
                require(time.monotonic()<until,'OWNED_PEER_NOT_READY')
                if ready_seen:break
                require(peer.poll() is None,'OWNED_PEER_NOT_READY')
                time.sleep(.02)
            cfg=json.loads(ready.read_text());write(output/'config.json',{'schema':'example.context-operation-host/1','driver':a.driver,'scenario':a.scenario,'endpointUri':cfg['endpointUri'],'credentialFile':cfg['credentialFile'],'controlDirectory':cfg['controlDirectory']})
            consumer=subprocess.Popen(consumer_command,stdout=consumer_log,stderr=subprocess.STDOUT,env=env,cwd=output);until=time.monotonic()+100
            while not consumer_finished(consumer,until,outcome):
                host_ready=output/'host-http-ready.json'
                if a.scenario=='ack' and proxy is None and host_ready.is_file():
                    upstream=json.loads(host_ready.read_text())['sessionBaseUri'];proxy_command=[sys.executable,str(BASE/'controlled_transport.py'),'--upstream-session-base',upstream,'--output',str(output/'ack-proxy')];commands['proxy']=proxy_command;proxy=subprocess.Popen(proxy_command,stdout=proxy_log,stderr=subprocess.STDOUT,env=env,cwd=output)
                time.sleep(.02)
    except BaseException as failure:
        failures.append(failure)
        outcome['failureType']=type(failure).__name__;outcome['failureMessage']=str(failure)
    finally:
        failures.extend(stop_all((('consumer',consumer),('proxy',proxy),('peer',peer)),outcome))
        try:
            write(output/'commands.json',commands);after=hashes(inputs);outcome['inputsStable']=before==after;write(output/'inputs-after.json',after)
            oracle=output/'peer/evidence/provider-oracle.json'
            if oracle.is_file():
                facts=json.loads(oracle.read_text());outcome['actualProviderEntries']=len(facts['attempts']);outcome['actualReturnedResponses']=len(facts['returned']);outcome['peerFailures']=facts['failures'];outcome['ownedPeerStopped']=facts['stopped']
                expected=TRACES.get(a.scenario)
                if a.scenario=='cas':
                    winners={name:count for name,count in facts['seen'].items() if name in {'cas-a','cas-b'}};expected={'seed':2,'origin':1,**winners};outcome['exactlyOneCasProvider']=len(winners)==1 and sum(winners.values())==1
                outcome['exactPeerTrace']=facts['seen']==expected and len(facts['attempts'])==sum(expected.values()) and len(facts['returned'])==sum(expected.values()) and (a.scenario!='cas' or outcome['exactlyOneCasProvider'])
            if a.scenario=='ack':
                proxy_oracle=output/'ack-proxy/proxy-oracle.json';facts=json.loads(proxy_oracle.read_text()) if proxy_oracle.is_file() else {};outcome['proxyPassed']=outcome.get('proxyExitCode')==0 and facts.get('stopped') and facts.get('committedReplyDropped') and not facts.get('failures') and not outcome.get('forcedProxyKill')
        except BaseException as failure:
            failures.append(failure)
            outcome['evidenceFailureType']=type(failure).__name__;outcome['evidenceFailureMessage']=str(failure)
        try:
            write(output/'verification-result.json',outcome)
        except BaseException as failure:
            failures.append(failure)
    if failures:
        interrupted=next((failure for failure in failures if isinstance(failure,KeyboardInterrupt)),None)
        if interrupted is not None and interrupted is not failures[0]:
            raise interrupted from failures[0]
        raise interrupted if interrupted is not None else failures[0]
    require(scenario_passed(outcome,a.scenario),'CONTEXT_CONSUMER_FAILED')
    print(json.dumps(outcome))
if __name__=='__main__':main()
