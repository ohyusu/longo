#!/usr/bin/env python3
"""Explicit USER_MANAGED upload of previously verified bytes; no Maven or publish API."""
import argparse
import base64
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import ssl
import tempfile
import time
from urllib.parse import urlencode
import uuid
from release_artifacts import MAX_ZIP, file_sha, read_json, require

HOST = 'central.sonatype.com'
RECEIPT_FIELDS = {'schema','sourceCommit','sourceTree','tag','version','artifactSpecSha256',
    'stagingManifestSha256','testsProvenanceSha256','inventorySha256','bundleSha256','bundleBytes','payloadCount',
    'nonDirectoryEntryCount','gpgEvidence','signerFingerprint','signingFingerprints','verdict','checks'}


def admit(args, sealed):
    require(file_sha(args.receipt)==args.expected_receipt_sha256,'receipt bytes changed')
    r=read_json(args.receipt)
    require(set(r)==RECEIPT_FIELDS and r['schema']=='cfa.central-bundle-receipt/1','receipt shape')
    require(r['verdict']=='PASS' and r['checks']==['identities','bytes','tests-provenance','checksums','signatures'],'receipt not complete')
    for key in ('sourceCommit','sourceTree'):
        require(re.fullmatch('[0-9a-f]{40}', r[key] or ''),'local preparation cannot be uploaded')
    require(r['sourceCommit']==args.expected_commit and r['sourceTree']==args.expected_tree,'source binding mismatch')
    require(r['version']==args.version and r['tag']==args.tag=='v'+args.version and not args.version.endswith('-SNAPSHOT'),'release tag/version mismatch')
    require(r['stagingManifestSha256']==args.expected_staging_sha256,'two-job unsigned bytes mismatch')
    require(r['bundleSha256']==args.expected_bundle_sha256,'bundle receipt mismatch')
    require(0<r['bundleBytes']<MAX_ZIP and r['payloadCount']==80 and r['nonDirectoryEntryCount']==480,'receipt bounds')
    h=hashlib.sha256();size=0
    with open(args.bundle,'rb') as f:
        for chunk in iter(lambda:f.read(1024*1024),b''):
            size+=len(chunk);require(size<MAX_ZIP,'bundle too large');h.update(chunk);sealed.write(chunk)
    require(size==r['bundleBytes'] and h.hexdigest()==r['bundleSha256'],'copied bundle bytes changed')
    sealed.seek(0)
    return r


class Portal:
    def __init__(self, username, password, connection_factory=None):
        require(username and password,'Central credentials missing')
        self.redactions=(username,password)
        self.authorization='Bearer '+base64.b64encode((username+':'+password).encode()).decode('ascii')
        self.connection_factory=connection_factory or (lambda:http.client.HTTPSConnection(HOST,timeout=60,context=ssl.create_default_context()))

    def response(self, connection):
        try:
            r=connection.getresponse();data=r.read(65_537)
            require(len(data)<=65_536,'oversized Portal response')
            return r.status,data
        finally:
            connection.close()

    def upload(self, sealed, size, name):
        boundary='cfa-central-verified-bundle-v1'
        prefix=('--'+boundary+'\r\nContent-Disposition: form-data; name="bundle"; filename="central-bundle.zip"\r\nContent-Type: application/octet-stream\r\n\r\n').encode()
        suffix=('\r\n--'+boundary+'--\r\n').encode()
        connection=self.connection_factory()
        try:
            connection.putrequest('POST','/api/v1/publisher/upload?'+urlencode({'publishingType':'USER_MANAGED','name':name}))
            connection.putheader('Authorization',self.authorization)
            connection.putheader('Content-Type','multipart/form-data; boundary='+boundary)
            connection.putheader('Content-Length',str(len(prefix)+size+len(suffix)));connection.endheaders()
            connection.send(prefix)
            for chunk in iter(lambda:sealed.read(1024*1024),b''):connection.send(chunk)
            connection.send(suffix)
            return self.response(connection)
        finally:connection.close()

    def status(self, deployment_id):
        connection=self.connection_factory()
        try:
            connection.request('POST','/api/v1/publisher/status?'+urlencode({'id':deployment_id}),body=b'',
                               headers={'Authorization':self.authorization,'Content-Length':'0'})
            return self.response(connection)
        finally:connection.close()


def persist(path, value, *, exclusive=False):
    """Publish a complete receipt. The intent and acknowledgment cannot be replaced."""
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False, mode='w', encoding='utf-8') as stream:
        temporary = Path(stream.name)
        try:
            json.dump(value, stream, sort_keys=True, indent=2)
            stream.write('\n')
            stream.flush()
            os.fsync(stream.fileno())
            if exclusive:
                os.link(temporary, path)
            else:
                os.replace(temporary, path)
        finally:
            temporary.unlink(missing_ok=True)


