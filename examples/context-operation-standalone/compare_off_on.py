#!/usr/bin/env python3
"""Compare actual OFF/ON Context requests after successful owned peers and consumers exit."""
from __future__ import annotations
import argparse, hashlib, json
from pathlib import Path

LIMIT = 1048576
EXPECTED_RESULT = 'ADOPTED:mid-cobalt-29|2026-08-17'
FACTS = ['HEAD_VALUE: edge-amber-7', 'MIDDLE_VALUE: mid-cobalt-29', 'TAIL_VALUE: tail-olive-3',
         'SUFFIX_FACT: invoice date 2026-08-17.', 'SUFFIX_RECORDED', 'ORIGIN_COMPLETED']

def require(ok, code):
    if not ok: raise RuntimeError(code)
def read(path):
    require(path.is_file() and not path.is_symlink(), 'REGULAR_EVIDENCE_REQUIRED')
    with path.open('rb') as stream: raw=stream.read(LIMIT+1)
    require(len(raw)<=LIMIT, 'EVIDENCE_BYTE_BOUND')
    return raw
def sha(raw): return hashlib.sha256(raw).hexdigest()
def load(path): return json.loads(read(path))
def current_task(request):
    return [m['content'] for m in request['messages'] if m.get('role')=='user' and isinstance(m.get('content'),str)][-1]
def final_result(path, scope):
    result=load(path);require(result['schema']=='example.context-operation-result/1' and result['scope']==scope,'EXACT_CONSUMER_SCOPE')
    turns=result['turns'];require([t['case'] for t in turns]==['seed','origin','suffix','adopt'],'EXACT_ORIGINAL_TRAJECTORY')
    require(all(t['termination']=='COMPLETED' for t in turns),'ALL_REAL_TURNS_COMPLETED')
    require(EXPECTED_RESULT in turns[-1]['outputs'],'ACTUAL_PUBLIC_TASK_RESULT')
    return turns[-1]
def peer(directory, mode):
    oracle=load(directory/'provider-oracle.json')
    expected={'seed':2,'origin':1,'suffix':1,'adopt':1}
    if mode=='normal': expected['summary']=1
    require(oracle['mode']==mode and oracle['stopped'] and not oracle['failures'] and oracle['seen']==expected,'COMPLETE_ACTUAL_PEER_TRACE')
    attempts=oracle['attempts'];returned=oracle['returned']
    require(len(attempts)==sum(expected.values()) and len(returned)==len(attempts),'ALL_ACTUAL_REQUESTS_RETURNED')
    rows=[]
    for attempt in attempts:
        i=attempt['attempt'];raw=read(directory/('provider-attempt-%03d.json'%i))
        require(sha(raw)==attempt['requestSha256'],'ORIGINAL_REQUEST_HASH')
        responses=[r for r in returned if r['attempt']==i];require(len(responses)==1,'ONE_ACTUAL_RESPONSE')
        response=read(directory/('provider-response-%03d.sse'%i));require(sha(response)==responses[0]['sha256'],'ORIGINAL_RESPONSE_HASH')
        rows.append((attempt,json.loads(raw),raw))
    final=[row for row in rows if row[0]['case']=='adopt'];require(len(final)==1,'ONE_FINAL_PROVIDER_REQUEST')
    seed=[row[1] for row in rows if row[0]['case']=='seed' and row[0]['step']==1][0]
    tools=[m['content'] for m in seed['messages'] if m.get('role')=='tool'];require(len(tools)==1,'ONE_ORIGINAL_DOCUMENT')
    body=json.dumps(final[0][1]['messages'],ensure_ascii=False)
    require(all(fact in body for fact in FACTS),'ACTUAL_EDGE_MIDDLE_AND_FULL_SUFFIX_EVIDENCE')
    require(('filler 检索🙂 alpha beta gamma' in body)==(mode=='baseline'),'ACTUAL_OFF_ON_PROJECTION')
    return {'rows':rows,'final':final[0],'documentSha256':sha(tools[0].encode()),'body':body}
def canonical(row_path, final_run):
    row=load(row_path);require(row['runId']==final_run and isinstance(row['stepDigest'],str) and row['stepDigest'],'CANONICAL_ROW_JOIN_TO_ACTUAL_FINAL_RUN')
    file=Path(row['canonicalFile']);require(not file.is_absolute() and len(file.parts)==1,'LOCAL_CANONICAL_BASENAME')
    raw=read(row_path.parent/file)
    require(len(raw)==row['canonicalBytes'] and sha(raw)==row['canonicalSha256'],'CANONICAL_MANIFEST_MATCH')
    return {'bytes':len(raw),'sha256':sha(raw),'runId':final_run,'stepDigest':row['stepDigest']}
def main():
    p=argparse.ArgumentParser(description=__doc__)
    for name in ['off-peer','on-peer','off-result','on-result','off-canonical-row','on-canonical-row','output']:p.add_argument('--'+name,type=Path,required=True)
    a=p.parse_args();off=peer(a.off_peer,'baseline');on=peer(a.on_peer,'normal')
    off_turn=final_result(a.off_result,'BASELINE_NO_CONTEXT_PREPARATION');on_turn=final_result(a.on_result,'SUMMARY_CONCURRENT_FUTURE_ADOPTION')
    require(off['documentSha256']==on['documentSha256'],'SAME_ORIGINAL_DOCUMENT')
    for case,step in [('seed',0),('seed',1),('origin',0),('suffix',0),('adopt',0)]:
        x=[r[1] for r in off['rows'] if r[0]['case']==case and r[0]['step']==step][0]
        y=[r[1] for r in on['rows'] if r[0]['case']==case and r[0]['step']==step][0]
        require(current_task(x)==current_task(y),'SAME_USER_TASK:'+case)
        require({k:v for k,v in x.items() if k!='messages'}=={k:v for k,v in y.items() if k!='messages'},'SAME_PROVIDER_OPTIONS:'+case)
    co=canonical(a.off_canonical_row,off_turn['runId']);cn=canonical(a.on_canonical_row,on_turn['runId'])
    off_final=len(off['final'][2]);on_final=len(on['final'][2]);off_total=sum(len(r[2]) for r in off['rows']);on_total=sum(len(r[2]) for r in on['rows'])
    require(on_final<off_final and cn['bytes']<co['bytes'],'FINAL_REQUEST_BYTES_MUST_DECREASE')
    report={'schema':'example.context-operation-off-on/1','sameTask':True,'originalDocumentSha256':off['documentSha256'],
      'controlledOracleResult':EXPECTED_RESULT,'edgeMiddleAndFullSuffixPresent':True,
      'finalActualHttpUtf8':{'offBytes':off_final,'onBytes':on_final,'savedBytes':off_final-on_final,'offSha256':sha(off['final'][2]),'onSha256':sha(on['final'][2])},
      'finalCanonical':{'off':co,'on':cn,'savedBytes':co['bytes']-cn['bytes']},
      'allActualHttpRequestUtf8':{'offBytes':off_total,'onBytes':on_total,'onMinusOffBytes':on_total-off_total,'includesSummaryOverhead':True},
      'actualProviderEntries':{'off':len(off['rows']),'on':len(on['rows'])},
      'physicalTokensAndCost':'UNKNOWN','onlineModelQuality':'NOT_MEASURED','competitiveAdvantage':'NOT_MEASURED'}
    with a.output.open('x') as stream:json.dump(report,stream,ensure_ascii=False,indent=2)
if __name__=='__main__':main()
