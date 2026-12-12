#!/usr/bin/env python3
"""Five real parent/child requests; only public command markers coordinate the controlled peer."""
import re
import argparse,hashlib,http.server,json,os,signal,threading,time,tempfile
from pathlib import Path

FIELDS={'schema','runId','providerTurnId','singlePhysicalAttempt','deadline','messages','tools','options'}
STAGES={'parent-1','child-one','parent-2','child-two','parent-3','source-suffix','branch'}
def parse(raw):
 def pairs(values):
  d={}
  for k,v in values:
   if k in d:raise ValueError('DUPLICATE_KEY')
   d[k]=v
  return d
 return json.loads(raw,object_pairs_hook=pairs,parse_constant=lambda _:(_ for _ in ()).throw(ValueError('NONFINITE')))
def write(path,value):
 b=value if isinstance(value,bytes) else (json.dumps(value,sort_keys=True,ensure_ascii=False)+'\n').encode()
 pending=None
 try:
  with tempfile.NamedTemporaryFile(mode='wb',dir=path.parent,prefix='.'+path.name+'.',suffix='.tmp',delete=False) as output:
   pending=Path(output.name)
   output.write(b);output.flush();os.fsync(output.fileno())
  os.link(pending,path) # Publish complete bytes without replacing an original marker.
 finally:
  if pending is not None:pending.unlink()
def message_text(m):
 if not isinstance(m,dict) or not {'id','role','content','toolCalls','metadata'}<=set(m):raise ValueError('MESSAGE_SHAPE')
 parts=m['content']
 if any(not isinstance(v,dict) or set(v)!={'kind','text'} or v['kind']!='TEXT' or not isinstance(v['text'],str) for v in parts):raise ValueError('TEXT_MESSAGE_PARTS')
 return ''.join(v['text'] for v in parts)
def collect_payload(messages,work,goal,expected):
 found=[]
 for m in messages:
  if m['role']!='TOOL':continue
  p=m.get('toolResultPayload')
  if not isinstance(p,dict) or not isinstance(p.get('structuredJson'),str):continue
  v=parse(p['structuredJson'])
  if v.get('workCommand')==work and v.get('goalRevision')==str(goal):
   if (v.get('schema')!='cfa.child-delivery/1' or v.get('outputText')!=expected
       or m.get('inResponseTo')!='collect_original_'+str(goal)
       or not isinstance(v.get('deliveryRef'),str) or not re.fullmatch(r'sha256:[0-9a-f]{64}',v['deliveryRef'])
       or not isinstance(v.get('source'),dict) or not v['source']
       or not isinstance(v.get('outputs'),list) or not v['outputs']):
    raise ValueError('EXACT_ORIGINAL_DELIVERY_REQUIRED')
   found.append({'messageId':m['id'],'callId':m.get('inResponseTo'),'deliveryRef':v['deliveryRef'],'source':v.get('source'),'payload':p})
 if len(found)!=1:raise ValueError('ONE_EXACT_COLLECT_RESULT_REQUIRED')
 return found[0]
def verify_original_collects(originals,proof):
 for label,current in proof.items():
  if originals.setdefault(label,current)!=current:raise ValueError('ORIGINAL_COLLECT_CHANGED:'+label)