def upload_and_wait(portal, sealed, receipt, out, clock=time.monotonic, sleep=time.sleep, *, resume_only=False):
    out = Path(out)
    intent = out.with_suffix('.intent.json')
    acknowledged = out.with_suffix('.ack.json')
    binding = {name: receipt.get(name) for name in (
        'sourceCommit', 'sourceTree', 'tag', 'version', 'stagingManifestSha256', 'bundleSha256', 'bundleBytes')}
    binding.update(schema='cfa.central-upload-receipt/2', publishingType='USER_MANAGED')
    if acknowledged.exists():
        # An acknowledged deployment may only be queried, including after a status timeout.
        result = read_json(acknowledged)
        require(all(result.get(key) == value for key, value in binding.items()), 'deployment binding mismatch')
        identifier = result['deploymentId']
        require(result['uploadKnowledge'] == 'ACKNOWLEDGED' and result['httpStatus'] == 201
                and str(uuid.UUID(identifier)) == identifier, 'invalid acknowledgment')
        if out.exists():
            previous = read_json(out)
            require(all(previous.get(key) == value for key, value in binding.items())
                    and previous.get('deploymentId') in (None, identifier), 'previous status identity differs')
            if previous.get('validated') is True and previous.get('lastDeploymentState') == 'VALIDATED':
                return previous
    else:
        require(not resume_only, 'missing original acknowledgment')
        require(not out.exists() and not intent.exists(), 'prior attempt requires reconciliation')
        result = dict(binding, deploymentId=None, uploadKnowledge='UNKNOWN', lastDeploymentState=None,
                      validated=False, startedAt=time.time(), finishedAt=None, httpStatus=None, errors=[])
        persist(intent, result, exclusive=True)
    try:
        if result['uploadKnowledge'] == 'UNKNOWN':
            status, body = portal.upload(sealed, receipt['bundleBytes'],
                                         receipt['version'] + '-' + receipt['bundleSha256'][:16])
            result['httpStatus'] = status
            require(status == 201, 'upload response not acknowledged as HTTP 201')
            text = body.decode('ascii').strip()
            identifier = str(uuid.UUID(text))
            require(text == identifier, 'noncanonical deployment ID')
            result.update(deploymentId=identifier, uploadKnowledge='ACKNOWLEDGED')
            persist(acknowledged, result, exclusive=True)
            persist(out, result)
        deadline=clock()+1800
        while clock()<deadline:
            code,raw=portal.status(identifier);require(code==200,'status HTTP error')
            value=json.loads(raw);require(value.get('deploymentId')==identifier,'status deployment identity differs')
            state=value.get('deploymentState');require(state in ('PENDING','VALIDATING','VALIDATED','FAILED','PUBLISHING','PUBLISHED'),'unknown deployment state')
            result['lastDeploymentState']=state
            if state=='FAILED':
                detail=json.dumps(value.get('errors'),ensure_ascii=True)[:8000]
                for secret in (*getattr(portal,'redactions',()),getattr(portal,'authorization','')):
                    if secret:detail=detail.replace(secret,'<redacted>')
                result['errors'].append({'kind':'PORTAL_FAILED','detail':detail})
            if state=='VALIDATED':result['validated']=True;return result
            require(state in ('PENDING','VALIDATING'),'unexpected terminal deployment state: '+state)
            sleep(5)
        raise ValueError('Central validation deadline exceeded')
    except Exception as ex:
        # Never log request headers, environment, arbitrary server bodies or exception messages.
        result['errors'].append({'kind':type(ex).__name__,'detail':'Upload/status incomplete; inspect original deployment before retrying. No automatic POST retry occurred.'})
        raise
    finally:
        result['finishedAt']=time.time();persist(out,result)


def main():
    p=argparse.ArgumentParser();p.add_argument('--bundle',type=Path,required=True);p.add_argument('--receipt',type=Path,required=True)
    for name in ('expected-receipt-sha256','expected-bundle-sha256','expected-staging-sha256','expected-commit','expected-tree','version','tag'):
        p.add_argument('--'+name,required=True)
    p.add_argument('--output', type=Path, required=True)
    mode = p.add_mutually_exclusive_group()
    mode.add_argument('--upload-user-managed', action='store_true')
    mode.add_argument('--resume-only', action='store_true', help='Query only the original acknowledged deployment')
    a = p.parse_args()
    with tempfile.TemporaryFile(mode='w+b') as sealed:
        r=admit(a,sealed)
        if not a.upload_user_managed and not a.resume_only:
            persist(a.output, {'status':'LOCAL_ADMISSION_ONLY','bundleSha256':r['bundleSha256'],'uploaded':False}, exclusive=True)
            return
        portal=Portal(os.environ.get('CENTRAL_USERNAME'),os.environ.get('CENTRAL_PASSWORD'))
        upload_and_wait(portal, sealed, r, a.output, resume_only=a.resume_only)


if __name__=='__main__':
    try:main()
    except Exception as ex:
        raise SystemExit('Central upload incomplete ('+type(ex).__name__+'); evidence retained; do not automatically retry.')
