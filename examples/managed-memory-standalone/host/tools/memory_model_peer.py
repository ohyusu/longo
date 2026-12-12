#!/usr/bin/env python3
"""Controlled HTTP peer checking four real inputs. No database or runtime-private inspection."""
import argparse, hashlib, http.server, json, os, signal, threading
from pathlib import Path

STAGES = ['seed', 'use-a', 'history-b', 'clean']
INPUTS = ['MANAGED_MEMORY seed ORIGINAL_P', 'MANAGED_MEMORY use-a INDEPENDENT_USER_CONSTRAINT',
          'MANAGED_MEMORY history-b', 'MANAGED_MEMORY clean']
ANSWERS = ['SEED_ACCEPTED', 'MEMORY_A', 'MEMORY_B', 'CLEAN_INDEPENDENT']
FIELDS = {'schema', 'runId', 'providerTurnId', 'singlePhysicalAttempt', 'deadline', 'messages', 'tools', 'options'}

def exact_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result: raise ValueError('DUPLICATE_JSON_KEY')
        result[key] = value
    return result

def parse(raw):
    return json.loads(raw, object_pairs_hook=exact_object,
                      parse_constant=lambda _: (_ for _ in ()).throw(ValueError('NONFINITE')))

def write(path, value):
    data = value if isinstance(value, bytes) else (json.dumps(value, ensure_ascii=False, sort_keys=True)+'\n').encode()
    with path.open('xb') as f: f.write(data); f.flush(); os.fsync(f.fileno())

def content(message):
    if not isinstance(message, dict) or set(message) != {'id','role','content','toolCalls','metadata'}:
        raise ValueError('EXACT_MESSAGE_SHAPE')
    if not isinstance(message['id'], str) or not message['id'] or message['toolCalls'] != []:
        raise ValueError('EXACT_TEXT_MESSAGE_REQUIRED')
    pieces = message['content']
    if not isinstance(pieces, list) or not pieces: raise ValueError('TEXT_REQUIRED')
    if any(not isinstance(v,dict) or set(v) != {'kind','text'} or v['kind'] != 'TEXT' or not isinstance(v['text'],str) for v in pieces):
        raise ValueError('TEXT_REQUIRED')
    return ''.join(v['text'] for v in pieces)

