#!/usr/bin/env python3
"""Run explicit test-only composition or externally qualified default entry.

PostgreSQL lifecycle and migrations remain external. This is a controlled model
protocol fixture. Client and App Server launcher may be selected explicitly;
production and model-quality qualification are separate.
"""
from pathlib import Path
import argparse,json,os,subprocess,sys,hashlib,time,signal,re
from urllib.parse import urlparse
from verify_managed_package import ServiceProcess, libpq_environment

def main(argv=None):
 p=argparse.ArgumentParser(description=__doc__);p.add_argument('deployment');p.add_argument('--bun',default='bun')
 p.add_argument('--scope',required=True,choices=['INTEGRATION_TEST_ONLY','LIVE'])
 p.add_argument('--client-entry',help='Absolute source or installed SDK entry; defaults to the prepared checkout')
 p.add_argument('--app-server-launcher',help='Installed bin/longo executable; uses app-server with the original product configuration')
 p.add_argument('--browser',action='store_true',help='Use actual installed Web/Chromium, with waiting SIGKILL and original delivery recovery')
 p.add_argument('--playwright-module',help='Absolute installed Playwright module entry required with --browser')
 p.add_argument('--psql',default='psql',help='PostgreSQL client for the independent browser recovery oracle')
 p.add_argument('--service-jfr-settings',help='Optional existing JFC file; records only service JVMs into the private run directory')
 p.add_argument('--app-server-jfr-settings',help='Optional existing JFC file; records each AppServer JVM privately without changing JSONL stdout')
 a=p.parse_args(argv);a.integration=a.scope=='INTEGRATION_TEST_ONLY';os.umask(0o077)
 file=Path(a.deployment).resolve(strict=True);d=json.loads(file.read_text());root=Path(d['directory']);base=Path(__file__).resolve().parent
 jfr_settings=Path(a.service_jfr_settings).resolve(strict=True) if a.service_jfr_settings else None
 if jfr_settings and (not jfr_settings.is_file() or ',' in str(jfr_settings) or ',' in str(root)):
  raise SystemExit('JFR requires a settings file and paths without commas')
 app_jfr_settings=Path(a.app_server_jfr_settings).resolve(strict=True) if a.app_server_jfr_settings else None
 if app_jfr_settings and (not app_jfr_settings.is_file() or ',' in str(app_jfr_settings) or ',' in str(root)):
  raise SystemExit('AppServer JFR requires a settings file and paths without commas')
 app_launcher=Path(a.app_server_launcher).resolve(strict=True) if a.app_server_launcher else None
 if app_launcher and (not app_launcher.is_file() or not os.access(app_launcher,os.X_OK)):
  raise SystemExit('App Server launcher must be an executable file')
 if app_launcher and app_jfr_settings:
  raise SystemExit('App Server JFR settings apply only to the direct Java launch')
 playwright_module=Path(a.playwright_module).resolve(strict=True) if a.playwright_module else None
 if a.browser and (not a.integration or app_launcher is None or playwright_module is None or not playwright_module.is_file()):
  raise SystemExit('--browser requires INTEGRATION_TEST_ONLY, installed --app-server-launcher and --playwright-module')
 if not a.browser and playwright_module is not None:
  raise SystemExit('--playwright-module requires --browser')
 client_entry=Path(a.client_entry).resolve(strict=True) if a.client_entry else (Path(d['repository'])/'product/clients/typescript/src/index.ts').resolve(strict=True)
 service_config=root/'private/service.integration.json' if a.integration else Path(d['serviceConfiguration']);config=json.loads(service_config.read_text())
 registry=Path(config['retention']['qualificationRegistry']);snapshot=json.loads(registry.read_text())
 expected={r['compatibilityRef'] for r in config['releases']}
 scope='INTEGRATION_TEST_ONLY' if a.integration else 'LIVE'
 selected={r['compatibilityRef'] for r in snapshot['records'] if r['status']=='ACTIVE' and r['scope']==scope}
 if not expected<=selected:raise SystemExit('Existing ACTIVE/'+scope+' records are required; this runner never issues qualification')
 jars=d['classpath'];before={path:hashlib.sha256(Path(path).read_bytes()).hexdigest() for path in jars};processes=[];commands=[]
 def package_snapshot():
  package=app_launcher.parent.parent
  if app_launcher.name!='longo' or app_launcher.parent.name!='bin' or not (package/'distribution.json').is_file():
   raise RuntimeError('Browser requires installed package bin/longo')
  declared=[(package/item['path']).resolve(strict=True) for item in json.loads((package/'distribution.json').read_text())['runtime']]
  if declared!=[Path(path).resolve(strict=True) for path in jars] or any(not path.is_relative_to(package) for path in declared):
   raise RuntimeError('Browser deployment differs from the exact installed runtime')
  files={}
  for path in sorted(package.rglob('*')):
   if path.is_symlink():raise RuntimeError('Browser package symlink is outside the fixture contract')
   if path.is_file():files[str(path.relative_to(package))]={'sha256':hashlib.sha256(path.read_bytes()).hexdigest(),'mode':path.stat().st_mode&0o777}
  return files
 package_before=None
 def start(name,argv):
  if jfr_settings and name.startswith('service-'):
   recording='-XX:StartFlightRecording=filename='+str(root/(name+'.jfr'))+',settings='+str(jfr_settings)+',dumponexit=true,maxsize=64m'
   argv=[argv[0],recording,*argv[1:]]
  commands.append(argv);owner=ServiceProcess(root/(name+'.log'));processes.append(owner)
  owner.start(argv,root,os.environ.copy());return owner
 def stop(proc):
  proc.stop();processes.remove(proc)
 def consumer(mode):
  argv=[a.bun,str(base/'consume.ts'),str(file),mode];commands.append(argv)
  environment=os.environ.copy()
  environment['LONGO_WORKSPACE_CLIENT_ENTRY']=str(client_entry)
  environment.pop('LONGO_WORKSPACE_APP_SERVER_JFR_SETTINGS',None)
  environment.pop('LONGO_WORKSPACE_APP_SERVER_LAUNCHER',None)
  if app_launcher:environment['LONGO_WORKSPACE_APP_SERVER_LAUNCHER']=str(app_launcher)
  if app_jfr_settings:environment['LONGO_WORKSPACE_APP_SERVER_JFR_SETTINGS']=str(app_jfr_settings)
  result=subprocess.run(argv,cwd=root,env=environment,text=True,capture_output=True,timeout=300)
  (root/('consumer-'+mode+'.stdout')).write_text(result.stdout);(root/('consumer-'+mode+'.stderr')).write_text(result.stderr)
  if result.returncode!=0:raise RuntimeError('External consumer '+mode+' failed')
  return result.returncode
 def browser_consumer():
  environment=os.environ.copy()
  environment['LONGO_WORKSPACE_APP_SERVER_LAUNCHER']=str(app_launcher)
  argv=[a.bun,str(base/'consume-browser.ts'),str(file),str(playwright_module)];commands.append(argv)
  stdout=root/'private/browser-consumer.stdout';stderr=root/'private/browser-consumer.stderr'
  child=None
  def source_snapshot(label):
   database=config['database'];address=urlparse(database['url'].removeprefix('jdbc:'))
   if (not database['url'].startswith('jdbc:postgresql://') or address.hostname != '127.0.0.1'
       or address.port is None or not 1024 <= address.port <= 65535 or address.query or address.fragment
       or address.username or address.password or not re.fullmatch(r'/longo_workspace_[a-z0-9][a-z0-9_]{0,31}', address.path)
       or database['user'] != address.path[1:]):
    raise RuntimeError('Browser oracle requires the explicit owned loopback database')
   sql="""SELECT json_build_object(
     'waits',(SELECT json_agg(json_build_object('waitId',wait_id,'runId',run_id,'sequence',occurrence_sequence,
       'processId',process_id,'invocationId',process_invocation_id,'frontierId',frontier_id,'elementId',element_id,
       'status',status,'createdAt',created_at,'deadline',due_at,'resolvedAt',resolved_at) ORDER BY run_id,occurrence_sequence)
       FROM cf_durable_wait WHERE kind='EXTERNAL' AND status='ACTIVE'),
     'interactions',(SELECT json_agg(json_build_object('sessionId',session_id,'turnId',turn_id,'interactionId',interaction_id,
       'waitId',source_wait_id,'sequence',source_occurrence_sequence,'elementId',source_element_id,
       'preparedCallRef',prepared_call_ref,'preparedViewRef',prepared_call_view_ref,'requestRevision',request_revision,
       'revision',revision,'state',interaction_state,'scope',command_scope_ref,'runId',binding_run_id,
       'createdAt',created_at,'approvalDeadline',approval_deadline) ORDER BY session_id,turn_id,interaction_ordinal)
       FROM cfa_durable_inbox WHERE interaction_state='OPEN'),
     'sessions',(SELECT count(*) FROM cfa_durable_session_head),
     'runs',(SELECT count(*) FROM cf_durable_run),
     'commands',(SELECT count(*) FROM cfa_durable_command),
     'effects',(SELECT count(*) FROM cf_durable_effect),
     'effectAttempts',(SELECT count(*) FROM cf_durable_effect_attempt),
     'emissions',(SELECT count(*) FROM cf_durable_emission),
     'modelAttempts',(SELECT count(*) FROM cfa_model_attempt),
     'commandDetails',(SELECT json_agg(json_build_object('id',command_id,'key',command_key,'kind',kind,'application',application)
       ORDER BY accepted_at,command_id) FROM cfa_durable_command),
     'turns',(SELECT json_agg(json_build_object('scope',h.command_scope_ref,'sessionId',t.session_id,
       'turnId',t.turn_id,'state',t.state,'runId',t.run_id) ORDER BY t.session_id,t.turn_id)
       FROM cfa_durable_submission t JOIN cfa_durable_session_head h USING(scope_id,session_id)))"""
   env=libpq_environment(os.environ,Path(database['passwordFile']).read_text().strip())
   observed=subprocess.run([a.psql,'-X','-w','-h',address.hostname,'-p',str(address.port or 5432),'-U',database['user'],
       '-d',address.path.removeprefix('/'),'-At','-v','ON_ERROR_STOP=1','-c',sql],capture_output=True,text=True,env=env,timeout=30)
   if observed.returncode!=0:
    (root/'private'/('browser-'+label+'-sql.stderr')).write_text(observed.stderr)
    raise RuntimeError('Independent original source oracle failed: '+label)
   value=json.loads(observed.stdout);value['modelRequests']=len(list((root/'model-transcript').glob('request-*.json')))
   with (root/'private'/('browser-'+label+'-source.json')).open('x') as output:output.write(json.dumps(value,indent=2)+'\n')
   delivered=not label.startswith('waiting')
   checkpoint=json.loads((root/'private/browser'/('delivered.json' if delivered else 'waiting.json')).read_text())
   reference=checkpoint['original']['reference']['ref']
   turns=[turn for turn in value['turns'] or [] if all(turn[key]==reference[key] for key in ('scope','sessionId','turnId'))]
   if len(turns)!=1 or delivered and turns[0]['state']!='TERMINAL':
    raise RuntimeError('Original UI reference does not bind exactly one stored Turn')
   cancelled=json.loads((root/'private/browser/cancel.json').read_text())
   frames=[(cancelled['cancelled']['create']['frame'],'CREATE_SESSION'),(cancelled['cancelled']['submit']['frame'],'SUBMIT'),
     (cancelled['cancellation']['frame'],'CANCEL_TURN'),(checkpoint['original']['create']['frame'],'CREATE_SESSION'),
     (checkpoint['original']['submit']['frame'],'SUBMIT')]
   if delivered:frames += [(checkpoint['mutationApproval']['frame'],'RESPOND'),(checkpoint['commandApproval']['frame'],'RESPOND')]
   stored={row['key']:row for row in value['commandDetails'] or []}
   if (value['sessions'],value['runs'],value['commands'],value['modelRequests'])!=(2,2,7 if delivered else 5,10 if delivered else 6) or len(stored)!=len(frames) or set(stored)!={frame['params']['commandKey'] for frame,_ in frames}:
    raise RuntimeError('Original browser fixture counts differ')
   for frame,kind in frames:
    command=stored.get(frame['params']['commandKey'])
    if command is None or command['kind']!=kind or kind in ('CANCEL_TURN','RESPOND') and command['application']!='APPLIED':
     raise RuntimeError('Original UI command key/kind/application differs from SQL')
   if (root/'model-transcript/failure.txt').exists():raise RuntimeError('Controlled model protocol oracle failed')
   if not delivered:
    waits=[wait for wait in value['waits'] or [] if wait['runId']==turns[0]['runId']]
    interactions=[item for item in value['interactions'] or [] if item['sessionId']==reference['sessionId'] and item['turnId']==reference['turnId']]
    if len(waits)!=1 or len(interactions)!=1:raise RuntimeError('Expected one original active Wait and approval inbox')
    wait,inbox=waits[0],interactions[0]
    if wait['waitId']!=inbox['waitId'] or wait['sequence']!=inbox['sequence'] or wait['elementId']!=inbox['elementId'] or wait['elementId']!='toolApproval' or inbox['scope']!=reference['scope'] or inbox['runId']!=turns[0]['runId']:
     raise RuntimeError('Original Wait/inbox causality differs')
   else:
    fixture=json.loads((root/'fixture-contract.json').read_text());source=root/'source'
    if hashlib.sha256((source/'verify.sh').read_bytes()).hexdigest()!=fixture['originalFiles']['verify.sh']:
     raise RuntimeError('Original target verifier changed')
    checked=subprocess.run(fixture['verificationArgv'],cwd=source,capture_output=True,timeout=30)
    (root/'private'/('browser-'+label+'-target-verify.stdout')).write_bytes(checked.stdout)
    (root/'private'/('browser-'+label+'-target-verify.stderr')).write_bytes(checked.stderr)
    if checked.returncode!=0 or checked.stdout!=b'PROJECT_VERIFY_OK\n' or checked.stderr!=b'':
     raise RuntimeError('Independent original target verifier failed')
   return value
  try:
   with stdout.open('wb') as out,stderr.open('wb') as err:
    owner=start('service-first',service_argv);pids=[owner.process.pid];restarts=[]
    child=subprocess.Popen(argv,cwd=root,env=environment,stdout=out,stderr=err,start_new_session=True)
    for phase,signal_name in [('waiting','SIGKILL'),('delivered','SIGTERM')]:
     marker=root/'private'/('browser-'+phase+'.json');deadline=time.monotonic()+360
     while not marker.exists():
      if child.poll() is not None:raise RuntimeError('Installed browser exited before '+phase+' checkpoint')
      if time.monotonic()>=deadline:raise RuntimeError('Installed browser checkpoint timed out: '+phase)
      time.sleep(.1)
     checkpoint=json.loads(marker.read_text())
     if checkpoint!={'stage':phase,'ready':True}:raise RuntimeError('Invalid browser checkpoint')
     before=source_snapshot(phase+'-before')
     if before['sessions']!=2 or before['runs']!=2 or before['commands']!=(5 if phase=='waiting' else 7):
      raise RuntimeError('Browser original Session/Run/command counts differ')
     previous=owner.process.pid
     if signal_name=='SIGKILL':
      owner.signal_group(signal.SIGKILL)
      if not owner.wait_settled(15) or owner.process.returncode!=-signal.SIGKILL:
       raise RuntimeError('Owned waiting service SIGKILL was not confirmed')
      owner.stop(strict=False);processes.remove(owner)
     else:stop(owner)
     owner=start('service-after-'+phase,service_argv);pids.append(owner.process.pid)
     if owner.process.pid==previous:raise RuntimeError('Service PID was reused')
     after=source_snapshot(phase+'-after')
     if before!=after:raise RuntimeError('Original SQL identities or execution attempts changed across '+phase+' recovery')
     receipt={'stage':phase,'previousPid':previous,'currentPid':owner.process.pid,'signal':signal_name}
     restarts.append(receipt)
     ack=root/'private'/('browser-'+phase+'-restarted.json');temporary=ack.with_suffix('.pending')
     temporary.write_text(json.dumps(receipt,indent=2)+'\n')
     os.link(temporary,ack);temporary.unlink()
    code=child.wait(timeout=240)
    if code!=0:raise RuntimeError('Installed browser consumer failed')
   observed=json.loads((root/'private/browser/result.json').read_text())
   if observed.get('passed') is not True:raise RuntimeError('Installed browser did not prove its scenario')
   if source_snapshot('final')!=after:raise RuntimeError('Portable reference recovery changed original execution evidence')
   return {'servicePids':pids,'serviceRestarts':restarts,'consumerExit':[code],'browserAcceptance':observed,
       'fullDeliveryPassed':True,'modelQualityClaim':False,'qualificationCreated':False,
       'scope':scope,'defaultBootstrapPositive':False,'productionQualificationClaim':False}
  finally:
   if child is not None:
    primary_failure=sys.exc_info()[1]
    def group_exists():
     try:os.killpg(child.pid,0);return True
     except ProcessLookupError:return False
    def settled(seconds):
     deadline=time.monotonic()+seconds
     while time.monotonic()<deadline:
      if child.poll() is not None and not group_exists():return True
      time.sleep(.05)
     return child.poll() is not None and not group_exists()
    for signum,seconds in [(signal.SIGTERM,30),(signal.SIGKILL,10)]:
     if not group_exists():break
     try:os.killpg(child.pid,signum)
     except ProcessLookupError:pass
     if settled(seconds):break
    confirmed=settled(1)
    (root/'private/browser-process-cleanup.json').write_text(json.dumps({'pid':child.pid,'exitCode':child.poll(),'groupAbsent':not group_exists(),'confirmed':confirmed},indent=2)+'\n')
    if not confirmed:
     if primary_failure is not None:
      if hasattr(primary_failure,'add_note'):primary_failure.add_note('Owned browser process group cleanup unconfirmed')
     else:raise RuntimeError('Owned browser process group cleanup unconfirmed')
 service_argv=[d['java'],'-Duser.home='+d['workerHome'],'-cp',os.pathsep.join(jars),'io.github.ohyusu.longo.service.ManagedServiceMain',
   'io.github.ohyusu.longo.producthost.session.ManagedWorkspaceServiceBootstrap',str(service_config)]
 try:
  if a.browser:
   package_before=package_snapshot()
   (root/'private/browser-package-before.json').write_text(json.dumps(package_before,indent=2)+'\n')
   verified=subprocess.run([str(app_launcher),'verify'],cwd=root,env=dict(os.environ,JAVA_EXECUTABLE=d['java'],LONGO_WORKER_HOME=d['workerHome']),capture_output=True,timeout=120)
   (root/'private/browser-package-verify.stdout').write_bytes(verified.stdout);(root/'private/browser-package-verify.stderr').write_bytes(verified.stderr)
   if verified.returncode!=0:raise RuntimeError('Installed browser package verify failed')
  if a.integration:
   # Require the qualification reader boundary; an earlier model/definition failure is not qualification evidence.
   negative_results=[]
   cases=[('test-scope',service_config,'FileRuntimeQualificationReader')]
   invalid_reference=json.loads(json.dumps(config));invalid_reference['releases'][0]['compatibilityRef']='sha256:'+'0'*64
   invalid_source=json.loads(json.dumps(config));invalid_source['source']['applicationId']='different-original-application'
   for name,value,location in [('invalid-compatibility',invalid_reference,'FileRuntimeQualificationReader'),
                                ('invalid-source',invalid_source,'ManagedWorkspaceServiceBootstrap')]:
    path=root/'private'/('negative-'+name+'.json');path.write_text(json.dumps(value,indent=2)+'\n');path.chmod(0o600)
    cases.append((name,path,location))
   for name,path,location in cases:
    argv=[*service_argv[:-1],str(path)];commands.append(argv)
    negative=subprocess.run(argv,cwd=root,capture_output=True,text=True,timeout=120)
    (root/('production-'+name+'-negative.stdout')).write_text(negative.stdout);(root/('production-'+name+'-negative.stderr')).write_text(negative.stderr)
    passed=negative.returncode==1 and 'READY ' not in negative.stdout and location in negative.stderr
    negative_results.append({'case':name,'exitCode':negative.returncode,'expectedLocation':location,'rejectedBeforeReady':passed})
    (root/'production-negative-results.json').write_text(json.dumps(negative_results,indent=2)+'\n')
    if not passed:raise RuntimeError('Default Bootstrap rejection failed expected original boundary: '+name)
   service_argv=[d['java'],'-Duser.home='+d['workerHome'],'-cp',os.pathsep.join([str(root/'helper-classes'),*jars]),
       'io.github.ohyusu.longo.producthost.session.IntegrationEntry','run',str(file)]
  start('model',[sys.executable,str(base/'model_server.py'),str(file)])
  if a.browser:result=browser_consumer()
  else:
   first=start('service-first',service_argv);first_code=consumer('first');first_pid=first.process.pid;stop(first)
   second=start('service-second',service_argv);second_code=consumer('restore');assert first_pid!=second.process.pid
   result={'firstServicePid':first_pid,'secondServicePid':second.process.pid,'consumerExit':[first_code,second_code],
       'fullDeliveryPassed':first_code==second_code==0,'modelQualityClaim':False,'qualificationCreated':False,
       'scope':scope,'defaultBootstrapPositive':not a.integration,'productionQualificationClaim':False}
 finally:
  primary_failure=sys.exc_info()[1];cleanup_failures=[]
  def remember(failure):
   pending=[failure]
   while pending:
    item=pending.pop(0)
    if any(item is previous for previous in cleanup_failures):continue
    cleanup_failures.append(item);pending.extend(getattr(item,'cleanup_failures',()))
  def cleanup(action):
   try:return action()
   except BaseException as failure:remember(failure)
  for proc in reversed(processes):cleanup(proc.stop)
  cleanup(lambda:(root/'run-commands.json').write_text(json.dumps(commands,indent=2)+'\n'))
  after=cleanup(lambda:{path:hashlib.sha256(Path(path).read_bytes()).hexdigest() for path in jars})
  if after is not None:
   cleanup(lambda:(root/'run-jar-fence.json').write_text(json.dumps({'before':before,'after':after,'drift':before!=after},indent=2)+'\n'))
  if package_before is not None:
   def check_package():
    package_after=package_snapshot()
    (root/'private/browser-package-fence.json').write_text(json.dumps({'before':package_before,'after':package_after,'drift':package_before!=package_after},indent=2)+'\n')
    if package_before!=package_after:raise RuntimeError('Installed package files, SHA or modes changed')
   cleanup(check_package)
  if cleanup_failures:
   cleanup(lambda:(root/'cleanup-failures.json').write_text(json.dumps(
       [type(item).__name__+': '+str(item) for item in cleanup_failures],indent=2)+'\n'))
   failure=primary_failure
   if failure is None:
    failure=next((item for item in cleanup_failures if not isinstance(item,Exception)),None)
    if failure is None:failure=RuntimeError('Owned process cleanup failed; see cleanup-failures.json')
   secondary=tuple(item for item in cleanup_failures if item is not failure)
   failure.cleanup_failures=tuple(getattr(failure,'cleanup_failures',()))+secondary
   if hasattr(failure,'add_note'):
    for item in secondary:failure.add_note('Workspace cleanup: '+type(item).__name__+': '+str(item))
   if primary_failure is None:raise failure
 if before!=after:raise RuntimeError('Production JAR drift')
 (root/'run-result.json').write_text(json.dumps(result,indent=2)+'\n')

if __name__=='__main__':main()