class Peer:
 def __init__(self,c):
  if set(c)!={'schema','port','credentialFile','evidenceDirectory','controlDirectory'} or c['schema']!='example.child-model-peer/1':raise ValueError('CONFIG_FIELDS')
  self.evidence=Path(c['evidenceDirectory']);self.evidence.mkdir();self.controls=Path(c['controlDirectory']);self.controls.mkdir(exist_ok=True);self.credential=Path(c['credentialFile']).read_text().strip();self.port=c['port']
  if not self.credential or type(self.port)is not int or not 0<=self.port<=65535:raise ValueError('CONFIG_VALUES')
  self.original_collects={};self.lock=threading.Lock();self.count=0;self.parent_run=None;self.parent_count=0;self.child_runs={};self.physical=set();self.completed=set();self.failures=[];self.stop=threading.Event()
 def marker(self,name,run):
  end=time.monotonic()+40
  while not (self.controls/name).is_file():
   if self.stop.wait(.01) or time.monotonic()>=end:raise ValueError('ORIGINAL_PUBLIC_COMMAND_MARKER_TIMEOUT:'+name)
  v=parse((self.controls/name).read_bytes())
  if v.get('schema')!='example.managed-child-work-marker/1' or v.get('runId')!=run:raise ValueError('ORIGINAL_PUBLIC_WORK_IDENTITY')
  return v
 def response(self,raw):
  with self.lock:
   self.count+=1;n=self.count;write(self.evidence/f'request-{n:03}.json',raw)
  try:
   v=parse(raw)
   if not isinstance(v,dict) or set(v)!=FIELDS or v['schema']!='example.child-model-request/1':raise ValueError('REQUEST_SCHEMA')
   if not isinstance(v['messages'],list) or not 2<=len(v['messages'])<=1024:raise ValueError('MESSAGE_BOUND')
   messages=v['messages'];texts=[message_text(m) for m in messages];scenario=[t for m,t in zip(messages,texts) if m['role']=='USER' and t.startswith(('MANAGED_CHILD','BRANCH'))]
   if not scenario:raise ValueError('ORIGINAL_USER_INPUT_REQUIRED')
   if len({m['id'] for m in messages})!=len(messages):raise ValueError('MESSAGE_ID_COLLISION')
   with self.lock:
    physical=(v['runId'],v['providerTurnId'])
    if physical in self.physical or n>7:raise ValueError('DUPLICATE_OR_EXTRA_ATTEMPT')
    self.physical.add(physical)
    if scenario[-1]=='MANAGED_CHILD parent ORIGINAL_PARENT':
     if self.parent_run is None:self.parent_run=v['runId']
     if self.parent_run!=v['runId']:raise ValueError('PARENT_RUN_CHANGED')
     self.parent_count+=1;step=self.parent_count;stage='parent-'+str(step)
    elif scenario[-1] in ['MANAGED_CHILD goal ONE','MANAGED_CHILD goal TWO']:
     stage='child-one' if scenario[-1].endswith('ONE') else 'child-two';step=0
     if stage in self.child_runs or v['runId']==self.parent_run or v['runId'] in self.child_runs.values():raise ValueError('ORIGINAL_CHILD_RUN_IDENTITY')
     self.child_runs[stage]=v['runId']
    elif scenario[-1] in ['BRANCH SOURCE_SUFFIX','BRANCH FOLLOWUP']:
     stage='source-suffix' if scenario[-1].endswith('SOURCE_SUFFIX') else 'branch';step=0
     if v['runId']==self.parent_run or v['runId'] in self.child_runs.values():raise ValueError('BRANCH_REUSED_ORIGINAL_RUN')
     self.child_runs[stage]=v['runId']
    else:raise ValueError('EXACT_ORIGINAL_SCENARIO')
   proof={}
   if step:
    if 'child_collect' not in v['tools']:raise ValueError('PUBLISHED_COLLECT_TOOL_REQUIRED')
    if step==1:
     write(self.controls/'parent-request-1-pending.json',{'schema':'example.child-parent-pending/1','runId':v['runId'],'providerTurnId':v['providerTurnId'],'requestSha256':hashlib.sha256(raw).hexdigest()});work=self.marker('work-one-accepted.json',v['runId']);answer='COLLECT_CHILD_ONE'
    elif step==2:
     one=self.marker('work-one-accepted.json',v['runId']);proof['one']=collect_payload(messages,one['workCommand'],1,'CHILD_RESULT_ONE');write(self.controls/'parent-request-2-pending.json',{'schema':'example.child-parent-pending/1','runId':v['runId'],'providerTurnId':v['providerTurnId'],'requestSha256':hashlib.sha256(raw).hexdigest(),'originalOneObserved':True});work=self.marker('work-two-accepted.json',v['runId']);answer='COLLECT_CHILD_TWO'
    elif step==3:
     one=self.marker('work-one-accepted.json',v['runId']);two=self.marker('work-two-accepted.json',v['runId']);proof['one']=collect_payload(messages,one['workCommand'],1,'CHILD_RESULT_ONE');proof['two']=collect_payload(messages,two['workCommand'],2,'CHILD_RESULT_TWO');work=None;answer='PARENT_DONE'
    else:raise ValueError('EXTRA_PARENT_PROVIDER_CALL')
    calls=[] if work is None else [{'id':'collect_original_'+str(step),'toolName':'child_collect','inputKind':'JSON','metadata':{},'input':json.dumps({'workCommand':work['workCommand'],'goalRevision':work['goalRevision']},separators=(',',':'))}]
   else:
    if stage in ('source-suffix','branch'):
     for label,goal,expected in [('one',1,'CHILD_RESULT_ONE'),('two',2,'CHILD_RESULT_TWO')]:
      original=self.marker('work-'+label+'-accepted.json',self.parent_run);proof[label]=collect_payload(messages,original['workCommand'],goal,expected)
     if stage=='branch' and any('SOURCE_SUFFIX' in t for t in texts):raise ValueError('SOURCE_SUFFIX_LEAKED_INTO_FORK')
     answer='SOURCE_SUFFIX_OUTPUT' if stage=='source-suffix' else 'BRANCH_DONE'
    else:answer='CHILD_RESULT_ONE' if stage=='child-one' else 'CHILD_RESULT_TWO'
    calls=[]
   with self.lock:verify_original_collects(self.original_collects,proof)
   response={'schema':'example.child-model-response/1','text':answer,'toolCalls':calls,'usage':{'inputTokens':20,'outputTokens':5,'cost':'0.020','inputTokensReported':True,'outputTokensReported':True,'costReported':True}}
   write(self.evidence/f'verification-{n:03}.json',{'passed':True,'stage':stage,'runId':v['runId'],'providerTurnId':v['providerTurnId'],'requestSha256':hashlib.sha256(raw).hexdigest(),'originalCollects':proof});data=json.dumps(response).encode();write(self.evidence/f'response-{n:03}.json',data)
   with self.lock:
    if stage in self.completed:raise ValueError('DUPLICATE_STAGE')
    self.completed.add(stage)
   return data
  except Exception as e:
   failure={'number':n,'reason':str(e)}
   with self.lock:self.failures.append(failure)
   write(self.evidence/f'failure-{n:03}.json',failure);raise
