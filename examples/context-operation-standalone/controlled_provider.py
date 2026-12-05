#!/usr/bin/env python3
"""Controlled real HTTP/SSE peer for the prepared Context consumer; no Longo runtime emulation."""
from __future__ import annotations
import argparse, hashlib, json, os, re, secrets, signal, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

MODEL = 'context-operation-fixture'
DOCUMENT = 'HEAD_VALUE: edge-amber-7\n' + 'filler 检索🙂 alpha beta gamma\n' * 220 + 'MIDDLE_VALUE: mid-cobalt-29\n' + 'filler 检索🙂 alpha beta gamma\n' * 220 + 'TAIL_VALUE: tail-olive-3\n'

READ_DOCUMENT_FACTS = (
    '[CompileFlow tool result facts v1]\n'
    '{"toolName":"read_document","outcome":"SUCCEEDED","admission":"NOT_APPLICABLE",'
    '"disposition":"CONTINUE","errorCode":"","admissionCode":""}\n'
    '[Tool-owned output follows]\n'
)

def require(ok, code):
    if not ok: raise RuntimeError(code)
def canonical(value): return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':')).encode()
def write(path, value):
    with path.open('xb') as stream: stream.write(canonical(value))

class ContextProvider:
    def __init__(self, evidence, control, secret, mode="normal"):
        require(mode in {"normal","baseline","retrieval","cas","cancel","budget","ack","revoke-final","revoke-tool"},"EXACT_PEER_MODE")
        self.evidence, self.control, self.secret, self.mode = evidence, control, secret, mode
        self.lock, self.stop = threading.Lock(), threading.Event()
        self.attempts, self.returned, self.failures, self.seen = [], [], [], {}
        owner = self
        class Handler(BaseHTTPRequestHandler):
            protocol_version='HTTP/1.1'
            def setup(self):
                super().setup(); self.connection.settimeout(45)
            def log_message(self, *_): pass
            def do_POST(self):
                try:
                    require(self.path == '/v1/chat/completions', 'EXACT_PROVIDER_ROUTE')
                    require(self.headers.get('Authorization') == 'Bearer ' + owner.secret, 'EXACT_PROVIDER_CREDENTIAL')
                    count=int(self.headers.get('Content-Length', '-1'));require(0 <= count <= 1048576, 'BODY_BOUND')
                    raw=self.rfile.read(count);require(len(raw)==count,'COMPLETE_PROVIDER_REQUEST')
                    response,ordinal,case=owner.respond(raw)
                    self.send_response(200);self.send_header('Content-Type','text/event-stream');self.send_header('Content-Length',str(len(response)));self.end_headers()
                    if owner.mode=='cancel' and case=='summary':
                        split=response.index(b'\n\n')+2;self.wfile.write(response[:split]);self.wfile.flush();write(owner.control/'cancel-summary-partial-sent.json',{'attempt':ordinal});owner.gate('cancel-summary');self.wfile.write(response[split:]);self.wfile.flush()
                    else:self.wfile.write(response);self.wfile.flush()
                    with owner.lock:owner.returned.append({'attempt':ordinal,'case':case,'sha256':hashlib.sha256(response).hexdigest()})
                    if case=='summary':
                        write(owner.control/(('summary-response-'+str(ordinal)+'-returned.json') if owner.mode=='cas' else 'summary-returned.json'),{'attempt':ordinal})
                        if owner.mode=='cancel':write(owner.control/'cancel-summary-returned.json',{'attempt':ordinal})
                except Exception as error:
                    with owner.lock: owner.failures.append(type(error).__name__+':'+str(error))
                    self.close_connection=True
                    try: self.send_error(500,'Controlled peer rejected request')
                    except OSError: pass
        self.server=ThreadingHTTPServer(('127.0.0.1',0),Handler)
        self.thread=threading.Thread(target=self.server.serve_forever,daemon=True);self.thread.start()
        self.uri='http://127.0.0.1:'+str(self.server.server_port)+'/v1'
    def gate(self, name):
        deadline=time.monotonic()+35
        while not (self.control/(name+'-release')).exists():
            require(not self.stop.wait(.01) and time.monotonic()<deadline,'ORIGINAL_RESPONSE_BARRIER_TIMEOUT:'+name)
    def respond(self, raw):
        with self.lock:
            ordinal=len(self.attempts);entry={'attempt':ordinal,'requestSha256':hashlib.sha256(raw).hexdigest()};self.attempts.append(entry)
        (self.evidence/('provider-attempt-%03d.json'%ordinal)).write_bytes(raw)
        request=json.loads(raw)
        require(request.get('model')==MODEL and request.get('stream') is True,'REAL_FIXED_STREAMING_ADAPTER')
        require(request.get('max_tokens')==2048 and request.get('thinking')=={'type':'disabled'},'FIXED_MODEL_OPTIONS')
        messages=request.get('messages',[]);tools=request.get('tools',[])
        # Summary is a pure model call: it cannot acquire tool execution authority.
        if not tools:
            case='summary'
        else:
            require([x['function']['name'] for x in tools]==['read_document'],'ORIGINAL_HOST_TOOL_AUTHORITY')
            names=[m['content'].splitlines()[0][len('CONTEXT_CASE '):] for m in messages if m.get('role')=='user' and isinstance(m.get('content'),str) and m['content'].startswith('CONTEXT_CASE ')]
            require(names,'ORIGINAL_USER_CASE');case=names[-1];require(case in {'seed','origin','suffix','adopt','retrieval','cas-a','cas-b','late-final','late-tool'},'UNPLANNED_PROVIDER_WORK')
        with self.lock:
            step=self.seen.get(case,0);entry.update(case=case,step=step)
            allowed={'normal':{'seed','origin','summary','suffix','adopt'},'baseline':{'seed','origin','suffix','adopt'},'retrieval':{'seed','origin','retrieval'},'cas':{'seed','origin','summary','cas-a','cas-b'},'cancel':{'seed','origin','summary'},'budget':{'seed','origin'},'ack':{'seed','origin','summary'},'revoke-final':{'seed','origin','late-final'},'revoke-tool':{'seed','origin','late-tool'}}
            # Unexpected budget/cancel/source/CAS dispatch is a failed oracle, never a synthetic success.
            require(case in allowed[self.mode],'PROVIDER_ENTRY_NOT_ALLOWED_IN_MODE:'+self.mode+':'+case)
            if case in {'cas-a','cas-b'}:require(self.seen.get('cas-a',0)+self.seen.get('cas-b',0)==0,'CAS_LOSER_REACHED_REAL_PROVIDER')
            require(step<(2 if case=='seed' or (case=='summary' and self.mode=='cas') else 1),'UNEXPECTED_CONTINUATION_OR_DUPLICATE:'+case)
            self.seen[case]=step+1
        body=canonical(messages).decode();middle=re.search(r'MIDDLE_VALUE: ([a-z0-9-]+)',body)
        if case=='seed' and step==0:
            delta={'tool_calls':[{'index':0,'id':'read-original','type':'function','function':{'name':'read_document','arguments':'{}'}}]};finish='tool_calls'
        elif case=='seed':
            outputs=[m for m in messages if m.get('role')=='tool'];require(len(outputs)==1 and outputs[0].get('tool_call_id')=='read-original' and outputs[0].get('content')==READ_DOCUMENT_FACTS+DOCUMENT,'ORIGINAL_FULL_TOOL_RESULT')
            delta,finish={'content':'SEED_RECORDED'},'stop'
        elif case=='origin':
            require(middle is not None,'ORIGIN_HAS_EXACT_SOURCE');write(self.control/'origin-entered.json',entry);self.gate('origin');delta,finish={'content':'ORIGIN_COMPLETED'},'stop'
        elif case=='summary':
            require(middle is not None and 'HEAD_VALUE: edge-amber-7' in body and 'TAIL_VALUE: tail-olive-3' in body,'SUMMARY_CANNOT_INVENT_MISSING_FACTS')
            require('SUFFIX_FACT:' not in body,'SUMMARY_PREFIX_INCLUDES_FUTURE_SUFFIX')
            barrier='cancel-summary' if self.mode=='cancel' else ('summary-'+str(step) if self.mode=='cas' else 'summary')
            write(self.control/(barrier+'-entered.json'),entry)
            if self.mode!='cancel':self.gate(barrier)
            if self.mode=='normal':require((self.control/'ordinary-completed-before-summary.json').is_file(),'SUMMARY_RELEASE_BEFORE_NEXT_ORDINARY_COMPLETION')
            delta,finish={'content':'Condensed original source facts: HEAD_VALUE: edge-amber-7; MIDDLE_VALUE: '+middle.group(1)+'; TAIL_VALUE: tail-olive-3.'},'stop'
        elif case=='suffix':
            require(not (self.control/'summary-returned.json').exists(),'SUMMARY_DID_NOT_REMAIN_PENDING')
            require('SUFFIX_FACT: invoice date 2026-08-17.' in body and middle is not None,'SUFFIX_MUST_RETAIN_ORIGINAL_CONTEXT')
            delta,finish={'content':'SUFFIX_RECORDED'},'stop'
        elif case=='retrieval':
            require('RETRIEVED_FACT: retention is 30 days' in body,'ACTUAL_RETRIEVAL_TEXT_MISSING')
            require('FORBIDDEN_DOCUMENT_MARKER' not in body,'UNAUTHORIZED_DOCUMENT_REACHED_PROVIDER')
            delta,finish={'content':'RETRIEVED:30 days'},'stop'
        elif case in {'late-final','late-tool'}:
            require('RETRIEVED_FACT: retention is 30 days' in body and 'FORBIDDEN_DOCUMENT_MARKER' not in body,'ACTUAL_LATE_RETRIEVAL_SOURCE')
            write(self.control/(case+'-entered.json'),entry);self.gate(case)
            if case=='late-final':delta,finish={'content':'FORBIDDEN_LATE_FINAL'},'stop'
            else:delta,finish={'tool_calls':[{'index':0,'id':'late-read','type':'function','function':{'name':'read_document','arguments':'{}'}}]},'tool_calls'
        elif case in {'cas-a','cas-b'}:
            require('Condensed original source facts:' in body or 'RETRIEVED_FACT: retention is 30 days' in body,'CAS_WINNER_HAS_NO_ACTUAL_CANDIDATE')
            require('FORBIDDEN_DOCUMENT_MARKER' not in body,'CAS_CANDIDATE_CONTAINS_FORBIDDEN_SOURCE')
            delta,finish={'content':'CAS_WINNER:'+case},'stop'
        else:
            require(middle is not None,'MIDDLE_FACT_MISSING_FROM_PROVIDER_REQUEST')
            if self.mode=='normal':require('Condensed original source facts:' in body,'ACTUAL_SUMMARY_MISSING_FROM_PROVIDER_REQUEST')
            else:require(self.mode=='baseline' and 'Condensed original source facts:' not in body,'BASELINE_HAS_CONTEXT_SUMMARY')
            require('SUFFIX_FACT: invoice date 2026-08-17.' in body and 'SUFFIX_RECORDED' in body and 'ORIGIN_COMPLETED' in body,'COMPLETE_APPENDED_SUFFIX_MISSING')
            require('HEAD_VALUE: edge-amber-7' in body and 'TAIL_VALUE: tail-olive-3' in body,'EDGE_FACTS_MISSING_FROM_PROVIDER_REQUEST')
            require(('filler 检索🙂 alpha beta gamma' in body)==(self.mode=='baseline'),'ACTUAL_PROJECTION_MODE_MISMATCH')
            delta,finish={'content':'ADOPTED:'+middle.group(1)+'|2026-08-17'},'stop'
        chunk={'id':'context-'+case+'-'+str(step),'model':MODEL,'choices':[{'index':0,'delta':delta,'finish_reason':finish}]}
        # Controlled token facts validate accounting only; they are not real-model quality/cost evidence.
        if case=='summary' and self.mode=='cancel':
            partial={'id':chunk['id'],'model':MODEL,'choices':[{'index':0,'delta':{'content':'LATE_USAGE_PARTIAL'},'finish_reason':None}],'usage':{'prompt_tokens':17,'completion_tokens':3,'total_tokens':20}}
            response=b'data: '+canonical(partial)+b'\n\ndata: '+canonical(chunk)+b'\n\ndata: [DONE]\n\n'
        else:response=b'data: '+canonical(chunk)+b'\n\ndata: [DONE]\n\n'
        (self.evidence/('provider-response-%03d.sse'%ordinal)).write_bytes(response)
        return response,ordinal,case
    def close(self):
        self.stop.set();self.server.shutdown();self.server.server_close();self.thread.join(5)
        write(self.evidence/'provider-oracle.json',{'attempts':self.attempts,'returned':self.returned,'failures':self.failures,'seen':self.seen,'stopped':not self.thread.is_alive(),'mode':self.mode,'completeExpectedTrace':self.mode=='normal' and self.seen=={'seed':2,'origin':1,'summary':1,'suffix':1,'adopt':1},'onlineQuality':'NOT_MEASURED','physicalTokensAndCost':'UNKNOWN'})
        require(not self.thread.is_alive(),'OWNED_PROVIDER_NOT_STOPPED')

def main():
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('--output',type=Path,required=True);parser.add_argument('--mode',choices=['normal','baseline','retrieval','cas','cancel','budget','ack','revoke-final','revoke-tool'],default='normal');args=parser.parse_args()
    output=args.output.resolve();output.mkdir(parents=True,exist_ok=False);output.chmod(0o700);evidence=output/'evidence';control=output/'control';evidence.mkdir();control.mkdir()
    secret=secrets.token_urlsafe(32);credential=output/'provider-secret.txt';fd=os.open(credential,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
    with os.fdopen(fd,'w') as stream:stream.write(secret)
    peer=ContextProvider(evidence,control,secret,args.mode);stop=threading.Event()
    for sig in (signal.SIGINT,signal.SIGTERM):signal.signal(sig,lambda *_:stop.set())
    write(output/'ready.json',{'endpointUri':peer.uri,'credentialFile':str(credential),'controlDirectory':str(control),'model':MODEL,'mode':args.mode,'status':'PEER_READY_NO_CFA_HOST'})
    try:
        while not stop.wait(.2):pass
    finally:peer.close()
if __name__=='__main__':main()
