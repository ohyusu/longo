#!/usr/bin/env python3
"""One-shot lost-ACK proxy: forwards the real Session request, consumes its actual 202, then drops that reply."""
from __future__ import annotations
import argparse, hashlib, http.client, json, signal, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit


def require(ok, code):
    if not ok: raise RuntimeError(code)
def write(path, value):
    with path.open('x') as stream:json.dump(value,stream,sort_keys=True,separators=(',',':'))

class AckDropProxy:
    def __init__(self, upstream, output):
        target=urlsplit(upstream);require(target.scheme=='http' and target.hostname in {'127.0.0.1','localhost','::1'} and not target.username and target.path in {'','/'} and not target.query and not target.fragment,'EXACT_OWNED_LOOPBACK_HOST')
        self.target,self.output=target,output;self.lock=threading.Lock();self.claimed=False;self.requests=[];self.failures=[];owner=self
        class Handler(BaseHTTPRequestHandler):
            protocol_version='HTTP/1.1'
            def log_message(self,*_):pass
            def do_POST(self):self.forward()
            def do_GET(self):self.forward()
            def do_PATCH(self):self.forward()
            def forward(self):
                connection=None
                try:
                    count=int(self.headers.get('Content-Length','0'));require(0<=count<=1048576,'REQUEST_BOUND');raw=self.rfile.read(count);require(len(raw)==count,'COMPLETE_REQUEST')
                    with owner.lock:
                        drop=(owner.output/'arm-summary-ack-loss').is_file() and not owner.claimed and self.command=='POST' and self.path.startswith('/v1/sessions/') and self.path.endswith('/context/preparations')
                        if drop:owner.claimed=True
                        ordinal=len(owner.requests);owner.requests.append({'ordinal':ordinal,'method':self.command,'path':self.path,'requestSha256':hashlib.sha256(raw).hexdigest(),'dropClaimed':drop})
                    connection=http.client.HTTPConnection(owner.target.hostname,owner.target.port or 80,timeout=40)
                    headers={name:value for name,value in self.headers.items() if name.lower() not in {'host','connection','content-length','transfer-encoding'}}
                    headers['Content-Length']=str(len(raw));connection.request(self.command,self.path,body=raw,headers=headers);response=connection.getresponse();body=response.read(4194305);require(len(body)<=4194304,'RESPONSE_BOUND')
                    if drop:
                        require(response.status==202,'DROP_REQUIRES_REAL_ACCEPTED_RESPONSE');reply=json.loads(body);require(reply.get('apiVersion')=='1' and reply.get('reply')=='accepted','ORIGINAL_ACCEPTED_ENVELOPE')
                        receipt=reply.get('receipt',{});require(receipt.get('kind')=='PREPARE_CONTEXT' and receipt.get('result',{}).get('type')=='CONTEXT_WORK_ACCEPTED','ORIGINAL_CONTEXT_RECEIPT')
                        (owner.output/'actual-accepted-discarded.json').write_bytes(body)
                        write(owner.output/'dropped.json',{'ordinal':ordinal,'status':response.status,'replySha256':hashlib.sha256(body).hexdigest(),'commandRef':receipt['commandRef'],'afterRealAcceptedResponse':True})
                        self.close_connection=True;self.connection.shutdown(2);self.connection.close();return
                    self.send_response(response.status)
                    for name,value in response.getheaders():
                        if name.lower() in {'content-type','cache-control','x-content-type-options'}:self.send_header(name,value)
                    self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body);self.wfile.flush()
                except Exception as error:
                    with owner.lock:owner.failures.append(type(error).__name__+':'+str(error))
                    self.close_connection=True
                    try:self.send_error(502,'Controlled proxy failed')
                    except OSError:pass
                finally:
                    if connection is not None:connection.close()
        self.server=ThreadingHTTPServer(('127.0.0.1',0),Handler);self.thread=threading.Thread(target=self.server.serve_forever,daemon=True);self.thread.start();self.uri='http://127.0.0.1:'+str(self.server.server_port)
    def close(self):
        self.server.shutdown();self.server.server_close();self.thread.join(5);write(self.output/'proxy-oracle.json',{'requests':self.requests,'failures':self.failures,'committedReplyDropped':(self.output/'dropped.json').is_file(),'stopped':not self.thread.is_alive()});require(not self.thread.is_alive(),'OWNED_PROXY_NOT_STOPPED')

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--upstream-session-base',required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args();output=a.output.resolve();output.mkdir(parents=True,exist_ok=False);output.chmod(0o700);proxy=AckDropProxy(a.upstream_session_base,output);write(output/'ready.json',{'sessionBaseUri':proxy.uri,'armFile':str(output/'arm-summary-ack-loss')});stop=threading.Event()
    for sig in (signal.SIGINT,signal.SIGTERM):signal.signal(sig,lambda *_:stop.set())
    try:
        while not stop.wait(.2):pass
    finally:proxy.close()
if __name__=='__main__':main()