def main():
 p=argparse.ArgumentParser();p.add_argument('config');args=p.parse_args();peer=Peer(parse(Path(args.config).read_bytes()))
 class Handler(http.server.BaseHTTPRequestHandler):
  def do_POST(self):
   try:
    if self.path!='/generate' or self.headers.get('Authorization')!='Bearer '+peer.credential:self.send_error(403);return
    length=int(self.headers.get('Content-Length','0'))
    if not 0<length<=4194304:self.send_error(413);return
    body=peer.response(self.rfile.read(length));self.send_response(200);self.send_header('Content-Type','application/json');self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body)
   except Exception:self.send_error(422,'CONTROLLED_ORACLE_REJECTED')
  def log_message(self,*args):pass
 server=http.server.ThreadingHTTPServer(('127.0.0.1',peer.port),Handler);write(peer.evidence/'ready.json',{'schema':'example.child-peer-ready/1','pid':os.getpid(),'endpoint':f'http://127.0.0.1:{server.server_address[1]}/generate'})
 def stop(*_):peer.stop.set();threading.Thread(target=server.shutdown,daemon=True).start()
 signal.signal(signal.SIGTERM,stop);signal.signal(signal.SIGINT,stop)
 try:server.serve_forever(poll_interval=.1)
 finally:server.server_close();write(peer.evidence/'result.json',{'schema':'example.child-peer-result/1','passed':peer.count==7 and peer.completed==STAGES and not peer.failures,'requests':peer.count,'parentRunId':peer.parent_run,'childRuns':peer.child_runs,'stages':sorted(peer.completed),'failures':peer.failures})
if __name__=='__main__':main()
