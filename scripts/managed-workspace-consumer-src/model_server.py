#!/usr/bin/env python3
"""Independent DeepSeek-compatible scripted endpoint. Uses only actual Tool result facts to select each next request."""
from http.server import ThreadingHTTPServer,BaseHTTPRequestHandler
from pathlib import Path
import argparse,hashlib,json,re,threading,time

FINAL='DEFAULT_ENTRY_COMPLETE'
UPDATED='updated through original managed authority\n'
class Handler(BaseHTTPRequestHandler):
    def log_message(self,*args):pass
    def do_POST(self):
        if self.path!='/v1/chat/completions':self.send_error(404);return
        length=int(self.headers.get('Content-Length','0'))
        if not 0<length<=4_194_304:self.send_error(413);return
        if self.headers.get('Authorization')!='Bearer '+self.server.token:self.send_error(401);return
        try:
            body=json.loads(self.rfile.read(length));messages=body['messages'];results={}
            for message in messages:
                if message.get('role')!='tool':continue
                raw=message['content'];header,payload=raw.split('\n[Tool-owned output follows]\n',1)
                facts=json.loads(header.split('\n',1)[1])
                if facts['outcome']!='SUCCEEDED' or facts['admission']=='REJECTED':raise ValueError('Actual original tool failed: '+facts.get('toolName','unknown'))
                results[message['tool_call_id']]=payload
            available={x['function']['name'] for x in body.get('tools',[])}
            call=None
            if 'm3_read_initial' not in results:call=('m3_read_initial','read_file',{'path':'hello.txt'})
            elif 'm3_search_original' not in results:call=('m3_search_original','search_files',{'query':'original','path':'.','maxResults':10})
            elif 'm3_write_exact' not in results:
                read=json.loads(results['m3_read_initial']);digest=read['sha256']
                if read['truncated'] or read['content']!='original managed workspace\n' or not re.fullmatch('[a-f0-9]{64}',digest):raise ValueError('Original full read unavailable')
                if hashlib.sha256(read['content'].encode()).hexdigest()!=digest:raise ValueError('Read bytes and digest differ')
                search=json.loads(results['m3_search_original'])
                if search['matchesReturned']<1:raise ValueError('Actual search did not find original content')
                call=('m3_write_exact','write_file',{'path':'hello.txt','expectedSha256':digest,'content':UPDATED})
            elif 'm3_command_verify' not in results:call=('m3_command_verify','run_command',{'argv':['/bin/sh','verify.sh'],'cwd':'.','timeoutSeconds':10})
            elif 'm3_read_final' not in results:call=('m3_read_final','read_file',{'path':'hello.txt'})
            elif 'm3_read_verifier' not in results:call=('m3_read_verifier','read_file',{'path':'verify.sh'})
            else:
                read=json.loads(results['m3_read_final'])
                if read['content']!=UPDATED or read['sha256']!=hashlib.sha256(UPDATED.encode()).hexdigest():raise ValueError('Final actual Workspace read differs')
                command=json.loads(results['m3_command_verify']);verification=command['verification']
                if command['exitCode']!=0 or command['stdout']['content']!='PROJECT_VERIFY_OK\n':raise ValueError('Actual fixture verification failed')
                if verification['accepted'] is not True or verification['kind']!='PROJECT_VERIFY_SCRIPT' or verification['scopePaths']!=['.']:
                    raise ValueError('Actual original CommandTool did not accept complete fixture verification')
                verifier=json.loads(results['m3_read_verifier'])
                if verifier['truncated'] or verifier['sha256']!=self.server.fixture['originalFiles']['verify.sh'] or hashlib.sha256(verifier['content'].encode()).hexdigest()!=verifier['sha256']:
                    raise ValueError('Original fixed verifier changed')
            if call and call[1] not in available:raise ValueError('Published tool unavailable: '+call[1])
            with self.server.lock:
                self.server.count+=1;number=self.server.count
                (self.server.directory/f'request-{number:03d}.json').write_text(json.dumps(body,indent=2)+'\n')
                (self.server.directory/f'decision-{number:03d}.json').write_text(json.dumps({'tool':call[1] if call else None,'actualResults':sorted(results)},indent=2)+'\n')
            delta={'role':'assistant','content':FINAL if call is None else ''}
            if call:delta['tool_calls']=[{'index':0,'id':call[0],'type':'function','function':{'name':call[1],'arguments':json.dumps(call[2],ensure_ascii=False,separators=(',',':'))}}]
            common={'id':f'chatcmpl-default-entry-{number}','object':'chat.completion.chunk','created':int(time.time()),'model':body['model']}
            chunks=[{**common,'choices':[{'index':0,'delta':delta,'finish_reason':None}]},
                    {**common,'choices':[{'index':0,'delta':{},'finish_reason':'tool_calls' if call else 'stop'}],
                     'usage':{'prompt_tokens':20,'completion_tokens':10,'total_tokens':30}}]
            output=(''.join('data: '+json.dumps(c)+'\n\n' for c in chunks)+'data: [DONE]\n\n').encode()
            self.send_response(200);self.send_header('Content-Type','text/event-stream');self.send_header('Content-Length',str(len(output)));self.end_headers();self.wfile.write(output)
        except Exception as failure:
            with self.server.lock:(self.server.directory/'failure.txt').write_text(type(failure).__name__+': '+str(failure)+'\n')
            self.send_error(500,'Scripted protocol oracle failed')

def main():
    p=argparse.ArgumentParser();p.add_argument('deployment');a=p.parse_args();deployment=json.loads(Path(a.deployment).read_text())
    root=Path(deployment['directory']);directory=root/'model-transcript';directory.mkdir(exist_ok=False,mode=0o700)
    server=ThreadingHTTPServer(('127.0.0.1',deployment['modelPort']),Handler);server.directory=directory;server.token=(root/'private/model-token').read_text().strip();server.lock=threading.Lock();server.count=0
    server.fixture=json.loads((root/'fixture-contract.json').read_text())
    print('READY http://127.0.0.1:'+str(deployment['modelPort']),flush=True)
    try:server.serve_forever()
    finally:server.server_close()
if __name__=='__main__':main()