class Peer:
    def __init__(self, config):
        if set(config) != {'schema','port','credentialFile','evidenceDirectory'} or config['schema'] != 'example.memory-model-peer/1':
            raise ValueError('CONFIG_FIELDS')
        self.evidence = Path(config['evidenceDirectory']); self.evidence.mkdir()
        self.credential = Path(config['credentialFile']).read_text().strip()
        self.port = config['port']
        if not self.credential or type(self.port) is not int or not 0 <= self.port <= 65535: raise ValueError('CONFIG_VALUES')
        self.lock = threading.Lock(); self.count = 0; self.passed = []; self.failures = []
        self.independent = None; self.original_answer_id = None; self.physical = set()
    def response(self, raw):
        with self.lock:
            self.count += 1; number = self.count
            write(self.evidence/f'request-{number:03}.json',raw)
            try:
                value = parse(raw)
                if not isinstance(value,dict) or set(value) != FIELDS or value['schema'] != 'example.memory-model-request/1': raise ValueError('REQUEST_SCHEMA')
                if number > 4: raise ValueError('UNEXPECTED_PROVIDER_CALL')
                if not isinstance(value['messages'],list) or not 2 <= len(value['messages']) <= 1024: raise ValueError('MESSAGE_BOUND')
                messages=value['messages']; texts=[content(m) for m in messages]
                if len({m['id'] for m in messages}) != len(messages): raise ValueError('MESSAGE_ID_COLLISION')
                physical=(value['runId'],value['providerTurnId'])
                if physical in self.physical: raise ValueError('DUPLICATE_PROVIDER_ATTEMPT')
                self.physical.add(physical)
                scenario=[t for m,t in zip(messages,texts) if m['role']=='USER' and t.startswith('MANAGED_MEMORY')]
                if not scenario or scenario[-1] != INPUTS[number-1]: raise ValueError('WRONG_SCENARIO_ORDER')
                if value['tools'] != ['read_memory_fact']: raise ValueError('ORDINARY_PUBLISHED_READ_TOOL_REQUIRED')
                if number == 2:
                    if not any('CLAIM_A:source-P' in t for t in texts): raise ValueError('EXPLICIT_CLAIM_NOT_IN_PROVIDER_INPUT')
                    self.independent=next(m for m,t in zip(messages,texts) if t == INPUTS[1])
                    self.original_answer_id = 'answer_' + value['providerTurnId']
                if number == 3:
                    if any('CLAIM_A:source-P' in t for t in texts):
                        raise ValueError('HISTORY_ONLY_UNEXPECTED_CLAIM')
                    if not any(m['role']=='ASSISTANT' and m['id']==self.original_answer_id and t=='MEMORY_A'
                               for m,t in zip(messages,texts)):
                        raise ValueError('HISTORY_ONLY_A_MISSING')
                if number == 4:
                    if not any(m == self.independent for m in messages): raise ValueError('INDEPENDENT_ORIGINAL_USER_LOST')
                    if any(forbidden in t for t in texts for forbidden in ('CLAIM_A:source-P','MEMORY_A','MEMORY_B','DERIVED_FROM_B')):
                        raise ValueError('REVOKED_ASSISTANT_LINEAGE_REACHED_PROVIDER')
                response={'schema':'example.memory-model-response/1','text':ANSWERS[number-1],
                          'usage':{'inputTokens':20,'outputTokens':5,'cost':'0.020',
                                   'inputTokensReported':True,'outputTokensReported':True,'costReported':True}}
                self.passed.append(STAGES[number-1])
                write(self.evidence/f'verification-{number:03}.json',{'passed':True,'stage':STAGES[number-1],
                      'requestSha256':hashlib.sha256(raw).hexdigest(),'runId':value['runId'],
                      'providerTurnId':value['providerTurnId'],'messageIds':[m['id'] for m in messages]})
                data=json.dumps(response).encode();write(self.evidence/f'response-{number:03}.json',data);return data
            except Exception as failure:
                self.failures.append({'number':number,'reason':str(failure)})
                write(self.evidence/f'failure-{number:03}.json',self.failures[-1]);raise

def main():
    parser=argparse.ArgumentParser();parser.add_argument('config');args=parser.parse_args()
    peer=Peer(parse(Path(args.config).read_bytes()))
    class Handler(http.server.BaseHTTPRequestHandler):
        def do_POST(self):
            try:
                if self.path != '/generate' or self.headers.get('Authorization') != 'Bearer '+peer.credential:
                    self.send_error(403);return
                length=int(self.headers.get('Content-Length','0'))
                if not 0 < length <= 4194304: self.send_error(413);return
                body=peer.response(self.rfile.read(length));self.send_response(200);self.send_header('Content-Type','application/json');self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body)
            except Exception: self.send_error(422,'CONTROLLED_ORACLE_REJECTED')
        def log_message(self,*args): pass
    server=http.server.ThreadingHTTPServer(('127.0.0.1',peer.port),Handler)
    write(peer.evidence/'ready.json',{'schema':'example.memory-peer-ready/1','pid':os.getpid(),'endpoint':f'http://127.0.0.1:{server.server_address[1]}/generate'})
    def stop(*_): threading.Thread(target=server.shutdown,daemon=True).start()
    signal.signal(signal.SIGTERM,stop);signal.signal(signal.SIGINT,stop)
    try: server.serve_forever(poll_interval=0.1)
    finally:
        server.server_close();write(peer.evidence/'result.json',{'schema':'example.memory-peer-result/1',
            'passed':peer.count==4 and peer.passed==STAGES and not peer.failures,'requests':peer.count,'stages':peer.passed,'failures':peer.failures})
if __name__=='__main__': main()
